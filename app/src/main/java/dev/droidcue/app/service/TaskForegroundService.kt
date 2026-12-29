package dev.droidcue.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.droidcue.app.DroidCueApp

class TaskForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    /** M6-02: start token of the instance this service instance is currently serving. */
    @Volatile private var serviceToken: Long? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        ServiceCompat.startForeground(
            this,
            NotificationHelper.TASK_ID,
            NotificationHelper.taskNotification(this, "DroidCue · 正在执行", "准备执行", currentOwner()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val requestedOwner = intent.getStringExtra(EXTRA_OWNER)
                val requestedToken = intent.startTokenOrNull()
                val currentToken = currentOwnerToken()
                // M6-02/M7-05: a stale start intent (older owner/start token) must be ignored and
                // must NEVER stopSelf() — that would tear down a newer owner's service.
                val stale = if (requestedToken != null) {
                    requestedToken != currentToken
                } else {
                    requestedOwner != null && !isCurrentOwner(requestedOwner)
                }
                if (stale) return START_NOT_STICKY
                serviceToken = requestedToken
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "DroidCue · 正在执行"
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "准备执行"
                ServiceCompat.startForeground(
                    this,
                    NotificationHelper.TASK_ID,
                    NotificationHelper.taskNotification(this, title, text, requestedOwner),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                // Task may have finished before this service came up; stop ourselves instead of
                // letting finish() call stopService() on a service still waiting for startForeground().
                if (gate.onServiceStarted(requestedToken)) {
                    val stillCurrent = synchronized(ownerLock) {
                        requestedToken == null || activeOwnerToken == requestedToken
                    }
                    if (stillCurrent) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(startId)
                    }
                }
            }
            ACTION_UPDATE -> {
                val requestedOwner = intent.getStringExtra(EXTRA_OWNER)
                val requestedToken = intent.startTokenOrNull()
                val stale = if (requestedToken != null) {
                    requestedToken != currentOwnerToken()
                } else {
                    requestedOwner != null && !isCurrentOwner(requestedOwner)
                }
                if (stale) {
                    return START_NOT_STICKY
                }
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "DroidCue · 正在执行"
                val text = intent.getStringExtra(EXTRA_TEXT) ?: ""
                runCatching {
                    NotificationManagerCompat.from(this).notify(
                        NotificationHelper.TASK_ID,
                        NotificationHelper.taskNotification(this, title, text, requestedOwner ?: currentOwner()),
                    )
                }
            }
            ACTION_STOP -> {
                DroidCueApp.container.taskEngine.cancel("notification_stop")
            }
            ACTION_SHUTDOWN -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            else -> Unit
        }
        return START_NOT_STICKY
    }

    private fun Intent.startTokenOrNull(): Long? =
        if (hasExtra(EXTRA_TOKEN)) getLongExtra(EXTRA_TOKEN, -1L) else null

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        gate.onServiceDestroyed(serviceToken)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.droidcue.app.TASK_START"
        const val ACTION_UPDATE = "dev.droidcue.app.TASK_UPDATE"
        const val ACTION_STOP = "dev.droidcue.app.TASK_STOP"
        const val ACTION_SHUTDOWN = "dev.droidcue.app.TASK_SHUTDOWN"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_OWNER = "owner"
        /** M6-02: per-start instance token delivered with start/update intents. */
        const val EXTRA_TOKEN = "start_token"

        private val gate = TaskForegroundGate()
        /** M6-02: foreground notification bound to the current task/run instance. */
        private val ownerLock = Any()
        private var activeOwnerId: String? = null
        private var activeOwnerToken: Long = 0L
        private var ownerGeneration: Long = 0L
        /** M6-02 test hook: runs after entering a notification update, before the final owner check. */
        @Volatile
        internal var beforeNotifyHook: (() -> Unit)? = null
        @Volatile
        internal var lastNotifiedOwner: String? = null
        @Volatile
        internal var lastNotifiedText: String? = null

        /** Test seam: reset companion owner/gate state between service lifecycle tests. */
        internal fun resetStateForTest() {
            synchronized(ownerLock) {
                activeOwnerId = null
                activeOwnerToken = 0L
                ownerGeneration = 0L
                beforeNotifyHook = null
                lastNotifiedOwner = null
                lastNotifiedText = null
            }
            gate.reset()
            NotificationHelper.resetResultOwnerForTest()
        }

        internal fun currentOwner(): String? = synchronized(ownerLock) { activeOwnerId }

        internal fun currentOwnerToken(): Long = synchronized(ownerLock) { activeOwnerToken }

        internal fun isCurrentOwner(ownerId: String?): Boolean =
            ownerId == null || synchronized(ownerLock) { activeOwnerId == ownerId }

        fun start(context: Context, title: String, text: String, ownerId: String? = null) {
            val token: Long
            synchronized(ownerLock) {
                if (ownerId != null) activeOwnerId = ownerId
                ownerGeneration++
                activeOwnerToken = ownerGeneration
                token = activeOwnerToken
            }
            gate.onStartRequested(token)
            val result = runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TaskForegroundService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_TITLE, title)
                        .putExtra(EXTRA_TEXT, text)
                        .putExtra(EXTRA_OWNER, ownerId)
                        .putExtra(EXTRA_TOKEN, token),
                )
            }
            if (result.isFailure) gate.onStartFailed(token)
        }

        fun update(context: Context, title: String, text: String, ownerId: String? = null) {
            beforeNotifyHook?.let { runCatching { it() } }
            synchronized(ownerLock) {
                if (ownerId != null && activeOwnerId != ownerId) return
                val boundOwner = ownerId ?: activeOwnerId
                runCatching {
                    NotificationManagerCompat.from(context).notify(
                        NotificationHelper.TASK_ID,
                        NotificationHelper.taskNotification(context, title, text, boundOwner),
                    )
                    lastNotifiedOwner = boundOwner
                    lastNotifiedText = text
                }
            }
        }

        fun finish(
            context: Context,
            resultTitle: String,
            resultText: String,
            ownerId: String? = null,
            /** L8-01/H8-03: stop the service without posting a stale result notification. */
            postResult: Boolean = true,
        ) {
            val token: Long
            synchronized(ownerLock) {
                if (ownerId != null && activeOwnerId != ownerId) return
                token = activeOwnerToken
                if (ownerId != null) {
                    activeOwnerId = null
                }
            }
            if (postResult) NotificationHelper.postResult(context, resultTitle, resultText, ownerId)
            if (gate.onFinishRequested(token) == TaskForegroundGate.FinishDecision.STOP_NOW) {
                val stillCurrent = synchronized(ownerLock) { activeOwnerToken == token }
                if (stillCurrent) {
                    runCatching { context.stopService(Intent(context, TaskForegroundService::class.java)) }
                }
            }
        }
    }
}
