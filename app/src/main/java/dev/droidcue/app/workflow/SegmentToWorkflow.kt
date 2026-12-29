package dev.droidcue.app.workflow

import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId

data class SegmentConversionResult(
    val workflow: WorkflowDefinition? = null,
    val error: String? = null,
) {
    val ok: Boolean get() = workflow != null
}

/**
 * Deterministic conversion of selected recorded actions into a draft WorkflowDefinition.
 * Never calls AI; mirrors WorkflowDraftGenerator's safe default policy and draft flags.
 */
fun convertSegment(
    segment: RecordedSegment,
    selectedActionSeqs: Set<Int>,
    nameHint: String? = null,
): SegmentConversionResult = runCatching {
    val steps = segment.actions
        .asSequence()
        .filter { it.seq in selectedActionSeqs && it.workflowStep != null }
        .sortedBy { it.seq }
        .mapNotNull { it.workflowStep }
        .map { withFreshIds(it) }
        .toList()
    if (steps.isEmpty()) {
        return@runCatching SegmentConversionResult(error = "所选步骤中没有可转为自动化的动作")
    }
    val now = System.currentTimeMillis()
    val name = (nameHint?.trim()?.takeIf { it.isNotEmpty() }
        ?: segment.title.trim().takeIf { it.isNotEmpty() }
        ?: segment.instruction.trim().take(20).ifBlank { "实时指令片段" })
        .take(40)
    val workflow = WorkflowDefinition(
        id = newId("wf"),
        name = name,
        version = 1,
        source = "segment",
        enabled = false,
        draft = true,
        trigger = Trigger(type = "none"),
        policy = WorkflowPolicy(
            allowLockedRun = false,
            restoreLockState = true,
            aiFallback = false,
            sendGranted = false,
            deleteGranted = false,
            moneyGranted = false,
            securityGranted = false,
            changeGranted = false,
        ),
        steps = steps,
        createdAt = now,
        updatedAt = now,
    )
    val errors = WorkflowValidator.validate(workflow)
    if (errors.isNotEmpty()) {
        SegmentConversionResult(error = errors.joinToString("；"))
    } else {
        SegmentConversionResult(workflow = workflow)
    }
}.getOrElse { e ->
    SegmentConversionResult(error = "转换失败：${e.message ?: "未知错误"}")
}

private fun withFreshIds(step: WorkflowStep): WorkflowStep = step.copy(
    id = newId("s"),
    steps = step.steps.map { withFreshIds(it) },
)
