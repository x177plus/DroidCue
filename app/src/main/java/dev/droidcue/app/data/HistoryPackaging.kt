package dev.droidcue.app.data

fun liveSessionSourceLabel(source: String): String = when (source) {
    "phone" -> "实时指令"
    "web" -> "网页实时"
    else -> source.ifBlank { "实时指令" }
}

fun liveSessionDefaultTitle(source: String): String = when (source) {
    "web" -> "网页实时指令"
    else -> "实时指令"
}

/** Deterministic fallback title used before (or instead of) AI title summarization. */
fun provisionalLiveTitle(source: String, childTasks: List<TaskRecord>): String {
    val instructions = childTasks
        .asSequence()
        .map { it.instruction.trim().replace(Regex("\\s+"), " ") }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()
    if (instructions.isEmpty()) return liveSessionDefaultTitle(source)
    if (instructions.size == 1) return instructions[0].take(28)
    val head = instructions.take(2).map { it.take(14) }.joinToString("、")
    val suffix = if (instructions.size > 2) " 等${instructions.size}条" else ""
    return (head + suffix).take(40)
}

fun aggregateLiveHandling(
    childTasks: List<TaskRecord>,
    recordings: List<RecordedSegment>,
): String {
    val values = childTasks.map { it.handling.trim() }.filter { it.isNotEmpty() }.distinct()
    return when {
        values.size == 1 -> values.first()
        values.isNotEmpty() -> "mixed"
        recordings.isNotEmpty() -> "record"
        else -> "ai"
    }
}

/** Maps a task/recording id (for example from a deep link) to the packed history row id. */
fun resolveHistoryRecordId(items: List<RecordItem>, targetId: String): String? {
    if (targetId.isBlank()) return null
    items.firstOrNull { it.id == targetId }?.let { return it.id }
    items.firstOrNull { it.kind == RecordKind.LIVE && it.childTasks.any { task -> task.id == targetId } }
        ?.let { return it.id }
    items.firstOrNull { it.kind == RecordKind.LIVE && it.recordings.any { segment -> segment.id == targetId } }
        ?.let { return it.id }
    return null
}

/**
 * Packs live instruction tasks and recordings under one LiveSession history row.
 * Standalone tasks/runs/recordings keep their existing one-row-per-operation representation.
 */
fun buildHistoryItems(
    sessions: List<LiveSessionRecord>,
    tasks: List<TaskRecord>,
    runs: List<RunRecord>,
    segments: List<RecordedSegment>,
    now: Long = System.currentTimeMillis(),
): List<RecordItem> {
    val sessionIds = sessions.map { it.id }.toSet()
    val tasksBySession = tasks
        .filter { it.sessionId != null && it.sessionId in sessionIds }
        .groupBy { it.sessionId!! }
    val segmentsBySession = segments
        .filter { it.sessionId != null && it.sessionId in sessionIds }
        .groupBy { it.sessionId!! }

    val liveItems = sessions.map { session ->
        val childTasks = tasksBySession[session.id]
            .orEmpty()
            .sortedWith(compareBy<TaskRecord> { it.startedAt ?: it.createdAt }.thenBy { it.createdAt })
        val recordings = segmentsBySession[session.id]
            .orEmpty()
            .sortedBy { it.createdAt }
        val title = session.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: provisionalLiveTitle(session.source, childTasks)
        RecordItem(
            id = session.id,
            kind = RecordKind.LIVE,
            title = title,
            status = session.status,
            sourceLabel = liveSessionSourceLabel(session.source),
            createdAt = session.startedAt,
            elapsedMs = ((session.endedAt ?: now) - session.startedAt).coerceAtLeast(0),
            handling = aggregateLiveHandling(childTasks, recordings),
            cancelReason = session.cancelReason,
            steps = childTasks.flatMap { it.steps },
            session = session,
            childTasks = childTasks,
            recordings = recordings,
            exploreTree = childTasks.lastOrNull { !it.exploreTree.isNullOrBlank() }?.exploreTree,
        )
    }

    val standaloneTasks = tasks
        .filter { it.sessionId == null || it.sessionId !in sessionIds }
        .map { task ->
            RecordItem(
                id = task.id,
                kind = RecordKind.TASK,
                title = task.instruction,
                status = task.status,
                sourceLabel = TaskSource.labelFor(task.source, task.clientName),
                createdAt = task.createdAt,
                elapsedMs = ((task.finishedAt ?: now) - (task.startedAt ?: task.createdAt)).coerceAtLeast(0),
                handling = task.handling,
                error = task.error,
                errorCode = task.errorCode,
                cancelReason = task.cancelReason,
                summary = task.resultSummary,
                workflowId = task.workflowId,
                workflowVersion = task.workflowVersion,
                steps = task.steps,
                voiceTranscripts = task.voiceTranscripts,
                exploreTree = task.exploreTree,
            )
        }

    val runItems = runs.map { run ->
        RecordItem(
            id = run.id,
            kind = RecordKind.RUN,
            title = run.workflowName,
            status = run.status,
            sourceLabel = "自动化",
            createdAt = run.startedAt,
            elapsedMs = run.totalElapsedMs,
            handling = "workflow",
            error = run.error,
            errorCode = run.errorCode,
            cancelReason = run.cancelReason,
            summary = run.summary,
            workflowId = run.workflowId,
            workflowVersion = run.workflowVersion,
            steps = run.steps,
            triggerLabel = when (run.triggerType) {
                "manual" -> "手动执行"
                "manual_repeat" -> "手动重复执行"
                "schedule" -> "定时触发"
                else -> run.triggerType
            },
        )
    }

    val standaloneSegments = segments
        .filter { it.sessionId == null || it.sessionId !in sessionIds }
        .map { segment ->
            RecordItem(
                id = segment.id,
                kind = RecordKind.SEGMENT,
                title = segment.title,
                status = TaskStatus.SUCCEEDED,
                sourceLabel = "录制片段",
                createdAt = segment.createdAt,
                elapsedMs = (segment.endedAt - segment.startedAt).coerceAtLeast(0),
                handling = "record",
                steps = segment.actions.map { action ->
                    TaskStepData(
                        seq = action.seq,
                        actor = "record",
                        actionJson = action.argsJson ?: "{}",
                        actionSummary = action.summary,
                        targetSummary = action.targetSummary,
                        postcheck = action.workflowStep?.type?.let { "可转为 $it 步骤" } ?: "不可转换",
                        result = "success",
                    )
                },
                segment = segment,
            )
        }

    return (liveItems + standaloneTasks + runItems + standaloneSegments)
        .sortedByDescending { it.createdAt }
}
