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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Owns the lifetime of the on-device Bonsai runtime.
 *
 * The JNI backend is retained by BonsaiRuntimeOwner rather than an Activity ViewModel.
 * A sticky restart reloads the verified model before the next chat request.
 */
class BonsaiRuntimeForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            BonsaiRuntimeOwner.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        // Android supplies a null intent when recreating a START_STICKY service after
        // process death. Restore the verified native model even if no Activity is open.
        if (intent == null && BonsaiRuntimeOwner.current() == null) {
            restoreBackendAfterStickyRestart()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun restoreBackendAfterStickyRestart() {
        serviceScope.launch {
            try {
                val installer = BonsaiInstallManager(applicationContext)
                if (!installer.isModelInstalled() || !installer.isRuntimeInstalled()) {
                    updateNotification("Файлы Bonsai не найдены; запуск будет восстановлен из приложения")
                    return@launch
                }
                val backend = BonsaiRuntimeOwner.loadIfNeeded(applicationContext, installer)
                updateNotification("Bonsai восстановлена и удерживается сервисом в памяти")
                // Touch runtime info so an invalid JNI handle cannot be marked as restored.
                backend.accelerationStatus
            } catch (failure: Exception) {
                updateNotification("Не удалось восстановить Bonsai: ${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Локальная модель MegaAgent", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(
        message: String = "Сервис удерживает локальную модель в памяти при переключении приложений"
    ): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("MegaAgent — локальная модель")
            .setContentText(message)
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
            // Release native memory before the model files are deleted. This is safe even
            // if Android has already destroyed the service instance.
            BonsaiRuntimeOwner.release()
            context.startService(Intent(context, BonsaiRuntimeForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
