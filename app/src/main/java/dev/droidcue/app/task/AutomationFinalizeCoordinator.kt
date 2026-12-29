package dev.droidcue.app.task

import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.workflow.ActiveRunState

/**
 * N-M01/N3-M01: finalizes one automation run from immutable run facts only.
 * - The terminal task record is always constructed from this run's [ActiveRunState] + captured
 *   voice lines and persisted even when the user dismissed the terminal UI meanwhile.
 * - Shared fields (current state, record, hold, deferred instructions) are mutated only while this
 *   exact run instance still owns the binding; an old callback after a newer task B started can
 *   only save its own terminal record.
 */
internal class AutomationFinalizeCoordinator(
    private val binding: TaskInstanceBinding,
    private val attentionHold: TaskAttentionHoldGate,
    private val currentState: () -> ActiveTaskState?,
    private val updateCurrent: (ActiveTaskState) -> Unit,
    private val updateRecord: (TaskRecord?) -> Unit,
    private val snapshotVoiceLines: () -> List<VoiceLine>,
    /** Legacy zero-arg callback kept for existing unit tests; production uses the per-instance one. */
    private val clearDeferredInstructions: () -> Unit = {},
    private val saveTask: (TaskRecord) -> Unit,
    private val requestDrain: () -> Unit,
    /** N3-M01/N4-H03: removes ONLY deferred instructions owned by this failed/cancelled instance. */
    private val discardDeferredForInstance: ((String) -> Unit)? = null,
) {
    /** H5-04 test hook: runs before the owned shared-record update re-checks current ownership. */
    @Volatile
    internal var beforePrePublishedRecordCheckHook: (() -> Unit)? = null

    /**
     * N4-H02: immutable terminal facts captured when the terminal state was first published
     * (before the execution gate could be acquired by the next run). The instance binding was
     * already detached there; finish() only persists/installs holds from these facts.
     */
    data class PrePublished(
        val owned: Boolean,
        val token: TaskAttentionHoldGate.TerminalToken?,
        val voiceLines: List<VoiceLine>,
        val dismissedAtPublish: Boolean,
    )

    fun finish(
        run: ActiveRunState,
        workflow: WorkflowDefinition,
        instruction: String,
        source: TaskSource,
        clientName: String?,
        sessionId: String?,
        initialRecord: TaskRecord,
        runVoiceLines: List<VoiceLine>,
        prePublished: PrePublished? = null,
    ) {
        val finished = run.finishedAt ?: System.currentTimeMillis()
        val summary = when (run.status) {
            TaskStatus.SUCCEEDED -> run.resultSummary ?: "流程「${workflow.name}」已完成"
            TaskStatus.CANCELLED ->
                run.resultSummary?.takeIf { it.isNotBlank() } ?: TaskEngine.cancelReasonLabel(run.cancelReason)
            else -> run.error ?: "流程执行失败"
        }
        val hold = McpAutoDrainPolicy.requiresUserHold(
            status = run.status,
            cancelReason = run.cancelReason,
            errorCode = run.errorCode,
            pendingVerify = run.pendingVerify,
        )
        val planSteps = workflow.countSteps().takeIf { it > 0 }
        var recToSave = initialRecord.copy(
            instruction = instruction,
            source = source.wire,
            clientName = clientName,
            sessionId = sessionId,
            voiceTranscripts = runVoiceLines,
            status = run.status,
            cancelReason = run.cancelReason,
            finishedAt = finished,
            resultSummary = summary,
            error = run.error,
            errorCode = run.errorCode,
            steps = run.steps,
            workflowId = workflow.id,
            workflowVersion = workflow.version,
            handling = "workflow",
            pendingVerify = run.pendingVerify,
        )
        val dismissedAtEntry = attentionHold.isDismissed(run.id)
        var owned = false
        var token: TaskAttentionHoldGate.TerminalToken? = null
        var installToken: TaskAttentionHoldGate.TerminalToken? = null
        var shouldInstallHold = false
        if (prePublished != null) {
            // N4-H02: the terminal state was already published and the old instance detached
            // BEFORE the execution gate became available to the next run. Never touch _current
            // here; only persist this run's immutable terminal record / hold token facts.
            owned = prePublished.owned
            token = prePublished.token
            installToken = prePublished.token
            shouldInstallHold = prePublished.owned && !prePublished.dismissedAtPublish
            recToSave = recToSave.copy(voiceTranscripts = prePublished.voiceLines)
            if (owned && !prePublished.dismissedAtPublish) {
                beforePrePublishedRecordCheckHook?.let { runCatching { it() } }
                // H5-04: shared record mutation is ONLY allowed while holding the instance-binding
                // lock AND confirming the displayed instance is still this exact run. A late A
                // callback can never overwrite a newer B record; A's own terminal record is still
                // persisted below from the immutable local snapshot.
                binding.withLock {
                    val cur = currentState()
                    if (cur != null && cur.id == run.id) updateRecord(recToSave)
                }
            }
        } else {
            binding.finish(run.id) {
                val previous = currentState()
                if (previous != null && previous.id == run.id) {
                    owned = true
                    if (!dismissedAtEntry) {
                        val liveLines = snapshotVoiceLines()
                        val finalLines = if (liveLines.isNotEmpty()) liveLines else runVoiceLines
                        val finalState = previous.copy(
                            status = run.status,
                            progress = run.progress,
                            steps = run.steps,
                            planCurrent = planSteps?.let { total -> run.steps.size.coerceIn(0, total) },
                            planTotal = planSteps,
                            voiceTranscripts = finalLines,
                            resultSummary = summary,
                            error = run.error,
                            errorCode = run.errorCode,
                            cancelReason = run.cancelReason,
                            pendingVerify = run.pendingVerify,
                            finishedAt = finished,
                        )
                        recToSave = recToSave.copy(voiceTranscripts = finalLines)
                        token = attentionHold.beginTerminal(run.id)
                        updateCurrent(finalState)
                        updateRecord(recToSave)
                    }
                }
                Unit
            }
            installToken = if (owned && !dismissedAtEntry) token else null
            shouldInstallHold = owned && !dismissedAtEntry
        }
        // Always persist the terminal record, even when the UI dismissed this run before finalize.
        runCatching { saveTask(recToSave) }
        // N3-M01/N4-H03: failed/cancelled instances dispose ONLY their own deferred appends based
        // on the immutable terminal status fact, independent of UI dismiss/ownership and never
        // across newer instances. Runs under the instance-binding lock (appends use the same lock).
        if (run.status == TaskStatus.FAILED || run.status == TaskStatus.CANCELLED) {
            binding.withLock {
                if (discardDeferredForInstance != null) {
                    discardDeferredForInstance.invoke(run.id)
                } else {
                    clearDeferredInstructions()
                }
            }
        }
        if (shouldInstallHold) {
            // Install hold only if this terminal token is still current; a newer task invalidates it.
            installToken?.let { attentionHold.installHold(it, hold) }
        }
        requestDrain()
    }
}
