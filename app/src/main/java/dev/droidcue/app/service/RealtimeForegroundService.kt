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

/**
 * Microphone foreground service for the experimental realtime (Gemini Live) session.
 *
 * M3/M8: every start/update/stop is scoped to a session id owned in-process by this service
 * singleton. Stops are handled by checking the owning session id inside the service instance
 * (never by trusting `stopService(Intent)` extras), so a late cleanup from an old session can
 * never stop or fail a newly started session. A new START replaces the previous session's
 * notification; UPDATE from any non-owning session is ignored.
 */
class RealtimeForegroundService : Service() {
    @Volatile private var activeSessionId: String? = null
    private val manager get() = runCatching { DroidCueApp.container.realtimeSessionManager }.getOrNull()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        NotificationHelper.createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
                val status = intent.getStringExtra(EXTRA_STATUS) ?: "进行中"
                if (sessionId.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // M28: a start command must be backed by the manager's currently owned session; a
                // delayed start from an old session can never become authoritative over a new one.
                val ownerManager = manager
                if (ownerManager != null && !ownerManager.isSessionActive(sessionId)) {
                    // M5: a stale/delayed START must only drop itself; it must never stop a
                    // foreground service currently owned by a newer valid session.
                    if (activeSessionId == null) stopSelf()
                    return START_NOT_STICKY
                }
                val current = activeSessionId
                if (current == sessionId) {
                    // Repeated start for the same session: refresh notification only.
                    if (!promoteForeground(sessionId, status)) reportFailure(sessionId, "无法进入前台服务")
                } else {
                    // Authoritative new session: replace any previous foreground notification.
                    if (current != null) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    activeSessionId = sessionId
                    if (!promoteForeground(sessionId, status)) {
                        reportFailure(sessionId, "无法进入前台服务")
                    } else {
                        runCatching { ownerManager?.onForegroundServiceReady(sessionId) }
                    }
                }
            }
            ACTION_UPDATE -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
                val status = intent.getStringExtra(EXTRA_STATUS) ?: "进行中"
                val current = activeSessionId
                if (sessionId.isBlank() || (current != null && current != sessionId)) {
                    // Late update from an old session: ignore without touching the new one.
                    return START_NOT_STICKY
                }
                if (current == null) return START_NOT_STICKY
                val ownerManager = manager
                if (ownerManager != null && !ownerManager.isSessionActive(sessionId)) return START_NOT_STICKY
                runCatching { promoteForeground(sessionId, status) }
            }
            ACTION_STOP -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                // M5: stopping requires an explicit owning session id; missing/old ids are ignored.
                if (sessionId.isNullOrBlank()) return START_NOT_STICKY
                val current = activeSessionId ?: return START_NOT_STICKY
                if (current != sessionId) return START_NOT_STICKY
                runCatching { manager?.stopByNotification(sessionId) }
                stopIfOwned(sessionId)
            }
            ACTION_STOP_SERVICE -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                if (sessionId.isNullOrBlank()) return START_NOT_STICKY
                stopIfOwned(sessionId)
            }
        }
        return START_NOT_STICKY
    }

    /** Stops this service only when [sessionId] owns it (null = unconditional internal stop). */
    private fun stopIfOwned(sessionId: String?) {
        val current = activeSessionId
        if (sessionId != null && current != null && current != sessionId) return
        // Intentional stop: clear ownership first so onDestroy does not report an unexpected death.
        activeSessionId = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val sessionId = activeSessionId
        activeSessionId = null
        if (activeInstance === this) activeInstance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
        // Unexpected system destruction must not leave the microphone session running unprotected;
        // the manager ignores this when the session already ended or was replaced (M8).
        if (!sessionId.isNullOrBlank()) {
            runCatching { manager?.onForegroundServiceStopped(sessionId) }
        }
    }

    private fun promoteForeground(sessionId: String, status: String): Boolean {
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.LIVE_ID,
                NotificationHelper.realtimeNotification(this, sessionId, status),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        }
        started.onFailure { return false }
        return true
    }

    private fun reportFailure(sessionId: String, detail: String) {
        runCatching { manager?.onForegroundServiceFailed(detail, sessionId) }
        runCatching { stopIfOwned(sessionId) }
    }

    companion object {
        const val ACTION_START = "dev.droidcue.app.REALTIME_START"
        const val ACTION_UPDATE = "dev.droidcue.app.REALTIME_UPDATE"
        const val ACTION_STOP = "dev.droidcue.app.REALTIME_STOP"
        const val ACTION_STOP_SERVICE = "dev.droidcue.app.REALTIME_STOP_SERVICE"
        const val EXTRA_STATUS = "status"
        const val EXTRA_SESSION_ID = "session_id"

        @Volatile private var activeInstance: RealtimeForegroundService? = null

        /** Returns false when the platform refuses to start the foreground service. */
        fun start(context: Context, sessionId: String, status: String = "正在连接"): Boolean =
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, RealtimeForegroundService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_SESSION_ID, sessionId)
                        .putExtra(EXTRA_STATUS, status),
                )
                true
            }.getOrDefault(false)

        fun update(context: Context, sessionId: String, status: String) {
            if (sessionId.isBlank()) return
            val instance = activeInstance
            if (instance != null && instance.activeSessionId != sessionId) return
            runCatching {
                NotificationManagerCompat.from(context).notify(
                    NotificationHelper.LIVE_ID,
                    NotificationHelper.realtimeNotification(context, sessionId, status),
                )
            }
        }

        /**
         * Stops the service only when [sessionId] still owns it. Delivered in-process to the
         * running service instance so session identity is verified inside the service instead of
         * relying on `stopService(Intent)` extras (which are not delivered to onStartCommand).
         */
        fun stop(context: Context, sessionId: String? = null) {
            val instance = activeInstance
            if (instance != null) {
                instance.runCatchingStop(sessionId)
                return
            }
            // No live instance: best-effort stop of a not-yet-connected stale service intent.
            runCatching {
                val intent = Intent(context, RealtimeForegroundService::class.java)
                if (sessionId != null) intent.putExtra(EXTRA_SESSION_ID, sessionId)
                context.stopService(intent)
            }
        }

        private fun RealtimeForegroundService.runCatchingStop(sessionId: String?) {
            runCatching {
                val task = Runnable { stopIfOwned(sessionId) }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) task.run()
                else android.os.Handler(android.os.Looper.getMainLooper()).post(task)
            }
        }
    }
}
