package dev.droidcue.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.droidcue.app.DroidCueApp
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.WorkflowRunner

class ControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val container = DroidCueApp.container
        when (intent?.action) {
            ACTION_STOP_TASK -> handleTaskStopAction(
                intents = intent,
                taskEngine = container.taskEngine,
                workflowRunner = container.workflowRunner,
            )
            ACTION_STOP_VOICE -> handleVoiceStopAction(
                voiceManager = container.voiceManager,
                taskEngine = container.taskEngine,
                workflowRunner = container.workflowRunner,
                ownerId = intent?.getStringExtra(TaskForegroundService.EXTRA_OWNER),
            )
            ACTION_STOP_RECORD -> {
                container.workflowRecorder.stop()
                context.startActivity(
                    Intent(context, dev.droidcue.app.MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(dev.droidcue.app.MainActivity.EXTRA_OPEN_RECORDER_DRAFT, true)
                )
            }
            ACTION_STOP_MCP -> {
                container.stopMcp()
                container.stopWeb()
                McpForegroundService.stop(context)
            }
            ACTION_STOP_REALTIME -> {
                container.realtimeSessionManager.stopByNotification(
                    intent?.getStringExtra(RealtimeForegroundService.EXTRA_SESSION_ID),
                )
            }
        }
    }

    /**
     * M6-02/M7-05: a notification stop action is bound to the exact task/run instance that
     * produced it; a delayed click from an earlier notification never cancels a newer instance.
     * Extracted from [onReceive] so the full broadcast-intent path can be exercised with real
     * PendingIntent extras/data without needing a process singleton container.
     */
    /**
     * M17-05: freeze one exact task/run target id at notification entry and use it for the single
     * cancellation; no targetless cancellation after live teardown can hit a newly switched task.
     */
    internal fun handleVoiceStopAction(
        voiceManager: dev.droidcue.app.voice.VoiceManager,
        taskEngine: TaskEngine,
        workflowRunner: WorkflowRunner,
        source: String = "voice_stop",
        /** M19-02: owner frozen when the notification was posted (carried in the intent extra). */
        ownerId: String? = null,
    ) {
        // M18-03/M19-02: freeze exactly ONE execution owner at notification entry. An explicit
        // notification owner wins; otherwise freeze the task id, then (only if absent) the run id.
        // If all are absent the action returns no-target without re-selecting a successor later.
        val providedOwner = ownerId?.takeIf { it.isNotBlank() }
        // M19-02: freeze ONE owner at entry (notification extra -> active task -> active runner)
        // before any hook/wait. An empty selection stays no-target and never re-selects a
        // successor that starts while the stop is being processed.
        val frozenOwner = providedOwner
            ?: taskEngine.current.value?.takeIf { it.isActive }?.id
            ?: workflowRunner.current.value?.takeIf { it.isActive }?.id
        beforeVoiceStopRunnerResolveHook?.let { runCatching { it() } }
        // Live teardown must not perform its own targetless/duplicate cancel.
        voiceManager.stopLiveByNotification(cancelTask = false)
        if (frozenOwner != null) {
            taskEngine.cancelLocalTaskByIdWithReceipt(frozenOwner, source)
            workflowRunner.cancel(source, expectedRunId = frozenOwner)
        }
    }

    internal fun handleTaskStopAction(
        intents: Intent?,
        taskEngine: TaskEngine,
        workflowRunner: WorkflowRunner,
    ) {
        val ownerId = intents?.getStringExtra(TaskForegroundService.EXTRA_OWNER)
            ?.takeIf { it.isNotBlank() }
        if (ownerId != null) {
            // H8-06: local exact-instance cancel works even while startup recovery keeps failing;
            // the workflow runner cancel stays bound to the exact frozen owner id.
            taskEngine.cancelLocalTaskById(ownerId, "notification_stop")
            workflowRunner.cancel("notification_stop", expectedRunId = ownerId)
        }
    }

    companion object {
        /** M18-03 test hook: window between freezing the task owner and resolving a fallback run. */
        @Volatile internal var beforeVoiceStopRunnerResolveHook: (() -> Unit)? = null
        const val ACTION_STOP_TASK = "dev.droidcue.app.action.STOP_TASK"
        const val ACTION_STOP_VOICE = "dev.droidcue.app.action.STOP_VOICE"
        const val ACTION_STOP_RECORD = "dev.droidcue.app.action.STOP_RECORD"
        const val ACTION_STOP_MCP = "dev.droidcue.app.action.STOP_MCP"
        const val ACTION_STOP_REALTIME = "dev.droidcue.app.action.STOP_REALTIME"
    }
}
