package io.github.djasdh.hermes_go.offline.management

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
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R

/**
 * 模型下载前台服务（manifest 声明为 `foregroundServiceType="dataSync"`）。
 *
 * 只负责在传输期间保持进程优先级并显示低打扰通知；真正的下载线程、断点与恢复状态由
 * [ModelTaskCoordinator] 持有，可在服务被杀后由任务日志恢复，不在服务里保存唯一状态。
 */
class ModelTransferService : Service() {
    companion object {
        internal const val ACTION_STOP = "io.github.djasdh.hermes_go.offline.management.ModelTransferService.STOP"
        private const val CHANNEL_ID = "offline_model_transfer"
        private const val NOTIFICATION_ID = 4721

        fun start(context: Context) {
            val app = context.applicationContext ?: context
            try {
                val intent = Intent(app, ModelTransferService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            } catch (_: Throwable) {
                // 后台启动限制或测试环境不允许 FGS 时，进程内下载线程仍可继续；
                // 用户回到前台打开模型页后 recover() 会重新申请前台服务。
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext ?: context
            try {
                app.stopService(Intent(app, ModelTransferService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val coordinator = ModelTaskCoordinator.get(this)
        if (intent?.action == ACTION_STOP) {
            coordinator.pauseForServiceStop(ModelServiceStopReason.NOTIFICATION_STOP)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        val startedForeground = try {
            startForegroundCompat(buildNotification())
            true
        } catch (_: Throwable) {
            false
        }
        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }
        coordinator.onServiceStarted()
        if (!coordinator.hasActiveWork()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /** Android 15+ 前台服务超时：请求暂停并保存断点，立即退前台，不在主线程等待工作线程。 */
    override fun onTimeout(startId: Int) {
        handleServiceTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleServiceTimeout()
    }

    private fun handleServiceTimeout() {
        try {
            ModelTaskCoordinator.get(this).pauseForServiceStop(ModelServiceStopReason.SERVICE_TIMEOUT)
        } catch (_: Throwable) {
        }
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "离线模型下载",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "后台下载离线模型时的传输进度"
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
            Intent(this, ModelTransferService::class.java).setAction(ACTION_STOP),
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
            .setContentText("正在下载离线模型")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }
}
