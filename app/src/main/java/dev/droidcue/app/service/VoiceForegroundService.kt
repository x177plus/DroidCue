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

class VoiceForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private fun currentVoiceOwner(): String? = runCatching {
        val container = DroidCueApp.container
        container.taskEngine.current.value
            ?.takeIf { it.isActive && it.source == dev.droidcue.app.data.TaskSource.VOICE }
            ?.id
    }.getOrNull()

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        ServiceCompat.startForeground(
            this,
            NotificationHelper.VOICE_ID,
            NotificationHelper.voiceNotification(this, "准备聆听", currentVoiceOwner()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, ACTION_UPDATE -> {
                val status = intent.getStringExtra(EXTRA_STATUS) ?: "正在聆听"
                ServiceCompat.startForeground(
                    this,
                    NotificationHelper.VOICE_ID,
                    NotificationHelper.voiceNotification(this, status, currentVoiceOwner()),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            }
            ACTION_STOP -> {
                DroidCueApp.container.voiceManager.stopLiveByUser()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.droidcue.app.VOICE_START"
        const val ACTION_UPDATE = "dev.droidcue.app.VOICE_UPDATE"
        const val ACTION_STOP = "dev.droidcue.app.VOICE_STOP"
        const val EXTRA_STATUS = "status"

        fun start(context: Context, status: String = "正在聆听") {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceForegroundService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_STATUS, status),
                )
            }
        }

        fun update(context: Context, status: String) {
            runCatching {
                val owner = runCatching {
                    DroidCueApp.container.taskEngine.current.value
                        ?.takeIf { it.isActive && it.source == dev.droidcue.app.data.TaskSource.VOICE }
                        ?.id
                }.getOrNull()
                NotificationManagerCompat.from(context).notify(
                    NotificationHelper.VOICE_ID,
                    NotificationHelper.voiceNotification(context, status, owner),
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceForegroundService::class.java)) }
        }
    }
}
