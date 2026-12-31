package dev.droidcue.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

enum class TaskStatus(val wire: String) {
    QUEUED("queued"),
    RUNNING("running"),
    NEEDS_USER("needs_user"),
    SUCCEEDED("succeeded"),
    DONE_UNVERIFIED("done_unverified"),
    FAILED("failed"),
    CANCELLED("cancelled");

    val isTerminal: Boolean
        get() = this == SUCCEEDED || this == DONE_UNVERIFIED || this == FAILED || this == CANCELLED

    companion object {
        fun from(value: String?): TaskStatus = entries.firstOrNull { it.wire == value } ?: FAILED
    }
}

enum class TaskSource(val wire: String, val label: String) {
    APP("app", "手机"),
    VOICE("voice", "实时指令"),
    MCP("mcp", "MCP"),
    AUTOMATION("workflow", "自动化"),
    WEB("web", "网页");

    companion object {
        fun from(value: String?): TaskSource = entries.firstOrNull { it.wire == value } ?: APP
        fun labelFor(wire: String?, clientName: String? = null): String {
            if (wire == MCP.wire && !clientName.isNullOrBlank()) return "MCP · $clientName"
            return from(wire).label
        }
    }
}

@Serializable
data class VoiceLine(
    val text: String,
    val kind: String = "instruction", // instruction | append | stop | confirm
    val at: Long = System.currentTimeMillis(),
    /** Web Live only: task id started/continued by this instruction line (null for stop/confirm). */
    val taskId: String? = null,
)

@Serializable
data class Selector(
    val text: String? = null,
    val resourceId: String? = null,
    val contentDescription: String? = null,
    val bounds: String? = null,
) {
    val isEmpty: Boolean
        get() = text.isNullOrBlank() && resourceId.isNullOrBlank() &&
            contentDescription.isNullOrBlank() && bounds.isNullOrBlank()

    val isWeak: Boolean
        get() = text.isNullOrBlank() && resourceId.isNullOrBlank() && contentDescription.isNullOrBlank()

    val display: String
        get() = buildList {
            text?.takeIf { it.isNotBlank() }?.let { add("text=\"$it\"") }
            resourceId?.takeIf { it.isNotBlank() }?.let { add("id=\"$it\"") }
            contentDescription?.takeIf { it.isNotBlank() }?.let { add("desc=\"$it\"") }
            bounds?.takeIf { it.isNotBlank() }?.let { add("bounds=$it") }
        }.joinToString(" · ").ifBlank { "空选择器" }

    companion object {
        fun bounds(l: Int, t: Int, r: Int, b: Int): String = "$l,$t,$r,$b"
    }
}

@Serializable
data class Feature(
    val type: String = "visible_text", // visible_text | element_exists | checked
    val text: String? = null,
    val selector: Selector? = null,
) {
    val display: String
        get() = when (type) {
            "checked" -> "元素已选中 ${(selector ?: Selector(text = text)).display}"
            "element_exists" -> "元素存在 ${(selector ?: Selector(text = text)).display}"
            else -> "可见文本「${text ?: selector?.text.orEmpty()}」"
        }
}

@Serializable
data class RepeatSpec(
    val mode: String = "count", // count | until
    val count: Int = 2,
    val until: Feature? = null,
    val maxIterations: Int = 10,
    val timeoutMs: Long = 30_000,
    val intervalMs: Long = 500,
    val label: String = "",
) {
    val summary: String
        get() = if (mode == "count") "重复 $count 次" else "直到出现「${until?.display ?: "未设置特征"}」"
}

@Serializable
data class WorkflowStep(
    val id: String = newId("s"),
    val type: String = "tap",
    val label: String = "",
    val packageName: String? = null,
    val target: Selector? = null,
    val text: String? = null,
    val direction: String? = null,
    val key: String? = null,
    val url: String? = null,
    val value: Boolean? = null,
    val precondition: Feature? = null,
    val expect: Feature? = null,
    val timeoutMs: Long = 5_000,
    val retry: Int = 2,
    val backoffMs: Long = 400,
    val waitBeforeMs: Long = 0,
    val waitAfterMs: Long = 500,
    val onFail: String = "abort",
    val repeat: RepeatSpec? = null,
    val steps: List<WorkflowStep> = emptyList(),
    /**
     * B-01: structured risk floor persisted on AI-repair draft steps. WorkflowRunner merges this
     * floor into the live StepRisk assessment before confirmation, so a replaced "确定" control
     * (even with resourceId btn_delete) can never downgrade the original delete/pay/send risk.
     */
    val riskFloorText: String? = null,
    val riskFloorLevel: String? = null,
    val riskFloorRisks: List<String> = emptyList(),
    val riskFloorMustConfirm: Boolean = false,
    val riskFloorUncertain: Boolean = false,
    val riskFloorHardProtected: Boolean = false,
) {
    val isRepeat: Boolean get() = type == "repeat"
    val displayTitle: String
        get() = label.ifBlank {
            when (type) {
                "launch_app" -> "打开应用 ${packageName.orEmpty()}"
                "tap" -> "点击 ${target?.display ?: "界面元素"}"
                "type" -> "输入文本"
                "set_toggle" -> "设置开关 ${target?.display ?: ""}"
                "scroll" -> "滚动 ${direction ?: "down"}"
                "swipe" -> "滑动 ${direction ?: ""}"
                "press_key" -> "按键 ${key ?: "back"}"
                "wait_for" -> "等待 ${expect?.display ?: precondition?.display ?: "特征出现"}"
                "repeat" -> "重复块"
                else -> type
            }
        }
}

@Serializable
data class Trigger(
    val type: String = "none", // none | schedule
    val kind: String = "once", // once | daily | workdays | interval
    val time: String? = null, // HH:mm
    val atMillis: Long? = null,
    val intervalMinutes: Int? = null,
) {
    val display: String
        get() = when {
            type == "none" -> "待设置"
            kind == "daily" -> time?.let { "每天 $it" } ?: "每天"
            kind == "workdays" -> time?.let { "工作日 $it" } ?: "工作日"
            kind == "interval" -> "每 ${intervalMinutes ?: 60} 分钟"
            atMillis != null -> java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(atMillis))
            else -> "单次"
        }
}

@Serializable
data class WorkflowPolicy(
    val allowLockedRun: Boolean = false,
    val restoreLockState: Boolean = true,
    val aiFallback: Boolean = false,
    /** 单次运行中 AI 修复循环最多执行的动作总数，有效范围 1–6（使用时强制 coerceIn）。 */
    val aiFallbackMaxSteps: Int = 6,
    val sendGranted: Boolean = false,
    val deleteGranted: Boolean = false,
    val moneyGranted: Boolean = false,
    val securityGranted: Boolean = false,
    val changeGranted: Boolean = false,
    val maxDurationMs: Long = 120_000,
    /** 仅对定时自动触发生效：亮屏解锁时需空闲窗口内无用户交互。 */
    val onlyWhenIdle: Boolean = false,
    /** 空闲判定回溯窗口（秒），默认 60，有效范围 30–600。 */
    val idleThresholdSeconds: Int = 60,
    /** 仅对定时自动触发生效：未在充电时跳过并通知。 */
    val requireCharging: Boolean = false,
    /** 仅对定时自动触发生效：未连接 Wi-Fi 时跳过并通知。 */
    val requireWifi: Boolean = false,
)

@Serializable
data class WorkflowDefinition(
    val id: String = newId("wf"),
    val name: String = "",
    val version: Int = 1,
    val source: String = "manual",
    val enabled: Boolean = false,
    val draft: Boolean = false,
    val trigger: Trigger = Trigger(),
    val policy: WorkflowPolicy = WorkflowPolicy(),
    val steps: List<WorkflowStep> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun countSteps(): Int = steps.sumOf { if (it.isRepeat) it.steps.size else 1 }
}

@Serializable
data class ManualRepeatSpec(
    val mode: String = "once", // once | count | until
    val count: Int = 3,
    val until: Feature? = null,
    val maxIterations: Int = 10,
    val timeoutMs: Long = 30_000,
    val intervalMs: Long = 500,
) {
    val summary: String
        get() = when (mode) {
            "count" -> "执行 $count 次"
            "until" -> "直到出现「${until?.display ?: "未设置特征"}」"
            else -> "执行一次"
        }
}

data class TaskStepData(
    val seq: Int,
    val actor: String = "ai",
    val iterationPath: String? = null,
    val actionJson: String = "{}",
    val actionSummary: String = "",
    val targetSummary: String = "",
    val precheck: String = "",
    val postcheck: String = "",
    val result: String = "success",
    val error: String? = null,
    val elapsedMs: Long = 0,
)

data class TaskRecord(
    val id: String,
    val source: String,
    val instruction: String,
    val voiceTranscripts: List<VoiceLine> = emptyList(),
    val status: TaskStatus = TaskStatus.QUEUED,
    val cancelReason: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val resultSummary: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val clientName: String? = null,
    val workflowId: String? = null,
    val workflowVersion: Int? = null,
    val steps: List<TaskStepData> = emptyList(),
    /** How the task was handled: fast (deterministic), ai (model used), workflow, record. */
    val handling: String = "ai",
    /** Live session that owns this task; null for standalone commands. */
    val sessionId: String? = null,
    /** H-07: real side effect remains unverified; MCP pause/hold waits for human confirmation. */
    val pendingVerify: Boolean = false,
    /** Contextual follow-up task that continued/retried a previous task (null for independent tasks). */
    val continuedFromTaskId: String? = null,
    /** P3: host-built exploration tree text (success path + failed branches) for run detail display. */
    val exploreTree: String? = null,
)

data class RunRecord(
    val id: String,
    val workflowId: String,
    val workflowVersion: Int,
    val workflowName: String,
    val triggerType: String,
    val status: TaskStatus,
    val cancelReason: String? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val summary: String? = null,
    val totalElapsedMs: Long = 0,
    val steps: List<TaskStepData> = emptyList(),
)

@Serializable
data class RecordedAction(
    val seq: Int,
    val at: Long = System.currentTimeMillis(),
    val instruction: String = "",
    val summary: String = "",
    val targetSummary: String = "",
    val packageName: String? = null,
    val tool: String? = null,
    val argsJson: String? = null,
    val workflowStep: WorkflowStep? = null,
)

@Serializable
data class RecordedSegment(
    val id: String,
    val title: String,
    val source: String = "phone",
    val instruction: String = "",
    val startedAt: Long,
    val endedAt: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val actions: List<RecordedAction> = emptyList(),
    /** Live session during which this recording was made; null for standalone recordings. */
    val sessionId: String? = null,
)

data class LiveSessionRecord(
    val id: String,
    /** phone | web */
    val source: String,
    val status: TaskStatus = TaskStatus.RUNNING,
    val startedAt: Long = System.currentTimeMillis(),
    val endedAt: Long? = null,
    val createdAt: Long = startedAt,
    val cancelReason: String? = null,
    /** May be set immediately from instructions, then upgraded asynchronously by AI summary. */
    val title: String? = null,
)

enum class RecordKind { TASK, RUN, SEGMENT, LIVE }

/** Lightweight task-memory row metadata for matching without decoding every payload_json. */
data class TaskMemorySummary(
    val id: String,
    val instruction: String,
    val packageName: String,
    val expiresAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long?,
    val useCount: Int,
)

data class RecordItem(
    val id: String,
    val kind: RecordKind,
    val title: String,
    val status: TaskStatus,
    val sourceLabel: String,
    val createdAt: Long,
    val elapsedMs: Long,
    /** fast | ai | workflow | record */
    val handling: String = "ai",
    val error: String? = null,
    val errorCode: String? = null,
    val cancelReason: String? = null,
    /** Displayable terminal summary (L1: CANCELLED + source + original failure + stop reason). */
    val summary: String? = null,
    val workflowId: String? = null,
    val workflowVersion: Int? = null,
    val steps: List<TaskStepData> = emptyList(),
    val voiceTranscripts: List<VoiceLine> = emptyList(),
    val triggerLabel: String = "",
    val segment: RecordedSegment? = null,
    /** Set only for RecordKind.LIVE: packed live instruction session. */
    val session: LiveSessionRecord? = null,
    val childTasks: List<TaskRecord> = emptyList(),
    val recordings: List<RecordedSegment> = emptyList(),
    /** P3: host-built exploration tree text shown in the record detail. */
    val exploreTree: String? = null,
)

data class AuditEntry(
    val ts: Long = System.currentTimeMillis(),
    val source: String,
    val actionType: String,
    val riskLevel: String,
    val decision: String,
    val targetApp: String,
    val summary: String,
)

/** M10-02: persisted receipt facts for a pending admission/cancel compensation. */
@Serializable
data class TaskCompensationReceipt(
    val recordId: String,
    val externalId: String? = null,
    val internalId: String,
    val idempotencyKey: String? = null,
    val aliasWritten: Boolean = false,
    val taskSaved: Boolean = false,
    val idempotencyBound: Boolean = false,
)

/**
 * M10-02: durable compensation intent. Persisted before an exit cleanup is attempted and removed
 * only after the rollback/cancel cleanup succeeds, so a process restart can resume idempotently.
 */
@Serializable
data class TaskCompensationRecord(
    val internalId: String,
    val externalId: String? = null,
    val queueId: String? = null,
    val instruction: String = "",
    val receipt: TaskCompensationReceipt? = null,
    val touchIdempotency: Boolean = true,
    /** ROLLBACK_PRE_START | FINALIZE_CANCEL */
    val mode: String = "ROLLBACK_PRE_START",
    val cancelSource: String? = null,
    val lastError: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** H12-02: row loaded from task_compensations whose payload could not be decoded. */
    val payloadCorrupt: Boolean = false,
)

fun newId(prefix: String): String = "${prefix}_" + UUID.randomUUID().toString().replace("-", "").take(12)
