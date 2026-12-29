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

class McpForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        ServiceCompat.startForeground(
            this,
            NotificationHelper.MCP_ID,
            NotificationHelper.mcpNotification(this, "正在启动本地 MCP 服务"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "本地 MCP 服务运行中"
        runCatching {
            NotificationManagerCompat.from(this).notify(NotificationHelper.MCP_ID, NotificationHelper.mcpNotification(this, text))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.droidcue.app.MCP_START"
        const val EXTRA_TEXT = "text"

        fun start(context: Context, text: String) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, McpForegroundService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_TEXT, text),
                )
            }
        }

        fun update(context: Context, text: String) {
            runCatching {
                NotificationManagerCompat.from(context).notify(
                    NotificationHelper.MCP_ID,
                    NotificationHelper.mcpNotification(context, text),
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, McpForegroundService::class.java)) }
        }
    }
}
