package io.github.djasdh.hermes_go.offline.indexing

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 通知历史新增/移除/seed 后的增量索引触发。
 *
 * 多个系统回调在后台单线程中合并为一次延迟触发；不启动前台服务，
 * 只调度 JobScheduler。调用方必须过滤本应用自有通知，避免通知写历史后
 * 再次触发索引形成递归。
 */
object IndexNotificationTrigger {
    private const val DEBOUNCE_MS = 600L

    private val lock = Any()
    private var pending: ScheduledFuture<*>? = null
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "hermes-notification-index-trigger").apply { isDaemon = true }
    }

    fun schedule(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            pending?.cancel(false)
            pending = executor.schedule(
                {
                    runCatching { IndexJobs.changed(app) }
                },
                DEBOUNCE_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }
}
