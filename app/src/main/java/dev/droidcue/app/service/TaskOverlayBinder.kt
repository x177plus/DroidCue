package dev.droidcue.app.service

import android.app.Application
import android.content.Intent
import android.widget.Toast
import dev.droidcue.app.MainActivity
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.i18n.UiText
import dev.droidcue.app.realtime.RealtimeLineRole
import dev.droidcue.app.realtime.RealtimeSessionManager
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.voice.VoiceMode
import dev.droidcue.app.voice.VoiceUiState
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.web.WebLiveSnapshot
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Application-level observer for the compact floating overlay:
 * - single-row status bar ("实时" + 结束, or "操作中" + 终止) with a fixed window size;
 * - confirmation switches to three buttons ("拒绝", "详情", "允许") at the same size;
 * - high-priority confirmation notification as a reminder (overlay fallback only if permission missing).
 */
class TaskOverlayBinder(
    private val app: Application,
    private val overlay: TaskOverlayController,
) {
    private var bindingJob: Job? = null

    fun bind(
        scope: CoroutineScope,
        taskEngine: TaskEngine,
        workflowRunner: WorkflowRunner,
        confirmationManager: ConfirmationManager,
        voiceManager: VoiceManager,
        webLiveSession: WebLiveSession,
        realtimeManager: RealtimeSessionManager,
        onStopWebLive: () -> Unit,
    ) {
        bindingJob?.cancel()
        overlay.onShowDetails = { bringConfirmationToFront() }
        val stopFromOverlay: () -> Unit = {
            // M19-02: freeze ONE execution owner (task or runner); empty target returns without
            // re-selecting a successor or issuing targetless cancellation.
            val taskOwner = taskEngine.current.value?.takeIf { it.isActive }?.id
            val owner = taskOwner ?: workflowRunner.current.value?.takeIf { it.isActive }?.id
            if (owner != null) {
                overlay.update(UiText.translate(OVERLAY_STOPPING_TEXT))
                if (taskOwner != null) {
                    taskEngine.cancelLocalTaskById(taskOwner, "overlay_stop")
                } else {
                    workflowRunner.cancel("overlay_stop", expectedRunId = owner)
                }
            }
        }
        bindingJob = scope.launch {
            launch {
                var lastTaskId: String? = null
                var lastTaskWasActive = false
                var lastRunId: String? = null
                var lastRunWasActive = false
                try {
                    val coreFlow = combine(
                        taskEngine.current,
                        workflowRunner.current,
                        voiceManager.state,
                        webLiveSession.state,
                    ) { task, run, voice, web -> CoreOverlayState(task, run, voice, web) }
                    combine(
                        coreFlow,
                        realtimeManager.state,
                        DroidCueAccessibilityService.connected,
                    ) { core, realtime, _ ->
                        val phoneLive = core.voice.mode == VoiceMode.LIVE
                        val webLiveActive = core.web.active
                        val realtimeLive = realtime.isActive
                        val realtimeText = realtime.partialUser
                            .ifBlank { realtime.partialModel }
                            .ifBlank {
                                realtime.lines
                                    .lastOrNull { it.role != RealtimeLineRole.SYSTEM }
                                    ?.text
                                    .orEmpty()
                            }
                        val transcript = OverlayTranscriptPolicy.transcript(
                            phoneLive = phoneLive,
                            webLiveActive = webLiveActive,
                            taskActive = core.task?.isActive == true,
                            runActive = core.run?.isActive == true,
                            phonePartial = core.voice.partial,
                            phoneLast = core.voice.lines.lastOrNull { it.kind != "confirm" }?.text,
                            webPartial = core.web.partial,
                            webLast = core.web.lines.lastOrNull { it.kind != "confirm" }?.text,
                            realtimeLive = realtimeLive,
                            realtimeText = realtimeText,
                        )
                        OverlaySnapshot(
                            task = core.task,
                            run = core.run,
                            phoneLive = phoneLive,
                            webLive = webLiveActive,
                            realtimeLive = realtimeLive,
                            transcript = transcript,
                        )
                    }.collect { snap ->
                        var flash: OverlayTone? = null
                        val taskState = snap.task
                        if (taskState == null) {
                            lastTaskWasActive = false
                            lastTaskId = null
                        } else if (taskState.isActive) {
                            lastTaskId = taskState.id
                            lastTaskWasActive = true
                        } else if (lastTaskWasActive && taskState.id == lastTaskId) {
                            lastTaskWasActive = false
                            flash = when (taskState.status) {
                                TaskStatus.SUCCEEDED, TaskStatus.DONE_UNVERIFIED -> OverlayTone.Success
                                TaskStatus.FAILED, TaskStatus.CANCELLED -> OverlayTone.Failed
                                else -> null
                            }
                        }
                        val runState = snap.run
                        if (runState == null) {
                            lastRunWasActive = false
                            lastRunId = null
                        } else if (runState.isActive) {
                            lastRunId = runState.id
                            lastRunWasActive = true
                        } else if (lastRunWasActive && runState.id == lastRunId) {
                            lastRunWasActive = false
                            flash = when (runState.status) {
                                TaskStatus.SUCCEEDED -> OverlayTone.Success
                                TaskStatus.FAILED, TaskStatus.CANCELLED -> OverlayTone.Failed
                                else -> flash
                            }
                        }
                        val activeTask = taskState?.takeIf { it.isActive }
                        val activeRun = runState?.takeIf { it.isActive }
                        val phoneLive = snap.phoneLive
                        val webLive = snap.webLive
                        val realtimeLive = snap.realtimeLive
                        val liveActive = phoneLive || webLive || realtimeLive
                        val transcript = OverlayTranscriptPolicy.displayTranscript(
                            liveActive = liveActive,
                            baseTranscript = snap.transcript,
                            runActive = activeRun != null,
                            runTriggerType = runState?.triggerType,
                            runWorkflowName = runState?.workflowName,
                        )
                        val spec = OverlayBarPlanner.spec(
                            liveActive,
                            activeTask != null,
                            activeRun != null,
                            activeTask,
                            run = activeRun,
                        )
                        if (spec == null) {
                            overlay.hide()
                            if (flash != null) overlay.flash(flash)
                        } else {
                            val action = if (liveActive) {
                                TaskOverlayController.OverlayAction(UiText.translate(spec.actionLabel), spec.danger) {
                                    when {
                                        phoneLive -> {
                                            val saved = voiceManager.stopLiveByUser()
                                            if (saved != null) {
                                                Toast.makeText(app, UiText.translate("已保存片段：${saved.title}（${saved.actions.size} 步）"), Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        webLive -> onStopWebLive()
                                        realtimeLive -> realtimeManager.stopByUser()
                                    }
                                }
                            } else {
                                TaskOverlayController.OverlayAction(UiText.translate(spec.actionLabel), spec.danger, onClick = stopFromOverlay)
                            }
                            overlay.show(UiText.translate(spec.label), action, transcript, spec.progress, spec.tone)
                            if (flash != null) overlay.flash(flash)
                        }
                    }
                } finally {
                    overlay.hide()
                }
            }
            launch {
                var lastPosted: ConfirmationRequest? = null
                try {
                    confirmationManager.pending.collect { request ->
                        if (request == null) {
                            if (lastPosted != null) {
                                lastPosted = null
                                NotificationHelper.cancelConfirmation(app)
                            }
                            overlay.hideConfirmation()
                        } else if (request !== lastPosted) {
                            lastPosted = request
                            overlay.showConfirmation(request)
                            NotificationHelper.postConfirmation(app, request)
                            // Fallback only when the overlay cannot be displayed (e.g. permission revoked).
                            if (!overlay.confirmationVisible.value) {
                                bringConfirmationToFront()
                            }
                        }
                    }
                } finally {
                    NotificationHelper.cancelConfirmation(app)
                    overlay.hideConfirmation()
                }
            }
        }
    }

    fun stop() {
        bindingJob?.cancel()
        bindingJob = null
        overlay.onShowDetails = null
        overlay.release()
        NotificationHelper.cancelConfirmation(app)
    }

    private fun bringConfirmationToFront() {
        runCatching {
            val intent = Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            app.startActivity(intent)
        }
    }

    private data class CoreOverlayState(
        val task: dev.droidcue.app.task.ActiveTaskState?,
        val run: dev.droidcue.app.workflow.ActiveRunState?,
        val voice: VoiceUiState,
        val web: WebLiveSnapshot,
    )

    private data class OverlaySnapshot(
        val task: dev.droidcue.app.task.ActiveTaskState?,
        val run: dev.droidcue.app.workflow.ActiveRunState?,
        val phoneLive: Boolean,
        val webLive: Boolean,
        val realtimeLive: Boolean,
        val transcript: String,
    )

    companion object {
        const val OVERLAY_STOPPING_TEXT = "终止中"
    }
}
