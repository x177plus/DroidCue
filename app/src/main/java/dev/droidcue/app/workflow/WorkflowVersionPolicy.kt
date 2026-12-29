package dev.droidcue.app.workflow

import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy

/**
 * M7: policy changes that affect execution (including aiFallback and risk grants) are saved as a
 * NEW version so the original workflow_versions snapshot stays intact for historical replay/drafts.
 * Draft save / replay strictly resolves the exact version bound to a record; missing snapshots fail
 * explicitly instead of falling back to the current workflow.
 */
object WorkflowVersionPolicy {
    fun withUpdatedPolicy(
        workflow: WorkflowDefinition,
        updatedPolicy: WorkflowPolicy,
        now: Long = System.currentTimeMillis(),
    ): WorkflowDefinition =
        if (updatedPolicy == workflow.policy) {
            workflow
        } else {
            workflow.copy(
                policy = updatedPolicy,
                version = workflow.version + 1,
                updatedAt = now,
            )
        }

    fun resolveBoundVersion(
        workflowId: String?,
        workflowVersion: Int?,
        lookup: (String, Int) -> WorkflowDefinition?,
    ): WorkflowDefinition? {
        val id = workflowId?.trim().orEmpty()
        if (id.isEmpty() || workflowVersion == null) return null
        return lookup(id, workflowVersion)
    }

    fun canOfferRepairDraft(
        workflowId: String?,
        workflowVersion: Int?,
        steps: List<TaskStepData>,
    ): Boolean {
        val id = workflowId?.trim().orEmpty()
        return id.isNotEmpty() && workflowVersion != null &&
            AiRepairDraftBuilder.hasCompletedVerifiedRepair(steps)
    }
}
