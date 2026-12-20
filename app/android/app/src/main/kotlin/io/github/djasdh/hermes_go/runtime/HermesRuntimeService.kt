package io.github.djasdh.hermes_go.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R

/**
 * Keeps the local Hermes runtime (PRoot + Node Bridge) alive while the app is
 * in the background. The bridge is the process this service owns; the Gateway
 * it starts is a child of that PRoot session and exits on its own idle timer.
 */
class HermesRuntimeService : Service() {
    companion object {
        const val ACTION_START = "io.github.djasdh.hermes_go.runtime.START"
        const val ACTION_STOP = "io.github.djasdh.hermes_go.runtime.STOP"
        private const val CHANNEL_ID = "hermes_runtime"
        private const val NOTIFICATION_ID = 4711

        fun start(context: Context) {
            val intent = Intent(context, HermesRuntimeService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, HermesRuntimeService::class.java).setAction(ACTION_STOP))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        HermesRuntimeController.get(this).notifications.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i("HermesRuntime", "service action=${intent?.action}")
        when (intent?.action) {
            ACTION_STOP -> {
                HermesRuntimeController.get(this).stop()
                stopForegroundCompat()
                stopSelf()
            }
            ACTION_START, null -> {
                ensureChannel()
                startForegroundCompat(buildNotification())
                HermesRuntimeController.get(this).start()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        HermesRuntimeController.get(this).notifications.close()
        HermesRuntimeController.get(this).stop()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Hermes 本机运行时", NotificationManager.IMPORTANCE_LOW).apply {
                description = "本机 Hermes Agent 在后台执行任务"
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, HermesRuntimeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_hermes)
            .setContentTitle("Hermes Go")
            .setContentText("本机 Hermes 正在运行")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "停止运行时", stop)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
