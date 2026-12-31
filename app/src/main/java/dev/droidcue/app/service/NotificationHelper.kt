package dev.droidcue.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.droidcue.app.MainActivity
import dev.droidcue.app.R
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ConfirmationSource
import dev.droidcue.app.workflow.ScheduleReceiver
import dev.droidcue.app.workflow.ScheduledRetryCredential
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.WorkflowConstraintPolicy
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy

object NotificationHelper {
    const val CHANNEL_TASK = "droidcue_task"
    const val CHANNEL_VOICE = "droidcue_voice"
    const val CHANNEL_RECORDER = "droidcue_recorder"
    const val CHANNEL_MCP = "droidcue_mcp"
    const val CHANNEL_RESULT = "droidcue_result"
    const val CHANNEL_CONFIRM = "droidcue_confirm"
    const val CHANNEL_LIVE = "droidcue_live"

    const val TASK_ID = 1001
    const val VOICE_ID = 1002
    const val RECORDER_ID = 1003
    const val MCP_ID = 1004
    const val LIVE_ID = 1005
    const val RESULT_ID = 2001
    const val CONFIRM_ID = 3001

    fun createChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        listOf(
            NotificationChannel(CHANNEL_TASK, context.getString(R.string.task_channel_name), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_VOICE, context.getString(R.string.voice_channel_name), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_RECORDER, context.getString(R.string.recorder_channel_name), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_MCP, context.getString(R.string.mcp_channel_name), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_LIVE, context.getString(R.string.live_channel_name), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_RESULT, "执行结果", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHANNEL_CONFIRM, "需要确认", NotificationManager.IMPORTANCE_HIGH),
        ).forEach { manager.createNotificationChannel(it) }
    }

    fun contentIntent(context: Context, openLiveVoice: Boolean = false): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (openLiveVoice) putExtra(MainActivity.EXTRA_OPEN_LIVE_VOICE, true)
        }
        return PendingIntent.getActivity(context, 100, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Stable per-session data URI so each Live session owns a distinct PendingIntent identity M28. */
    fun stopIntentIdentity(action: String, sessionId: String?): String =
        if (sessionId.isNullOrBlank()) "droidcue://action/$action"
        else {
            // Pure JVM-safe hex encoding: distinct session ids always map to distinct identities.
            val hex = sessionId.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            "droidcue://action/$action/session/$hex"
        }

    private fun stopIntent(
        context: Context,
        action: String,
        requestCode: Int,
        sessionId: String? = null,
        ownerId: String? = null,
    ): PendingIntent {
        val intent = Intent(context, ControlReceiver::class.java).setAction(action)
        val identitySuffix = ownerId?.takeIf { it.isNotBlank() } ?: sessionId
        intent.data = Uri.parse(stopIntentIdentity(action, identitySuffix))
        if (sessionId != null) intent.putExtra(RealtimeForegroundService.EXTRA_SESSION_ID, sessionId)
        ownerId?.takeIf { it.isNotBlank() }?.let {
            intent.putExtra(TaskForegroundService.EXTRA_OWNER, it)
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * M6-02/M7-05: the task stop action carries the owning task/run instance id both in the
     * PendingIntent data identity (distinct per owner) and the EXTRA_OWNER broadcast extra so a
     * delayed click from A can never cancel a newer B.
     */
    internal fun taskStopIntent(context: Context, ownerId: String?): PendingIntent {
        val owner = ownerId?.takeIf { it.isNotBlank() }
        val intent = Intent(context, ControlReceiver::class.java).setAction(ControlReceiver.ACTION_STOP_TASK)
        intent.data = Uri.parse(stopIntentIdentity(ControlReceiver.ACTION_STOP_TASK, owner))
        if (owner != null) intent.putExtra(TaskForegroundService.EXTRA_OWNER, owner)
        return PendingIntent.getBroadcast(
            context,
            201,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun taskNotification(
        context: Context,
        title: String,
        text: String,
        ownerId: String? = null,
    ): Notification =
        NotificationCompat.Builder(context, CHANNEL_TASK)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.notif_stop), taskStopIntent(context, ownerId))
            .build()

    fun voiceNotification(context: Context, status: String, ownerId: String? = null): Notification =
        NotificationCompat.Builder(context, CHANNEL_VOICE)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle("DroidCue 正在使用麦克风")
            .setContentText("实时指令 · $status · 音频不保存")
            .setStyle(NotificationCompat.BigTextStyle().bigText("实时指令 · $status · 音频不保存；说「终止操作」或点右侧按钮可立即停止。"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentIntent(context, openLiveVoice = true))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                context.getString(R.string.notif_end_voice),
                stopIntent(context, ControlReceiver.ACTION_STOP_VOICE, 202, ownerId = ownerId),
            )
            .build()

    fun realtimeNotification(context: Context, sessionId: String, status: String): Notification =
        NotificationCompat.Builder(context, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle("DroidCue 正在使用麦克风")
            .setContentText("实时会话 Live · $status · 音频不保存")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("实时会话 Live · $status · 麦克风使用中，音频与截图仅在内存中使用、不保存；点右侧按钮可立即停止并断开。")
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentIntent(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                context.getString(R.string.notif_end_live),
                stopIntent(context, ControlReceiver.ACTION_STOP_REALTIME, 205, sessionId),
            )
            .build()

    fun recorderNotification(context: Context, elapsed: String, count: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_RECORDER)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle("正在录制操作")
            .setContentText("录制中 $elapsed · 已捕获 $count 个动作 · 不保存视频与密码")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentIntent(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.notif_end_record), stopIntent(context, ControlReceiver.ACTION_STOP_RECORD, 203))
            .build()

    fun mcpNotification(context: Context, text: String): Notification =
        NotificationCompat.Builder(context, CHANNEL_MCP)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle("DroidCue 远程控制中")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentIntent(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "断开", stopIntent(context, ControlReceiver.ACTION_STOP_MCP, 204))
            .build()

    fun confirmationNotification(context: Context, request: ConfirmationRequest): Notification {
        // Confirmation is approved only in the floating overlay. Never attach a content/full-screen
        // intent that would launch DroidCue over the current app when a confirmation appears.
        // B4: phone-only (Gemini Live) confirmations hide action/target text on the lock screen;
        // the redacted public version only says a confirmation is waiting after unlock.
        val hideDetails = request.source == ConfirmationSource.LIVE_REALTIME ||
            ConfirmationChannel.WEB_API !in request.allowedChannels
        val content = if (hideDetails) "DroidCue 需要你解锁手机后确认一项操作" else "需要你确认：${request.action}"
        val detail = if (hideDetails) {
            "$content\n请解锁手机后在 DroidCue 悬浮窗/弹窗中查看动作与目标"
        } else {
            "$content\n${request.targetApp} · ${request.riskLabel}"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_CONFIRM)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle(if (hideDetails) "DroidCue 需要确认" else request.title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(false)
        if (hideDetails) {
            val publicVersion = NotificationCompat.Builder(context, CHANNEL_CONFIRM)
                .setSmallIcon(R.drawable.ic_stat_cue)
                .setContentTitle("DroidCue 需要确认")
                .setContentText("请解锁手机后查看并确认")
                .setAutoCancel(false)
                .build()
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
        } else {
            builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        }
        return builder.build()
    }

    fun postConfirmation(context: Context, request: ConfirmationRequest) {
        runCatching {
            NotificationManagerCompat.from(context).notify(CONFIRM_ID, confirmationNotification(context, request))
        }
    }

    fun cancelConfirmation(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(CONFIRM_ID) }
    }

    /** M10-04: owner of the currently displayed result notification (null = no task owner). */
    private val resultOwnerLock = Any()
    private var resultOwnerId: String? = null

    private fun buildResultNotification(context: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

    fun postResult(context: Context, title: String, text: String, ownerId: String? = null) {
        val notification = buildResultNotification(context, title, text)
        synchronized(resultOwnerLock) {
            resultOwnerId = ownerId
            runCatching { NotificationManagerCompat.from(context).notify(RESULT_ID, notification) }
        }
    }

    /**
     * M10-04: replaces an already published result notification only when it still belongs to
     * [ownerId] (e.g. NEEDS_USER result replaced after cancellation), never touching a successor.
     */
    fun replaceResultForOwner(context: Context, ownerId: String, title: String, text: String): Boolean {
        val notification = buildResultNotification(context, title, text)
        synchronized(resultOwnerLock) {
            if (resultOwnerId != ownerId) return false
            runCatching { NotificationManagerCompat.from(context).notify(RESULT_ID, notification) }
            return true
        }
    }

    /** M10-04: cancels the result notification only when it still belongs to [ownerId]. */
    fun cancelResultForOwner(context: Context, ownerId: String): Boolean {
        synchronized(resultOwnerLock) {
            if (resultOwnerId != ownerId) return false
            resultOwnerId = null
            runCatching { NotificationManagerCompat.from(context).cancel(RESULT_ID) }
            return true
        }
    }

    internal fun resetResultOwnerForTest() {
        synchronized(resultOwnerLock) { resultOwnerId = null }
    }

    /**
     * 统一的「定时流程未执行」通知（漏跑、锁屏、运行约束、忙碌等共用）：
     * 不自动补跑，提供「立即执行」按钮由用户显式决定是否补跑；通知按 workflowId tag 隔离，
     * 多流程即使通知编号哈希碰撞也互不覆盖，同流程新原因原地更新。
     * action 绑定补跑凭据（原定时间 + 触发令牌 + 流程版本），一次性消费且锁屏时不会自动解锁执行。
     */
    fun postScheduledRunNotExecuted(
        context: Context,
        credential: ScheduledRetryCredential,
        reason: String,
    ) {
        val content = WorkflowMissedRunPolicy.notificationContent(
            credential.workflowId,
            credential.workflowName,
            credential.scheduledAt,
            reason,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_stat_cue)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .addAction(0, "立即执行", scheduledRetryIntent(context, credential))
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(
                WorkflowMissedRunPolicy.notificationTag(credential.workflowId),
                content.id,
                notification,
            )
        }
    }

    fun cancelScheduledRunNotExecuted(context: Context, workflowId: String) {
        runCatching { cancelScheduledRunNotExecutedOrThrow(context, workflowId) }
    }

    /** M12-01 residual: checked variant so clear-all-data cleanup can record/retry failures. */
    internal fun cancelScheduledRunNotExecutedOrThrow(context: Context, workflowId: String) {
        NotificationManagerCompat.from(context).cancel(
            WorkflowMissedRunPolicy.notificationTag(workflowId),
            WorkflowMissedRunPolicy.notificationId(workflowId),
        )
    }

    private fun scheduledRetryIntent(
        context: Context,
        credential: ScheduledRetryCredential,
    ): PendingIntent {
        // Distinct action + per-workflow/trigger-token data URI so this PendingIntent never aliases
        // the alarm PendingIntent or an older trigger instance's retry action.
        val workflowHex = credential.workflowId.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val tokenHex = credential.triggerToken.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val intent = Intent(context, ScheduleReceiver::class.java)
            .putExtra(ScheduleReceiver.EXTRA_WORKFLOW_ID, credential.workflowId)
            .putExtra(ScheduleReceiver.EXTRA_SCHEDULED_AT, credential.scheduledAt)
            .putExtra(ScheduleReceiver.EXTRA_TRIGGER_TOKEN, credential.triggerToken)
            .putExtra(ScheduleReceiver.EXTRA_WORKFLOW_VERSION, credential.workflowVersion)
        val action: String
        val data: String
        val requestCode: Int
        when (credential.kind) {
            ScheduledRetryPolicy.KIND_MISSED -> {
                action = WorkflowMissedRunPolicy.ACTION_MISSED_RETRY
                data = "droidcue://missed-retry/$workflowHex/$tokenHex"
                requestCode = credential.workflowId.hashCode()
                intent.putExtra(ScheduleReceiver.EXTRA_MISSED_RETRY, true)
            }
            else -> {
                action = WorkflowConstraintPolicy.ACTION_CONSTRAINT_RETRY
                data = "droidcue://constraint-retry/$workflowHex/$tokenHex"
                requestCode = WorkflowMissedRunPolicy.notificationId(credential.workflowId)
                intent.putExtra(ScheduleReceiver.EXTRA_BYPASS_CONSTRAINTS, true)
            }
        }
        intent.setAction(action).setData(Uri.parse(data))
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
