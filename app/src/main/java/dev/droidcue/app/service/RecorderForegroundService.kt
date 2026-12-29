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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class RecorderForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        ServiceCompat.startForeground(
            this,
            NotificationHelper.RECORDER_ID,
            NotificationHelper.recorderNotification(this, "00:00", 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        ticker = scope.launch {
            while (true) {
                delay(1000)
                val state = DroidCueApp.container.workflowRecorder.state.value
                if (!state.active) break
                val elapsed = formatElapsed((System.currentTimeMillis() - state.startedAt) / 1000)
                runCatching {
                    NotificationManagerCompat.from(this@RecorderForegroundService).notify(
                        NotificationHelper.RECORDER_ID,
                        NotificationHelper.recorderNotification(this@RecorderForegroundService, elapsed, state.stepCount),
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        ticker?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        internal fun formatElapsed(seconds: Long): String {
            val m = (seconds / 60).coerceAtLeast(0)
            val s = (seconds % 60).coerceAtLeast(0)
            return "%02d:%02d".format(m, s)
        }

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, RecorderForegroundService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, RecorderForegroundService::class.java)) }
        }
    }
}
