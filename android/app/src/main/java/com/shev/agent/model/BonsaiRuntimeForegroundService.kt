package com.shev.agent.model

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.shev.agent.R

/**
 * Raises process importance while the user-selected on-device Bonsai runtime is active.
 *
 * The native runtime is still owned by the application ViewModel in this incremental
 * migration. This service does not make the model immune to OS termination; it keeps
 * the process in the foreground-service class and exposes truthful ongoing status.
 */
class BonsaiRuntimeForegroundService : Service() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Локальная модель MegaAgent", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("MegaAgent поддерживает локальную модель")
            .setContentText("Android удерживает процесс активным; модель может быть загружена или выполняться")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    companion object {
        private const val CHANNEL_ID = "megaagent_bonsai_runtime"
        private const val NOTIFICATION_ID = 8401
        private const val ACTION_START = "com.shev.agent.action.START_BONSAI_SERVICE"
        private const val ACTION_STOP = "com.shev.agent.action.STOP_BONSAI_SERVICE"

        fun start(context: Context) {
            val intent = Intent(context, BonsaiRuntimeForegroundService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, BonsaiRuntimeForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
