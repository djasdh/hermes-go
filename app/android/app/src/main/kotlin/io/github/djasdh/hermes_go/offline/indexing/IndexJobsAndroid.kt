package io.github.djasdh.hermes_go.offline.indexing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R

/**
 * 用户操作触发的离线索引前台服务。只承载用户请求后的同步/自动增量，
 * 条件不满足或模型缺失时立即退出；长期后台恢复由 JobScheduler 负责。
 */
class IndexJobsService : Service() {
    companion object {
        const val ACTION_START = "io.github.djasdh.hermes_go.offline.indexing.START"
        const val ACTION_PAUSE = "io.github.djasdh.hermes_go.offline.indexing.PAUSE"
        const val ACTION_STOP = "io.github.djasdh.hermes_go.offline.indexing.STOP"
        private const val CHANNEL_ID = "hermes_offline_index"
        private const val NOTIFICATION_ID = 4720

        internal fun start(scoped: ScopedContext) {
            val intent = Intent(scoped, IndexJobsService::class.java)
                .setAction(ACTION_START)
                .putExtras(scopedExtrasForService(scoped))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                scoped.startForegroundService(intent)
            } else {
                scoped.startService(intent)
            }
        }
    }

    @Volatile
    private var activeScoped: ScopedContext? = null
    @Volatile
    private var timedOut: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val scoped = scopedFromIntent(this, intent)
        activeScoped = scoped
        when (intent?.action) {
            ACTION_PAUSE, ACTION_STOP -> {
                // 通知动作不在主线程等待暂停/停止完成。
                Thread({
                    runCatching { IndexJobs.call(scoped, "index.pause", emptyMap()) }
                    Handler(Looper.getMainLooper()).post {
                        stopForegroundCompat()
                        stopSelf()
                    }
                }, "hermes-index-notify-control").apply { isDaemon = true }.start()
                return START_NOT_STICKY
            }
        }
        timedOut = false
        ensureChannel()
        val notification = buildNotification(scoped, IndexJobs.notificationText(scoped))
        if (!startForegroundCompat(notification)) {
            ensureWorker(scoped)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureWorker(scoped)
        Thread({
            var lastText = IndexJobs.notificationText(scoped)
            try {
                while (!timedOut && workerActiveFor(scoped)) {
                    try {
                        Thread.sleep(1_000L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    if (timedOut) break
                    val text = IndexJobs.notificationText(scoped)
                    if (text != lastText) {
                        lastText = text
                        runCatching {
                            getSystemService(NotificationManager::class.java)
                                ?.notify(NOTIFICATION_ID, buildNotification(scoped, text))
                        }
                    }
                }
            } finally {
                if (!timedOut) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }, "hermes-offline-index-service").apply { isDaemon = true }.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout()
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout()
    }

    private fun handleForegroundTimeout() {
        timedOut = true
        val scoped = activeScoped
        if (scoped != null) {
            Thread({
                runCatching { IndexJobs.onServiceTimeout(scoped) }
            }, "hermes-index-fgs-timeout").apply { isDaemon = true }.start()
        }
        stopForegroundCompat()
        stopSelf()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "离线索引",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "后台建立本地检索索引"
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(scoped: ScopedContext, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pause = PendingIntent.getService(
            this,
            1,
            Intent(this, IndexJobsService::class.java)
                .setAction(ACTION_PAUSE)
                .putExtras(scopedExtrasForService(scoped)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, IndexJobsService::class.java)
                .setAction(ACTION_STOP)
                .putExtras(scopedExtrasForService(scoped)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Hermes Go")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(0, "暂停", pause)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun startForegroundCompat(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }
}

private fun scopedExtrasForService(scoped: ScopedContext) = Bundle().apply {
    putString(EXTRA_FILES_DIR, scoped.filesRoot.absolutePath)
    putString(EXTRA_CACHE_DIR, scoped.cacheRoot.absolutePath)
    putString(EXTRA_NO_BACKUP_DIR, scoped.noBackupRoot.absolutePath)
    putString(EXTRA_DATABASE_DIR, scoped.databasesRoot.absolutePath)
}

/** 系统 JobScheduler 持久任务：充电/非低电条件下补偿自动增量并恢复未完成同步。 */
class IndexJobsJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val scoped = scopedFromBundle(applicationContext, params.extras)
        val generation = params.extras?.getLong(EXTRA_JOB_GENERATION, -1L) ?: -1L
        val autoCompensation = params.extras?.getBoolean(EXTRA_JOB_AUTO_COMPENSATION, false) ?: false
        Thread({
            try {
                IndexJobs.onJobStart(scoped, generation, autoCompensation)
            } catch (error: Throwable) {
                // 向状态/失败列表记录，不向系统抛未捕获异常。
                IndexJobs.onJobError(scoped, error)
            } finally {
                jobFinished(params, false)
            }
        }, "hermes-offline-index-job").apply { isDaemon = true }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val scoped = scopedFromBundle(applicationContext, params.extras)
        runCatching { IndexJobs.onJobStopped(scoped) }
        return true
    }
}

/** 重启、包更新、解锁与恢复充电后的补偿入口。 */
class IndexJobsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> IndexJobs.initialize(context)
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_SCREEN_ON -> {
                IndexJobs.initialize(context)
                IndexJobs.onSystemWake(context)
            }
        }
    }
}
