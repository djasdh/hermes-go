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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 离线索引唯一常驻通知：手动前台服务、JobScheduler（自动/恢复/续建）与 fallback worker
 * 共用同一个 notification id / channel，按真实 worker 生命周期显示进度并撤销。
 */
internal object IndexWorkNotifications {
    const val CHANNEL_ID = "hermes_offline_index"
    const val NOTIFICATION_ID = 4720
    private const val TITLE = "Hermes Go 正在建立记忆"
    private const val EXPANDED_TEXT = "可以锁屏或切换应用，请勿强行停止 Hermes Go。"
    private const val PAUSE_LABEL = "暂停"
    private const val REQUEST_OPEN = 0
    private const val REQUEST_PAUSE = 1

    private val lock = Any()
    private val foregroundOwners = HashSet<Any>()
    private val workOwners = HashSet<Any>()
    private var visible = false
    private var lastSignature: String? = null

    fun acquireForeground(context: Context, scoped: ScopedContext, owner: Any): Notification {
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        ensureChannel(context)
        val notification = buildNotification(context, scoped, snapshot)
        synchronized(lock) {
            foregroundOwners.add(owner)
            visible = true
            lastSignature = signature(snapshot)
        }
        return notification
    }

    fun foregroundStartFailed(context: Context, scoped: ScopedContext, owner: Any) {
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        synchronized(lock) {
            foregroundOwners.remove(owner)
            if (foregroundOwners.isEmpty()) {
                if (workOwners.isEmpty() || snapshot.paused || !snapshot.active) {
                    workOwners.clear()
                    cancelLocked(context)
                } else {
                    visible = false
                    postLocked(context, scoped, snapshot)
                }
            }
        }
    }

    fun releaseForeground(context: Context, scoped: ScopedContext, owner: Any) {
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        synchronized(lock) {
            foregroundOwners.remove(owner)
            if (foregroundOwners.isNotEmpty()) return
            if (workOwners.isEmpty() || snapshot.paused || !snapshot.active) {
                workOwners.clear()
                cancelLocked(context)
            } else {
                // stopForeground 可能已 DETACH/REMOVE 同一通知，仍活跃的 worker 必须重新确保显示。
                visible = false
                postLocked(context, scoped, snapshot)
            }
        }
    }

    fun acquireWork(scoped: ScopedContext): Any {
        val token = Any()
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        synchronized(lock) {
            workOwners.add(token)
            if (!snapshot.paused && snapshot.active) {
                postLocked(scoped, scoped, snapshot)
            }
        }
        return token
    }

    fun releaseWork(token: Any?, scoped: ScopedContext) {
        if (token == null) return
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        synchronized(lock) {
            if (!workOwners.remove(token)) return
            if (foregroundOwners.isNotEmpty()) return
            if (workOwners.isEmpty() || snapshot.paused || !snapshot.active) {
                workOwners.clear()
                cancelLocked(scoped)
            } else {
                postLocked(scoped, scoped, snapshot)
            }
        }
    }

    fun onStateChanged(scoped: ScopedContext) {
        val snapshot = IndexJobs.notificationSnapshot(scoped)
        synchronized(lock) {
            if (snapshot.paused || !snapshot.active) {
                if (foregroundOwners.isEmpty()) {
                    workOwners.clear()
                    cancelLocked(scoped)
                }
                return
            }
            if (foregroundOwners.isEmpty() && workOwners.isEmpty()) return
            postLocked(scoped, scoped, snapshot)
        }
    }

    fun cancelAll(context: Context) {
        synchronized(lock) {
            foregroundOwners.clear()
            workOwners.clear()
            cancelLocked(context)
        }
    }

    fun hasActiveWork(): Boolean = synchronized(lock) { workOwners.isNotEmpty() }

    private fun postLocked(context: Context, scoped: ScopedContext, snapshot: IndexNotificationSnapshot) {
        val nextSignature = signature(snapshot)
        if (visible && nextSignature == lastSignature) {
            return
        }
        ensureChannel(context)
        val notification = buildNotification(context, scoped, snapshot)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess) {
            visible = true
            lastSignature = nextSignature
        }
    }

    private fun cancelLocked(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        visible = false
        lastSignature = null
    }

    private fun signature(snapshot: IndexNotificationSnapshot): String =
        "${snapshot.indeterminate}:${snapshot.indexed}:${snapshot.total}"

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "离线索引",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "后台建立本地检索索引"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
    }

    private fun buildNotification(
        context: Context,
        scoped: ScopedContext,
        snapshot: IndexNotificationSnapshot,
    ): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        val pause = PendingIntent.getBroadcast(
            context,
            REQUEST_PAUSE,
            Intent(context, IndexJobsBootReceiver::class.java)
                .setAction(IndexJobsService.ACTION_PAUSE)
                .putExtras(scopedExtrasForService(scoped)),
            flags,
        )
        val collapsed = if (snapshot.indeterminate) {
            "正在准备整理 · 已整理 ${snapshot.indexed} 项"
        } else {
            "已整理 ${snapshot.indexed}/${snapshot.total} 项 · ${snapshot.percent}%"
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hermes)
            .setContentTitle(TITLE)
            .setContentText(collapsed)
            .setStyle(Notification.BigTextStyle().bigText(EXPANDED_TEXT))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(0, PAUSE_LABEL, pause)
        if (snapshot.indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, snapshot.percent, false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }
}

/**
 * 用户操作触发的离线索引前台服务。只承载用户请求后的同步/自动增量，
 * 条件不满足或模型缺失时立即退出；长期后台恢复由 JobScheduler 负责。
 */
class IndexJobsService : Service() {
    companion object {
        const val ACTION_START = "io.github.djasdh.hermes_go.offline.indexing.START"
        const val ACTION_PAUSE = "io.github.djasdh.hermes_go.offline.indexing.PAUSE"
        const val ACTION_STOP = "io.github.djasdh.hermes_go.offline.indexing.STOP"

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
    @Volatile
    private var destroyed: Boolean = false
    private val watcherStarted = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val scoped = scopedFromIntent(this, intent)
        activeScoped = scoped
        when (intent?.action) {
            ACTION_PAUSE, ACTION_STOP -> {
                // 兼容显式服务控制；通知动作本身使用非导出广播，避免后台服务启动限制。
                Thread({
                    runCatching { IndexJobs.call(scoped, "index.pause", emptyMap()) }
                    Handler(Looper.getMainLooper()).post {
                        stopForegroundAndRelease()
                        stopSelf()
                    }
                }, "hermes-index-notify-control").apply { isDaemon = true }.start()
                return START_NOT_STICKY
            }
        }
        timedOut = false
        val notification = IndexWorkNotifications.acquireForeground(this, scoped, this)
        if (!startForegroundCompat(notification)) {
            IndexWorkNotifications.foregroundStartFailed(this, scoped, this)
            released.set(true)
            ensureWorker(scoped)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureWorker(scoped)
        if (watcherStarted.compareAndSet(false, true)) {
            Thread({
                try {
                    while (!timedOut && !destroyed && workerActiveFor(scoped) &&
                        !IndexJobs.isPaused(scoped)
                    ) {
                        try {
                            Thread.sleep(500L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                } finally {
                    if (!timedOut && !destroyed) {
                        stopForegroundAndRelease()
                        stopSelf()
                    }
                }
            }, "hermes-offline-index-service").apply { isDaemon = true }.start()
        }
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
            IndexWorkNotifications.cancelAll(scoped)
            Thread({
                runCatching { IndexJobs.onServiceTimeout(scoped) }
            }, "hermes-index-fgs-timeout").apply { isDaemon = true }.start()
        }
        stopForegroundAndRelease()
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        if (!released.get()) stopForegroundAndRelease()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                IndexWorkNotifications.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(IndexWorkNotifications.NOTIFICATION_ID, notification)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun stopForegroundAndRelease() {
        if (!released.compareAndSet(false, true)) return
        val scoped = activeScoped ?: scopedFromIntent(this, null)
        val keepNotification = IndexWorkNotifications.hasActiveWork()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(
                    if (keepNotification) {
                        Service.STOP_FOREGROUND_DETACH
                    } else {
                        Service.STOP_FOREGROUND_REMOVE
                    },
                )
            } else {
                @Suppress("DEPRECATION")
                stopForeground(!keepNotification)
            }
        }
        IndexWorkNotifications.releaseForeground(this, scoped, this)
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

/** 重启、包更新、解锁与恢复充电后的补偿入口；同时接收通知栏显式非导出暂停广播。 */
class IndexJobsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            IndexJobsService.ACTION_PAUSE, IndexJobsService.ACTION_STOP -> {
                val pending = goAsync()
                val appContext = context.applicationContext ?: context
                Thread({
                    try {
                        IndexJobs.pauseFromNotification(appContext)
                    } finally {
                        pending.finish()
                    }
                }, "hermes-index-notify-control").apply { isDaemon = true }.start()
            }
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
