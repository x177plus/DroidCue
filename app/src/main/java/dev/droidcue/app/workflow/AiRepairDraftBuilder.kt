package dev.droidcue.app.workflow

import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.safety.WorkflowRepairRiskPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class AiRepairDraftResult(
    val workflow: WorkflowDefinition? = null,
    val error: String? = null,
) {
    val ok: Boolean get() = workflow != null
}

data class AiRepairRecord(
    val tool: String,
    val kind: String,
    val workflowStep: WorkflowStep?,
    val failedStepPath: String,
    val stepIndex: Int,
    val triggerCode: String,
    val triggerMessage: String,
    /** Structured failure facts persisted for H10/H11 draft reconstruction. */
    val dispatched: Boolean? = null,
    val failureStage: String? = null,
    val endCode: String? = null,
    val endMessage: String? = null,
    /** 原确定性步骤是否已派发（legacy `dispatched` alias kept for old records). */
    val originalDispatched: Boolean? = null,
    /** 该条修复动作本身是否真正派发（独立于原步骤派发事实）。 */
    val repairActionDispatched: Boolean? = null,
    /** 实际取消来源（overlay_stop / back_to_app / ...），区别于 cancelled_by_user 停代码. */
    val cancelSource: String? = null,
    /** 确定性阶段累积的原步骤风险下限（B2/阻断3），用于另存草稿保留风险语义. */
    val originalRisk: WorkflowRepairOriginalRisk? = null,
    /** H-11/8.1: 该修复动作是否经用户显式批准（确认/外部批准）。 */
    val explicitlyApproved: Boolean? = null,
    /** H-07: 真实派发但结果未证实的未决副作用终态事实。 */
    val pendingSideEffect: Boolean? = null,
)

/**
 * Persists/decodes AI repair metadata inside TaskStepData.actionJson so historical run records
 * (after process restart, without schema changes) can rebuild a repair draft.
 *
 * Layout: {"tool":"tap","args":{...},"repair":{"kind":"action|verify|terminal",
 * "failedStepPath":"...","stepIndex":1,"triggerCode":"...","triggerMessage":"...",
 * "dispatched":true,"failureStage":"...","workflowStep":{...serialized WorkflowStep...}}}
 */
object AiRepairRecordCodec {
    const val KIND_ACTION = "action"
    const val KIND_VERIFY = "verify"
    const val KIND_TERMINAL = "terminal"

    fun buildWorkflowStepForTool(tool: String, args: JsonObject): WorkflowStep? = when (tool) {
        "wait_for" -> {
            val text = args.str("text")?.trim().orEmpty()
            if (text.isBlank()) null
            else WorkflowStep(
                type = "wait_for",
                label = "等待「$text」出现",
                expect = Feature(type = "visible_text", text = text),
                timeoutMs = (args.int("timeoutMs") ?: 3000).toLong().coerceIn(100L, 60_000L),
            )
        }
        else -> null
    }

    fun encodeAction(
        rawActionJson: String,
        recordedStep: WorkflowStep?,
        failedStepPath: String,
        triggerCode: String,
        triggerMessage: String,
        stepIndex: Int,
        toolFallback: String? = null,
        argsFallback: JsonObject? = null,
        dispatched: Boolean? = null,
        failureStage: String? = null,
        repairActionDispatched: Boolean? = null,
        cancelSource: String? = null,
        originalRisk: WorkflowRepairOriginalRisk? = null,
        originalDispatched: Boolean? = null,
        explicitlyApproved: Boolean? = null,
        pendingSideEffect: Boolean? = null,
    ): String {
        val raw = runCatching { AppJson.parseToJsonElement(rawActionJson).jsonObject }.getOrNull()
            ?: JsonObject(emptyMap())
        val tool = toolFallback ?: raw["tool"]?.jsonPrimitive?.contentOrNull
            ?: recordedStep?.type ?: "unknown"
        val args = argsFallback ?: (raw["args"] as? JsonObject) ?: JsonObject(emptyMap())
        val candidate = recordedStep ?: buildWorkflowStepForTool(tool, args)
        val original = originalDispatched ?: dispatched
        val repair = buildJsonObject {
            put("kind", KIND_ACTION)
            put("failedStepPath", failedStepPath)
            put("stepIndex", stepIndex)
            put("triggerCode", triggerCode)
            put("triggerMessage", triggerMessage.take(300))
            original?.let { put("dispatched", it) }
            original?.let { put("originalDispatched", it) }
            repairActionDispatched?.let { put("repairActionDispatched", it) }
            failureStage?.let { put("failureStage", it) }
            cancelSource?.let { put("cancelSource", it.take(80)) }
            originalRisk?.let { risk ->
                put("originalRiskText", risk.riskText.take(200))
                put("originalRiskLevel", risk.assessment.level.name)
                put("originalRiskRisks", risk.assessment.allRisks.joinToString(",") { it.name })
                put("originalRiskMustConfirm", risk.assessment.mustConfirm)
                put("originalRiskUncertain", risk.uncertain)
                put("originalRiskHardProtected", risk.assessment.hardProtected)
            }
            explicitlyApproved?.let { put("explicitlyApproved", it) }
            pendingSideEffect?.let { put("pendingSideEffect", it) }
            if (candidate != null) {
                put("workflowStep", AppJson.encodeToJsonElement(WorkflowStep.serializer(), candidate))
            }
        }
        return buildJsonObject {
            put("tool", tool)
            put("args", args)
            put("repair", repair)
        }.toString()
    }

    fun encodeVerification(
        failedStepPath: String,
        triggerCode: String,
        triggerMessage: String,
        verification: String,
        dispatched: Boolean? = null,
        failureStage: String? = null,
        originalDispatched: Boolean? = null,
        repairActionDispatched: Boolean? = null,
        cancelSource: String? = null,
        originalRisk: WorkflowRepairOriginalRisk? = null,
        pendingSideEffect: Boolean? = null,
    ): String = buildJsonObject {
        put("tool", "verify")
        put("args", JsonObject(emptyMap()))
        val original = originalDispatched ?: dispatched
        put(
            "repair",
            buildJsonObject {
                put("kind", KIND_VERIFY)
                put("failedStepPath", failedStepPath)
                put("triggerCode", triggerCode)
                put("triggerMessage", triggerMessage.take(300))
                put("verification", verification.take(300))
                original?.let { put("dispatched", it) }
                original?.let { put("originalDispatched", it) }
                repairActionDispatched?.let { put("repairActionDispatched", it) }
                failureStage?.let { put("failureStage", it) }
                cancelSource?.let { put("cancelSource", it.take(80)) }
                originalRisk?.let { risk ->
                    put("originalRiskText", risk.riskText.take(200))
                    put("originalRiskLevel", risk.assessment.level.name)
                    put("originalRiskRisks", risk.assessment.allRisks.joinToString(",") { it.name })
                    put("originalRiskMustConfirm", risk.assessment.mustConfirm)
                    put("originalRiskUncertain", risk.uncertain)
                    put("originalRiskHardProtected", risk.assessment.hardProtected)
                }
                pendingSideEffect?.let { put("pendingSideEffect", it) }
            },
        )
    }.toString()

    fun encodeTerminal(
        failedStepPath: String,
        triggerCode: String,
        triggerMessage: String,
        code: String,
        message: String,
        dispatched: Boolean? = null,
        failureStage: String? = null,
        originalDispatched: Boolean? = null,
        repairActionDispatched: Boolean? = null,
        cancelSource: String? = null,
        originalRisk: WorkflowRepairOriginalRisk? = null,
        pendingSideEffect: Boolean? = null,
        explicitlyApproved: Boolean? = null,
    ): String = buildJsonObject {
        put("tool", "terminal")
        put("args", JsonObject(emptyMap()))
        val original = originalDispatched ?: dispatched
        put(
            "repair",
            buildJsonObject {
                put("kind", KIND_TERMINAL)
                put("failedStepPath", failedStepPath)
                put("triggerCode", triggerCode)
                put("triggerMessage", triggerMessage.take(300))
                put("endCode", code)
                put("endMessage", message.take(300))
                original?.let { put("dispatched", it) }
                original?.let { put("originalDispatched", it) }
                repairActionDispatched?.let { put("repairActionDispatched", it) }
                failureStage?.let { put("failureStage", it) }
                cancelSource?.let { put("cancelSource", it.take(80)) }
                originalRisk?.let { risk ->
                    put("originalRiskText", risk.riskText.take(200))
                    put("originalRiskLevel", risk.assessment.level.name)
                    put("originalRiskRisks", risk.assessment.allRisks.joinToString(",") { it.name })
                    put("originalRiskMustConfirm", risk.assessment.mustConfirm)
                    put("originalRiskUncertain", risk.uncertain)
                    put("originalRiskHardProtected", risk.assessment.hardProtected)
                }
                pendingSideEffect?.let { put("pendingSideEffect", it) }
                explicitlyApproved?.let { put("explicitlyApproved", it) }
            },
        )
    }.toString()

    fun decode(step: TaskStepData): AiRepairRecord? {
        if (step.actor != "ai_repair") return null
        val obj = runCatching { AppJson.parseToJsonElement(step.actionJson).jsonObject }.getOrNull()
            ?: return null
        val tool = obj["tool"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val args = obj["args"] as? JsonObject ?: JsonObject(emptyMap())
        val repair = obj["repair"] as? JsonObject
        val kind = repair?.get("kind")?.jsonPrimitive?.contentOrNull
            ?: if (tool == "verify") KIND_VERIFY else if (tool == "terminal") KIND_TERMINAL else KIND_ACTION
        val failedPath = repair?.get("failedStepPath")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: basePathOf(step.iterationPath)
        val stepIndex = repair?.get("stepIndex")?.jsonPrimitive?.intOrNull ?: 0
        val triggerCode = repair?.get("triggerCode")?.jsonPrimitive?.contentOrNull.orEmpty()
        val triggerMessage = repair?.get("triggerMessage")?.jsonPrimitive?.contentOrNull.orEmpty()
        val workflowStep = (repair?.get("workflowStep") as? JsonObject)?.let { element ->
            runCatching { AppJson.decodeFromJsonElement(WorkflowStep.serializer(), element) }.getOrNull()
        } ?: buildWorkflowStepForTool(tool, args)
        val legacyDispatched = repair?.get("dispatched")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        val explicitOriginal = repair?.get("originalDispatched")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        val repairDispatched = repair?.get("repairActionDispatched")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        fun repairStr(name: String): String? = repair?.get(name)?.jsonPrimitive?.contentOrNull
        return AiRepairRecord(
            tool = tool,
            kind = kind,
            workflowStep = workflowStep,
            failedStepPath = failedPath,
            stepIndex = stepIndex,
            triggerCode = triggerCode,
            triggerMessage = triggerMessage,
            dispatched = explicitOriginal ?: legacyDispatched,
            failureStage = repairStr("failureStage"),
            endCode = repairStr("endCode"),
            endMessage = repairStr("endMessage"),
            originalDispatched = explicitOriginal ?: legacyDispatched,
            repairActionDispatched = repairDispatched,
            cancelSource = repairStr("cancelSource"),
            originalRisk = WorkflowRepairRiskPolicy.decodeFloor(
                riskText = repairStr("originalRiskText"),
                level = repairStr("originalRiskLevel"),
                risks = repairStr("originalRiskRisks"),
                mustConfirm = repairStr("originalRiskMustConfirm"),
                uncertain = repairStr("originalRiskUncertain"),
                hardProtected = repairStr("originalRiskHardProtected"),
            ),
            explicitlyApproved = repairStr("explicitlyApproved")?.toBooleanStrictOrNull(),
            pendingSideEffect = repairStr("pendingSideEffect")?.toBooleanStrictOrNull(),
        )
    }

    fun basePathOf(iterationPath: String?): String {
        val raw = iterationPath?.trim().orEmpty()
        val idx = raw.indexOf(".repair[")
        return if (idx >= 0) raw.substring(0, idx) else raw
    }

    fun normalizeFailedPath(raw: String?): String {
        var path = basePathOf(raw).trim()
        // Manual outer repeat prefix is not part of the workflow template path.
        val outer = Regex("^run_repeat\\[\\d+]\\.(.+)$").find(path)
        if (outer != null) path = outer.groupValues[1]
        return path.trimEnd('.')
    }
}

internal data class ParsedStepPath(val topIndex: Int, val childIndex: Int? = null)

internal fun parseWorkflowStepPath(raw: String): ParsedStepPath? {
    val info = parseRepairEpisodePath(raw) ?: return null
    return ParsedStepPath(info.topIndex, info.childIndex)
}

/** Full repair path including manual outer round and repeat-block iteration (H12). */
internal data class RepairEpisodePath(
    val fullPath: String,
    val manualRound: Int?,
    val topIndex: Int,
    val blockIteration: Int?,
    val childIndex: Int?,
) {
    val templateKey: TemplateStepKey get() = TemplateStepKey(topIndex, childIndex)
    val templateLabel: String
        get() = if (childIndex == null) "${topIndex + 1}" else "${topIndex + 1}.repeat[?].${childIndex + 1}"
}

internal data class TemplateStepKey(val topIndex: Int, val childIndex: Int?)

internal fun parseRepairEpisodePath(raw: String): RepairEpisodePath? {
    val full = AiRepairRecordCodec.basePathOf(raw).trim().trimEnd('.')
    if (full.isEmpty()) return null
    val match = Regex("^(?:run_repeat\\[(\\d+)]\\.)?(\\d+)(?:\\.repeat\\[(\\d+)]\\.(\\d+))?$")
        .matchEntire(full) ?: return null
    val roundRaw = match.groupValues[1]
    val topRaw = match.groupValues[2]
    val blockRaw = match.groupValues[3]
    val childRaw = match.groupValues[4]
    val round = if (roundRaw.isEmpty()) null else roundRaw.toIntOrNull()?.takeIf { it >= 1 } ?: return null
    val top = topRaw.toIntOrNull()?.minus(1)?.takeIf { it >= 0 } ?: return null
    val hasBlock = blockRaw.isNotEmpty() || childRaw.isNotEmpty()
    val block = if (!hasBlock) null else blockRaw.toIntOrNull()?.takeIf { it >= 1 } ?: return null
    val child = if (!hasBlock) null else childRaw.toIntOrNull()?.minus(1)?.takeIf { it >= 0 } ?: return null
    return RepairEpisodePath(full, round, top, block, child)
}

/** H10 status of one full repair path episode (for UI visibility and explicit builder errors). */
internal data class RepairEpisodeStatus(
    val fullPath: String,
    val parseOk: Boolean,
    val recordsParseOk: Boolean,
    val verifyOk: Boolean,
    val stopped: Boolean,
    val terminalCode: String?,
    val successfulActions: Int,
    val actionsReplayable: Boolean,
    val triggerCode: String,
) {
    val complete: Boolean
        get() = parseOk && recordsParseOk && verifyOk && !stopped && actionsReplayable
}

internal fun analyzeRepairEpisodes(steps: List<TaskStepData>): List<RepairEpisodeStatus> {
    val repairSteps = steps.filter { it.actor == "ai_repair" }
    if (repairSteps.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<Pair<TaskStepData, AiRepairRecord?>>>()
    for (step in repairSteps) {
        val record = AiRepairRecordCodec.decode(step)
        val rawPath = record?.failedStepPath?.takeIf { it.isNotBlank() }
            ?: AiRepairRecordCodec.basePathOf(step.iterationPath)
        val full = AiRepairRecordCodec.basePathOf(rawPath).trim().trimEnd('.')
        grouped.getOrPut(full.ifBlank { "?" }) { mutableListOf() } += step to record
    }
    return grouped.map { (path, entries) ->
        val recordsParseOk = entries.all { it.second != null }
        val parsed = parseRepairEpisodePath(path)
        val records = entries.mapNotNull { it.second }
        val terminal = entries.firstOrNull { (step, record) ->
            record?.kind == AiRepairRecordCodec.KIND_TERMINAL ||
                step.iterationPath?.contains(".repair[stop]") == true
        }
        val verifyOk = entries.any { (step, record) ->
            record?.kind == AiRepairRecordCodec.KIND_VERIFY && step.result == "success"
        }
        val successful = entries.filter { (step, record) ->
            record?.kind == AiRepairRecordCodec.KIND_ACTION && step.result == "success"
        }
        val actionsReplayable = successful.all { (_, record) -> record != null && isReplayableRecord(record) }
        RepairEpisodeStatus(
            fullPath = path,
            parseOk = parsed != null,
            recordsParseOk = recordsParseOk,
            verifyOk = verifyOk,
            stopped = terminal != null,
            terminalCode = terminal?.second?.endCode,
            successfulActions = successful.size,
            actionsReplayable = actionsReplayable,
            triggerCode = records.firstOrNull { it.kind == AiRepairRecordCodec.KIND_ACTION }?.triggerCode
                ?: records.firstOrNull()?.triggerCode.orEmpty(),
        )
    }
}

private fun isReplayableRecord(record: AiRepairRecord): Boolean = when (record.tool) {
    "swipe" -> false
    "scroll" -> record.workflowStep?.target != null && record.workflowStep.target?.isEmpty == false
    "set_toggle" -> record.workflowStep != null && record.workflowStep!!.value != null
    "wait_for", "wait" -> true
    else -> record.workflowStep != null
}

/**
 * Pure draft builder for "将修复另存为草稿" (FR-W16): replaces failed deterministic steps with the
 * corresponding successful AI repair actions, keeps all other steps, and never mutates the source
 * workflow. Refuses with an explicit error when records cannot be reconstructed safely:
 * - requires a successful verify record and no stop/terminal record per full episode path (H10);
 * - groups repair records by the full path including run_repeat[n] / repeat[n] (H12);
 * - merges semantically identical multi-round replacements, rejects conflicts (H12);
 * - keeps an already-effective original action for post-dispatch wait-only repairs (H11);
 * - rejects gestures/scrolls that cannot be replayed equivalently (H13/H14);
 * - allocates a unique name within the existing workflow name rules (L2).
 */
object AiRepairDraftBuilder {
    private const val NAME_SUFFIX = " · AI 修复草稿"
    private val POSTCHECK_WIRE = RepairableFailureKind.POSTCHECK_FAILED.wire
    private val PRECONDITION_WIRE = RepairableFailureKind.PRECONDITION_TIMEOUT.wire

    fun build(
        original: WorkflowDefinition,
        steps: List<TaskStepData>,
        now: Long = System.currentTimeMillis(),
        idFactory: () -> String = { newId("wf") },
        stepIdFactory: () -> String = { newId("s") },
        existing: List<WorkflowDefinition> = emptyList(),
        existingNames: List<String> = emptyList(),
    ): AiRepairDraftResult {
        val repairSteps = steps.filter { it.actor == "ai_repair" }.sortedBy { it.seq }
        if (repairSteps.isEmpty()) return AiRepairDraftResult(error = "本次运行没有 AI 修复步骤")
        // T5/H-11: database step rows must independently have valid, unique, contiguous seq values
        // starting at 1. Sorting action rows cannot detect a deleted/missing database row.
        val seqError = validateDatabaseSequences(steps)
        if (seqError != null) return AiRepairDraftResult(error = seqError)

        val decoded = mutableListOf<Pair<TaskStepData, AiRepairRecord>>()
        for (step in repairSteps) {
            val record = AiRepairRecordCodec.decode(step)
                ?: return AiRepairDraftResult(error = "AI 修复记录无法解析（seq=${step.seq}），无法生成草稿")
            decoded += step to record
        }

        val grouped = LinkedHashMap<String, MutableList<Pair<TaskStepData, AiRepairRecord>>>()
        for ((step, record) in decoded) {
            val rawPath = record.failedStepPath.ifBlank {
                AiRepairRecordCodec.basePathOf(step.iterationPath)
            }
            val fullPath = AiRepairRecordCodec.basePathOf(rawPath).trim().trimEnd('.')
            if (parseRepairEpisodePath(fullPath) == null) {
                return AiRepairDraftResult(
                    error = "无法识别 AI 修复对应的失败步骤路径：${fullPath.ifBlank { step.iterationPath.orEmpty() }}",
                )
            }
            grouped.getOrPut(fullPath) { mutableListOf() } += step to record
        }
        if (grouped.isEmpty()) {
            return AiRepairDraftResult(error = "AI 修复记录中没有成功的可重建动作，无法生成草稿")
        }

        data class Episode(
            val path: RepairEpisodePath,
            val replacement: List<WorkflowStep>,
        )

        val episodes = mutableListOf<Episode>()
        for ((fullPath, entries) in grouped) {
            val episodePath = parseRepairEpisodePath(fullPath)
                ?: return AiRepairDraftResult(error = "无法识别 AI 修复对应的失败步骤路径：$fullPath")
            val terminal = entries.firstOrNull { (step, record) ->
                record.kind == AiRepairRecordCodec.KIND_TERMINAL ||
                    step.iterationPath?.contains(".repair[stop]") == true
            }
            if (terminal != null) {
                val code = terminal.second.endCode?.takeIf { it.isNotBlank() } ?: "terminal"
                return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的修复最终失败或中途停止（$code），无法生成草稿",
                )
            }
            val verifyEntries = entries.filter { (_, record) -> record.kind == AiRepairRecordCodec.KIND_VERIFY }
            val verifySuccess = verifyEntries.singleOrNull()?.takeIf { (step, _) -> step.result == "success" }
            if (verifySuccess == null) {
                return AiRepairDraftResult(
                    error = if (verifyEntries.size > 1) {
                        "失败步骤 $fullPath 存在多个完成校验（verify）记录，无法唯一重建草稿"
                    } else {
                        "失败步骤 $fullPath 缺少成功完成校验（verify）记录，无法生成草稿"
                    },
                )
            }
            // T5: validate recorded order/sequence BEFORE any sorting; missing or out-of-order
            // stepIndex records cannot be silently repaired by sorting them back into order.
            val actionEntries = entries
                .filter { (_, record) -> record.kind == AiRepairRecordCodec.KIND_ACTION }
                .sortedBy { it.first.seq }
            val actionIndices = actionEntries.map { it.second.stepIndex }
            if (actionIndices.isEmpty() || actionIndices.firstOrNull() != 1 ||
                actionIndices.any { it <= 0 } ||
                actionIndices.zipWithNext().any { (a, b) -> b != a + 1 }
            ) {
                return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的修复动作记录步骤序号缺失或乱序，无法唯一重建草稿",
                )
            }
            val successfulActions = actionEntries.filter { (step, _) -> step.result == "success" }
            val indices = successfulActions.map { it.second.stepIndex }
            if (indices.any { it <= 0 } || indices.zipWithNext().any { (a, b) -> b <= a }) {
                return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 存在多次修复记录或步骤序号无法排序，无法唯一重建草稿",
                )
            }
            // H-11/8.1: verify must be the final record after every action; actions after verify
            // or non-final completion records are rejected (never silently re-ordered).
            val orderedEntries = entries.sortedBy { it.first.seq }
            val verifyStep = verifySuccess.first
            if (orderedEntries.lastOrNull() !== verifySuccess ||
                actionEntries.any { (step, _) -> step.seq >= verifyStep.seq } ||
                entries.any { (step, record) ->
                    record.kind == AiRepairRecordCodec.KIND_VERIFY && step !== verifyStep
                }
            ) {
                return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的完成校验（verify）必须位于最后动作之后且唯一，无法重建草稿",
                )
            }
            // Successful changing actions must carry the real dispatch fact at the system boundary.
            val readOnlyTools = setOf("wait_for", "wait")
            if (successfulActions.any { (_, record) ->
                    record.tool !in readOnlyTools && record.repairActionDispatched != true
                }
            ) {
                return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的成功变更动作缺少真实派发事实（repairActionDispatched），无法证明已执行，拒绝生成草稿",
                )
            }
            val originalStep = resolveTemplateStep(original, episodePath)
                ?: return AiRepairDraftResult(
                    error = "AI 修复记录指向不存在的失败步骤路径：$fullPath",
                )
            if (episodePath.childIndex == null && originalStep.isRepeat) {
                return AiRepairDraftResult(
                    error = "失败步骤路径 ${episodePath.topIndex + 1} 指向重复块，无法用动作替换，请手动处理",
                )
            }
            val triggerCode = entries.firstOrNull { it.second.kind == AiRepairRecordCodec.KIND_ACTION }
                ?.second?.triggerCode
                ?: entries.first().second.triggerCode
            // 原步骤派发事实与修复动作派发事实分开读取（新记录有独立字段，旧记录仅兼容 alias）。
            val originalDispatched = entries.any { (_, record) ->
                record.originalDispatched == true || record.dispatched == true
            }
            val postDispatch = originalDispatched || triggerCode == POSTCHECK_WIRE
            val originalRiskFloor = accumulatedRiskFloor(entries, originalStep, original.policy)
            val failedActions = actionEntries.filter { (step, _) -> step.result != "success" }
            val waitOnly = successfulActions.all { (_, record) ->
                record.tool == "wait_for" || record.tool == "wait"
            }
            val replacement: List<WorkflowStep> = if (waitOnly) {
                if (originalStep.type != "wait_for" && !postDispatch) {
                    return AiRepairDraftResult(
                        error = "失败步骤 $fullPath 的修复没有可重建的成功动作，无法生成草稿",
                    )
                }
                val adjusted = adjustWaitOnlyRepair(
                    originalStep = originalStep,
                    successfulActions = successfulActions,
                    postDispatch = postDispatch,
                    failedActions = failedActions,
                    repairElapsedMs = verifySuccess.first.elapsedMs,
                ) ?: return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 无法等价保留原动作并调整等待/后置条件，无法生成草稿",
                )
                preserveRiskSemantics(
                    replacement = listOf(adjusted),
                    originalStep = originalStep,
                    risk = originalRiskFloor,
                    policy = original.policy,
                ) ?: return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的原步骤风险语义无法在草稿中保留，拒绝生成草稿",
                )
            } else {
                val converted = mutableListOf<WorkflowStep>()
                for ((stepData, record) in successfulActions) {
                    if (record.tool == "swipe") {
                        return AiRepairDraftResult(
                            error = "AI 修复动作「${stepData.actionSummary.ifBlank { "滑动" }}」无法等价重建（滑动轨迹/位置/时长无法表达），无法生成草稿",
                        )
                    }
                    if (record.tool == "scroll") {
                        val candidate = record.workflowStep
                        if (candidate == null || candidate.target == null || candidate.target.isEmpty) {
                            return AiRepairDraftResult(
                                error = "AI 修复动作「${stepData.actionSummary.ifBlank { "滚动" }}」缺少可重定位的滚动容器，无法等价重建",
                            )
                        }
                    }
                    if (record.tool == "set_toggle" && record.workflowStep?.value == null) {
                        return AiRepairDraftResult(
                            error = "AI 修复动作「${stepData.actionSummary.ifBlank { "开关" }}」缺少目标开关值，无法等价重建",
                        )
                    }
                    // 高危6/H14: a switch-setting step must replay as idempotent set_toggle with the
                    // original target value; tap/flip or a different value can flip the wrong way.
                    if (originalStep.type == "set_toggle") {
                        val candidate = record.workflowStep
                        if (record.tool != "set_toggle" || candidate == null ||
                            (originalStep.value != null && candidate.value != originalStep.value)
                        ) {
                            return AiRepairDraftResult(
                                error = "失败步骤 $fullPath 原为开关设置，修复动作不是带原目标值的 set_toggle，无法保证草稿回放幂等",
                            )
                        }
                    }
                    val candidate = record.workflowStep
                        ?: return AiRepairDraftResult(
                            error = "AI 修复动作「${stepData.actionSummary.ifBlank { record.tool }}」无法转回流程步骤（工具 ${record.tool.ifBlank { "未知" }} 不支持或缺少目标信息）",
                        )
                    converted += candidate
                }
                val withPackage = converted.map { candidate ->
                    if (candidate.packageName.isNullOrBlank() && !originalStep.packageName.isNullOrBlank()) {
                        candidate.copy(packageName = originalStep.packageName)
                    } else {
                        candidate
                    }
                }.toMutableList()
                // H11: an original expect postcondition must survive replacement.
                val originalExpect = originalStep.expect
                if (originalExpect != null && !postDispatch) {
                    val last = withPackage.last()
                    if (last.expect == null) {
                        withPackage[withPackage.lastIndex] = last.copy(
                            expect = originalExpect,
                            timeoutMs = maxOf(last.timeoutMs, originalStep.timeoutMs).coerceIn(100L, 60_000L),
                        )
                    } else if (last.expect != originalExpect) {
                        withPackage += WorkflowStep(
                            type = "wait_for",
                            label = "等待原步骤后置特征出现",
                            packageName = originalStep.packageName,
                            expect = originalExpect,
                            timeoutMs = originalStep.timeoutMs.coerceIn(100L, 60_000L),
                        )
                    }
                }
                val finalReplacement: List<WorkflowStep> = if (postDispatch) {
                    // 高危9/H11: an already-effective original action must not be silently replaced
                    // by a non-wait action chain unless the chain is provably identical to it.
                    val equivalent = withPackage.size == 1 && semanticallySameAction(withPackage[0], originalStep)
                    if (!equivalent) {
                        return AiRepairDraftResult(
                            error = "失败步骤 $fullPath 的原动作已派发/已生效，修复包含非纯等待动作且无法证明等价动作链，拒绝生成草稿",
                        )
                    }
                    val adjusted = adjustWaitOnlyRepair(
                        originalStep = originalStep,
                        successfulActions = emptyList(),
                        postDispatch = true,
                        failedActions = failedActions,
                        repairElapsedMs = verifySuccess.first.elapsedMs,
                    ) ?: return AiRepairDraftResult(
                        error = "失败步骤 $fullPath 无法等价保留原动作并调整等待/后置条件，无法生成草稿",
                    )
                    listOf(adjusted)
                } else {
                    withOriginalPrecondition(withPackage.toList(), originalStep)
                }
                preserveRiskSemantics(
                    replacement = finalReplacement,
                    originalStep = originalStep,
                    risk = originalRiskFloor,
                    policy = original.policy,
                ) ?: return AiRepairDraftResult(
                    error = "失败步骤 $fullPath 的原步骤风险语义无法在草稿中保留，拒绝生成草稿",
                )
            }
            episodes += Episode(episodePath, replacement)
        }

        // H12: merge episodes mapping to the same template position only when semantically identical.
        val merged = LinkedHashMap<TemplateStepKey, MutableList<Episode>>()
        for (episode in episodes) {
            merged.getOrPut(episode.path.templateKey) { mutableListOf() } += episode
        }
        val replacements = LinkedHashMap<TemplateStepKey, List<WorkflowStep>>()
        for ((key, group) in merged) {
            val first = group.first()
            val equivalent = group.all { semanticallyEquivalent(first.replacement, it.replacement) }
            if (!equivalent) {
                val paths = group.joinToString("、") { it.path.fullPath }
                return AiRepairDraftResult(
                    error = "模板位置 ${first.path.templateLabel} 在不同轮次存在多次修复冲突（$paths），语义不一致，无法合并为草稿",
                )
            }
            replacements[key] = first.replacement
        }

        val result = mutableListOf<WorkflowStep>()
        val consumedTop = mutableSetOf<Int>()
        val consumedChild = mutableSetOf<Pair<Int, Int>>()
        original.steps.forEachIndexed { topIndex, topStep ->
            val topReplacement = replacements[TemplateStepKey(topIndex, null)]
            if (topReplacement != null) {
                if (topStep.isRepeat) {
                    return AiRepairDraftResult(
                        error = "失败步骤路径 ${topIndex + 1} 指向重复块，无法用动作替换，请手动处理",
                    )
                }
                result += topReplacement.map { freshIds(it, stepIdFactory) }
                consumedTop += topIndex
            } else if (topStep.isRepeat) {
                val newChildren = mutableListOf<WorkflowStep>()
                topStep.steps.forEachIndexed { childIndex, child ->
                    val childReplacement = replacements[TemplateStepKey(topIndex, childIndex)]
                    if (childReplacement != null) {
                        newChildren += childReplacement.map { freshIds(it, stepIdFactory) }
                        consumedChild += topIndex to childIndex
                    } else {
                        newChildren += child
                    }
                }
                result += if (newChildren != topStep.steps) topStep.copy(steps = newChildren) else topStep
            } else {
                result += topStep
            }
        }
        if (consumedTop.size != replacements.keys.count { it.childIndex == null } ||
            consumedChild.size != replacements.keys.count { it.childIndex != null }
        ) {
            val unmatched = buildList {
                replacements.keys.filter { it.childIndex == null && it.topIndex !in consumedTop }
                    .forEach { add((it.topIndex + 1).toString()) }
                replacements.keys.filter { it.childIndex != null && (it.topIndex to it.childIndex!!) !in consumedChild }
                    .forEach { key -> add("${key.topIndex + 1}.repeat[?].${key.childIndex!! + 1}") }
            }
            return AiRepairDraftResult(
                error = "AI 修复记录指向不存在的失败步骤路径：${unmatched.distinct().joinToString("、")}",
            )
        }

        val existingNameList = (existing.map { it.name } + existingNames).filter { it.isNotBlank() }
        val draft = WorkflowDefinition(
            id = idFactory(),
            name = uniqueDraftName(original.name, existingNameList),
            version = 1,
            source = "ai_repair",
            enabled = false,
            draft = true,
            trigger = Trigger(type = "none"),
            policy = WorkflowPolicy(),
            steps = result,
            createdAt = now,
            updatedAt = now,
        )
        val errors = WorkflowValidator.validate(draft)
        if (errors.isNotEmpty()) {
            return AiRepairDraftResult(error = "AI 修复草稿未通过校验：${errors.joinToString("；")}")
        }
        return AiRepairDraftResult(workflow = draft)
    }

    fun build(
        original: WorkflowDefinition,
        run: dev.droidcue.app.data.RunRecord,
        now: Long = System.currentTimeMillis(),
        existing: List<WorkflowDefinition> = emptyList(),
    ): AiRepairDraftResult = build(
        original = original,
        steps = run.steps,
        now = now,
        existing = existing,
    )

    fun build(
        original: WorkflowDefinition,
        task: dev.droidcue.app.data.TaskRecord,
        now: Long = System.currentTimeMillis(),
        existing: List<WorkflowDefinition> = emptyList(),
    ): AiRepairDraftResult = build(
        original = original,
        steps = task.steps,
        now = now,
        existing = existing,
    )

    private fun validateDatabaseSequences(steps: List<TaskStepData>): String? {
        if (steps.isEmpty()) return "运行记录为空，无法生成草稿"
        val seqs = steps.map { it.seq }
        if (seqs.any { it <= 0 }) {
            return "数据库步骤序号缺失或无效（seq=${seqs.filter { it <= 0 }.joinToString(",")}），无法唯一重建草稿"
        }
        val sorted = seqs.sorted()
        if (sorted.distinct().size != sorted.size) {
            return "数据库步骤序号存在重复（${sorted.joinToString(",")}），无法唯一重建草稿"
        }
        if (sorted.first() != 1 || sorted.zipWithNext().any { (a, b) -> b != a + 1 }) {
            return "数据库步骤序号不连续（${sorted.joinToString(",")}），可能缺少步骤记录，无法唯一重建草稿"
        }
        return null
    }

    fun hasCompletedVerifiedRepair(steps: List<TaskStepData>): Boolean {
        val groups = analyzeRepairEpisodes(steps)
        return groups.isNotEmpty() && groups.all { it.complete }
    }

    /** L2: unique name within the existing 40-char name rules; consecutive saves never collide. */
    fun uniqueDraftName(originalName: String, existingNames: List<String>): String {
        val base = originalName.trim().ifBlank { "流程" }
        val existingNorm = existingNames.map { AutomationCommandResolver.normalizeName(it) }.toSet()
        var attempt = 1
        while (true) {
            val suffix = if (attempt == 1) NAME_SUFFIX else "$NAME_SUFFIX $attempt"
            val room = (AutomationCommandResolver.MAX_NAME_LENGTH - suffix.length).coerceAtLeast(1)
            var prefix = base.take(room).trimEnd()
            if (prefix.none { it.isLetterOrDigit() }) prefix = "流程".take(room)
            var candidate = (prefix + suffix).take(AutomationCommandResolver.MAX_NAME_LENGTH)
            if (candidate.none { it.isLetterOrDigit() }) candidate = "流程" + suffix
            if (AutomationCommandResolver.normalizeName(candidate) !in existingNorm) return candidate
            attempt++
        }
    }

    private fun resolveTemplateStep(original: WorkflowDefinition, path: RepairEpisodePath): WorkflowStep? {
        val top = original.steps.getOrNull(path.topIndex) ?: return null
        val childIndex = path.childIndex ?: return top
        if (!top.isRepeat) return null
        return top.steps.getOrNull(childIndex)
    }

    private fun accumulatedRiskFloor(
        entries: List<Pair<TaskStepData, AiRepairRecord>>,
        originalStep: WorkflowStep,
        policy: WorkflowPolicy,
    ): WorkflowRepairOriginalRisk {
        var risk = WorkflowFallbackPolicy.originalStepRisk(
            step = originalStep,
            targetPackage = originalStep.packageName.orEmpty(),
            policy = policy,
        )
        for ((_, record) in entries) {
            val recorded = record.originalRisk ?: continue
            risk = WorkflowRepairRiskPolicy.accumulate(
                base = risk,
                liveRiskText = recorded.riskText,
                liveAssessment = recorded.assessment,
                uncertain = recorded.uncertain,
            )
        }
        return risk
    }

    /**
     * B2/阻断3: a saved draft must keep the original step's risk floor/semantics. The original
     * label/risk text is kept (or combined) on replacement action steps; when no expressible
     * semantic label reproduces the required risk/uncertainty, saving is refused.
     */
    private fun preserveRiskSemantics(
        replacement: List<WorkflowStep>,
        originalStep: WorkflowStep,
        risk: WorkflowRepairOriginalRisk,
        policy: WorkflowPolicy,
    ): List<WorkflowStep>? {
        if (!risk.hasRisk) return replacement
        if (replacement.isEmpty()) return null
        val baseLabel = originalStep.label.trim().ifBlank { originalStep.displayTitle.trim() }
        val riskText = risk.riskText.trim()
        val labels = listOf(
            baseLabel,
            riskText,
            RiskTextPolicy.join(baseLabel, riskText),
        ).map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val requiredRisks = risk.assessment.allRisks
        val pkg = originalStep.packageName.orEmpty()

        fun evaluates(step: WorkflowStep, label: String): Boolean {
            val candidate = step.copy(label = label)
            val assessed = WorkflowFallbackPolicy.originalStepRisk(
                step = candidate,
                targetPackage = candidate.packageName?.takeIf { it.isNotBlank() } ?: pkg,
                policy = policy,
            )
            val allRisksPresent = requiredRisks.all { risk ->
                risk in assessed.assessment.allRisks || assessed.assessment.level == risk
            }
            val confirmOk = if (risk.assessment.mustConfirm || risk.uncertain) {
                assessed.assessment.mustConfirm || assessed.uncertain ||
                    assessed.assessment.level != RiskLevel.NONE || assessed.assessment.hardProtected
            } else true
            val uncertainOk = !risk.uncertain || confirmOk
            return allRisksPresent && confirmOk && uncertainOk
        }

        // B-01: persist the structured risk floor on every replacement step (merged live into
        // WorkflowRunner's StepRisk before confirmation) and keep the original/live risk text as
        // readable label when possible; unlike the old heuristic, replay no longer depends on the
        // replacement control's own label/resourceId reproducing the risk words.
        return replacement.map { step ->
            val chosen = if (step.type == "wait_for" || step.type == "wait") {
                step.label
            } else {
                labels.firstOrNull { label -> evaluates(step, label) } ?: step.label.ifBlank { baseLabel }
            }
            risk.attachTo(step.copy(label = chosen))
        }
    }

    /**
     * H-11: restore the original step's precondition before the replacement action chain. The
     * precondition gates the chain start; if the first replacement already carries a wait_for
     * feature that differs, a dedicated leading wait_for step is prepended.
     */
    private fun withOriginalPrecondition(
        replacement: List<WorkflowStep>,
        originalStep: WorkflowStep,
    ): List<WorkflowStep> {
        val pre = originalStep.precondition ?: return replacement
        if (replacement.isEmpty()) return replacement
        val first = replacement.first()
        if (first.precondition == pre) return replacement
        if (first.precondition == null) {
            if (first.type == "wait_for") {
                if (first.expect == null) {
                    return listOf(
                        first.copy(
                            expect = pre,
                            timeoutMs = maxOf(first.timeoutMs, originalStep.timeoutMs).coerceIn(100L, 60_000L),
                        ),
                    ) + replacement.drop(1)
                }
            } else {
                return listOf(
                    first.copy(
                        precondition = pre,
                        timeoutMs = maxOf(first.timeoutMs, originalStep.timeoutMs).coerceIn(100L, 60_000L),
                    ),
                ) + replacement.drop(1)
            }
        }
        return listOf(
            WorkflowStep(
                type = "wait_for",
                label = "等待原步骤前置特征出现",
                packageName = originalStep.packageName,
                expect = pre,
                timeoutMs = originalStep.timeoutMs.coerceIn(100L, 60_000L),
                retry = 0,
            ),
        ) + replacement
    }

    /** Compares two actions ignoring ids/labels/timeouts/expects (only executable semantics). */
    private fun semanticallySameAction(a: WorkflowStep, b: WorkflowStep): Boolean =
        a.type == b.type &&
            a.packageName == b.packageName &&
            a.target == b.target &&
            a.text == b.text &&
            a.direction == b.direction &&
            a.key == b.key &&
            a.url == b.url &&
            a.value == b.value

    private fun adjustWaitOnlyRepair(
        originalStep: WorkflowStep,
        successfulActions: List<Pair<TaskStepData, AiRepairRecord>>,
        postDispatch: Boolean,
        failedActions: List<Pair<TaskStepData, AiRepairRecord>> = emptyList(),
        /** Actual elapsed time of the full repair episode (persisted on repair[verify]). */
        repairElapsedMs: Long = 0L,
    ): WorkflowStep? {
        var adjusted = originalStep
        val originalTimeout = originalStep.timeoutMs.coerceIn(100L, 60_000L)
        var timeout = originalTimeout
        var addedWaitFor = false
        var waitForTimeoutMs = 0L
        var fixedWaitMs = 0L
        fun acceptFeature(feature: Feature): Boolean {
            if (adjusted.expect == null) {
                adjusted = adjusted.copy(expect = feature)
                return true
            }
            // Multiple different postcondition features cannot be represented by one adjusted
            // original step without changing semantics.
            return adjusted.expect == feature
        }
        for ((stepData, record) in successfulActions) {
            when (record.tool) {
                "wait_for" -> {
                    val candidate = record.workflowStep ?: return null
                    val feature = candidate.expect ?: return null
                    addedWaitFor = true
                    waitForTimeoutMs += candidate.timeoutMs.coerceIn(100L, 60_000L)
                    if (!acceptFeature(feature)) return null
                }
                "wait" -> {
                    val ms = runCatching {
                        AppJson.parseToJsonElement(stepData.actionJson).jsonObject["args"]
                            ?.jsonObject?.get("ms")?.jsonPrimitive?.intOrNull
                    }.getOrNull() ?: 0
                    fixedWaitMs += ms.toLong().coerceIn(0L, 10_000L)
                }
                else -> return null
            }
        }
        // H-11: a pure wait chain may include earlier repair wait_for calls that legitimately
        // timed out; their consumed windows are part of the total replay window. Any failed
        // action whose wait-timeout semantics cannot be proven (parameter/tool error, failed
        // fixed wait, or non-wait action) makes the chain unrepresentable (fail closed).
        for ((stepData, record) in failedActions) {
            if (!legitimateWaitForTimeout(stepData, record)) return null
            val candidate = record.workflowStep ?: return null
            val feature = candidate.expect ?: return null
            addedWaitFor = true
            waitForTimeoutMs += failedWaitForConsumedMs(stepData)
            if (!acceptFeature(feature)) return null
        }
        fun widenLegacy(): Long = minOf(60_000L, maxOf(timeout + 1_000L, timeout * 2))
        val hasFixedWait = fixedWaitMs > 0L
        val hasWaitFor = addedWaitFor && waitForTimeoutMs > 0L
        // H-11: the original wait already consumed originalTimeout before the AI repair ran;
        // replay must cover the original wait PLUS every fixed wait/wait_for window the repair
        // actually needed, with a safety margin. Never silently produce a draft that times out
        // earlier than the observed successful repair. The persisted repair[verify] elapsedMs
        // also includes bounded host-side postcondition polling (and model/decision time), so it
        // is a conservative lower bound for the repair wait window without double-counting tool
        // waits. Runner/validator cap is 60s: reject if the required window cannot be represented.
        // H-11 (round 8): a set_toggle with a target value consumes timeoutMs in expectChecked
        // even when the step has no explicit expect/precondition, so its complete repair window
        // must be represented by that timeout (never silently widened only via waitAfterMs).
        val toggleTargetValue = originalStep.type == "set_toggle" && originalStep.value != null
        val repairWindow = maxOf(fixedWaitMs + waitForTimeoutMs, repairElapsedMs.coerceAtLeast(0L))
        val fullWaitWindow = originalTimeout + repairWindow + WAIT_REPLAY_MARGIN_MS
        val requiredExpectWindow = when {
            toggleTargetValue -> fullWaitWindow
            adjusted.expect == null && adjusted.precondition == null -> 0L
            hasFixedWait || hasWaitFor -> fullWaitWindow
            else -> widenLegacy()
        }
        // H-11: Runner caps post-action expect wait at 60s (waitForFeature), but a set_toggle with
        // an explicit target value first waits in expectChecked whose timeout is capped at 30s.
        // Reject anything above the actually consumable cap instead of silently truncating replay.
        val timeoutCap = if (toggleTargetValue) 30_000L else 60_000L
        val consumesExpectTimeout = adjusted.expect != null || toggleTargetValue
        val newTimeout = if (consumesExpectTimeout) {
            if (requiredExpectWindow > timeoutCap) return null
            maxOf(originalTimeout, requiredExpectWindow).coerceIn(100L, timeoutCap)
        } else if (adjusted.expect == null && adjusted.precondition == null && !hasFixedWait && !hasWaitFor) {
            widenLegacy().coerceIn(100L, timeoutCap)
        } else {
            widenLegacy().coerceIn(100L, 60_000L)
        }
        if (adjusted.type == "wait_for") {
            if (adjusted.expect == null && adjusted.precondition == null) return null
            if (fixedWaitMs > 0 && !addedWaitFor) {
                // A single wait_for step cannot express an additional fixed sleep after its
                // condition; reject instead of silently widening a condition timeout.
                return null
            }
            if (hasWaitFor) {
                // Runner consumes timeoutMs in waitForFeature (100..60000ms cap). The full window
                // must include fixed waits recorded before/in-between wait_for repair actions.
                if (fullWaitWindow > 60_000L) return null
                return adjusted.copy(
                    timeoutMs = maxOf(originalTimeout, fullWaitWindow).coerceIn(100L, 60_000L),
                )
            }
            return adjusted.copy(timeoutMs = newTimeout)
        }
        if (originalStep.type != "wait_for" && !postDispatch) return null
        if (adjusted.expect != null || toggleTargetValue) {
            // Runner consumes timeoutMs in expectChecked and/or the post-action expect wait.
            // Keep the original step's own waitAfterMs untouched so repaired waits are never
            // double-counted between timeoutMs and waitAfterMs.
            return adjusted.copy(timeoutMs = newTimeout)
        }
        // No expect feature: only waitAfterMs is consumed by Runner after an action, and only
        // for step types whose post-delay actually uses waitAfterMs.
        val consumesWaitAfter = originalStep.type in setOf("tap", "long_press", "set_toggle", "press_key")
        if (fixedWaitMs > 0 && consumesWaitAfter) {
            val waitAfter = originalStep.waitAfterMs + fixedWaitMs
            if (waitAfter > 10_000L) return null
            return adjusted.copy(
                timeoutMs = newTimeout,
                waitAfterMs = waitAfter,
            )
        }
        return null
    }

    /** True only for a recorded wait_for failure that proves a real timeout (not an argument/tool error). */
    private fun legitimateWaitForTimeout(stepData: TaskStepData, record: AiRepairRecord): Boolean {
        if (record.kind != AiRepairRecordCodec.KIND_ACTION) return false
        if (record.tool != "wait_for" || stepData.result == "success") return false
        val candidate = record.workflowStep ?: return false
        if (candidate.type != "wait_for" || candidate.expect == null) return false
        val error = stepData.error.orEmpty()
        if (!error.contains("等待文本") || !error.contains("超时")) return false
        val args = rawActionArgs(stepData) ?: return false
        if (args.str("text").orEmpty().isBlank()) return false
        return true
    }

    /** Effective runtime timeout consumed by AgentEngine's wait_for tool (default 3000ms, 200..10000). */
    private fun failedWaitForConsumedMs(stepData: TaskStepData): Long {
        val args = rawActionArgs(stepData)
        val requested = args?.int("timeoutMs") ?: 3000
        return requested.toLong().coerceIn(200L, 10_000L)
    }

    private fun rawActionArgs(stepData: TaskStepData): JsonObject? = runCatching {
        AppJson.parseToJsonElement(stepData.actionJson).jsonObject["args"] as? JsonObject
    }.getOrNull()

    private const val WAIT_REPLAY_MARGIN_MS = 1_000L

    private fun semanticallyEquivalent(a: List<WorkflowStep>, b: List<WorkflowStep>): Boolean {
        if (a.size != b.size) return false
        return a.zip(b).all { (x, y) -> stripIds(x) == stripIds(y) }
    }

    private fun stripIds(step: WorkflowStep): WorkflowStep = step.copy(
        id = "",
        steps = step.steps.map { stripIds(it) },
    )

    private fun freshIds(step: WorkflowStep, stepIdFactory: () -> String): WorkflowStep = step.copy(
        id = stepIdFactory(),
        steps = step.steps.map { freshIds(it, stepIdFactory) },
    )
}

private fun JsonObject.str(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull
