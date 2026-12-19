package io.github.djasdh.hermes_go.offline.actions

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import io.github.djasdh.hermes_go.offline.management.InstalledModel
import io.github.djasdh.hermes_go.offline.management.ModelLease
import io.github.djasdh.hermes_go.offline.management.ModelLeaseManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 可由运行时句柄报告自身是否已经真正完成装载；未实现者视为已装载。 */
internal interface LoadAwareRuntime {
    fun isRuntimeLoaded(): Boolean
}

/** 嵌入引擎的进程级租约；[engine] 在租约有效期内可用。 */
internal interface EmbeddingEngineLease : AutoCloseable {
    val engine: EmbeddingEngine
}

/**
 * 进程级离线模型运行时缓存。前台动作、后台索引与管理操作共用同一份已加载模型：
 * 每个操作按需租用句柄，释放后保留缓存供下一次复用；空闲超时、内存压力、显式卸载或
 * 模型替换会关闭句柄。模型替换/删除通过 [exclusive] 等待所有在用租约结束并排除缓存。
 *
 * 模型 id 固定为 `embedding` 与 `vision`。
 */
object OfflineRuntimes {
    const val EMBEDDING = "embedding"
    const val VISION = "vision"

    private const val DEFAULT_IDLE_TIMEOUT_MS = 30_000L

    /** 允许测试或宿主通过系统属性缩短空闲回收窗口；非正值忽略。 */
    @Volatile
    internal var idleTimeoutMs: Long =
        System.getProperty("hermes.offline.runtime.idleTimeoutMs")
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: DEFAULT_IDLE_TIMEOUT_MS

    private val buckets = ConcurrentHashMap<String, Bucket>()

    private val scheduler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "offline-runtime-idle").apply { isDaemon = true }
        }
    }

    private val attachLock = Any()
    private var attachedApplication: Context? = null
    private var trimCallbacks: ComponentCallbacks2? = null

    @JvmStatic
    fun loaded(id: String): Boolean = bucket(id).loaded()

    /** 无在用租约时卸载该 id 的全部模型并返回 true；正在加载/租用则返回 false。 */
    @JvmStatic
    fun unload(id: String): Boolean = bucket(id).unload()

    /** 内存压力下卸载所有空闲模型；仍在租用的模型在最后一个租约结束后立即卸载。 */
    @JvmStatic
    fun trim() {
        buckets.values.forEach { it.trim() }
    }

    /**
     * 独占该 id 的模型生命周期：等待现有租约全部结束并先卸载缓存，block 执行期间阻止新的
     * 加载/租用，结束后再允许按需重新加载。用于模型文件替换或删除。
     */
    @JvmStatic
    fun <T> exclusive(id: String, block: () -> T): T = bucket(id).exclusive(block)

    internal fun acquireEmbedding(path: String): RuntimeLease<EmbeddingEngine> {
        val key = File(path).absolutePath
        return bucket(EMBEDDING).acquire(key) { ModelEmbeddingEngine(key) }
    }

    internal fun acquireVision(
        path: String,
        threads: Int?,
        maxOutputTokens: Int?,
        opener: VisionModelOpener = LiteRtVisionModelOpener,
    ): RuntimeLease<VisionModelSession> {
        val absolutePath = File(path).absolutePath
        val key = "$absolutePath|threads=$threads|max_output_tokens=$maxOutputTokens"
        return bucket(VISION).acquire(key) {
            opener.open(absolutePath, threads, maxOutputTokens)
        }
    }

    /** 注册进程级内存压力回调；只持有 Application 上下文，不依赖前台 Activity。 */
    internal fun attach(context: Context) {
        val app = context.applicationContext ?: context
        val callback: ComponentCallbacks2
        val previousApp: Context?
        val previousCallback: ComponentCallbacks2?
        synchronized(attachLock) {
            if (attachedApplication === app) return
            previousApp = attachedApplication
            previousCallback = trimCallbacks
            callback = object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    trim()
                }

                override fun onLowMemory() {
                    trim()
                }

                override fun onConfigurationChanged(newConfig: Configuration) {
                    // 配置变化与模型缓存无关。
                }
            }
            attachedApplication = app
            trimCallbacks = callback
        }
        try {
            if (previousApp != null && previousCallback != null) {
                previousApp.unregisterComponentCallbacks(previousCallback)
            }
        } catch (_: Throwable) {
            // 旧上下文可能已销毁；注册新回调继续生效。
        }
        try {
            app.registerComponentCallbacks(callback)
        } catch (_: Throwable) {
            // 单元测试环境或已销毁上下文无法注册时不阻断模型使用。
        }
    }

    private fun bucket(id: String): Bucket = buckets.computeIfAbsent(id) { Bucket(id) }

    /**
     * 单个 id 的租约与独占边界。复用 AC 组的 [ModelLeaseManager] 负责句柄复用与并发加载，
     * 这里额外保留常驻租约以支持空闲缓存、内存压力卸载和独占替换。
     */
    private class Bucket(private val id: String) {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val entries = HashMap<String, Entry>()
        private var exclusiveOwner: Thread? = null
        private var exclusiveDepth = 0
        private var exclusiveWaiters = 0

        private class Entry(
            val key: String,
            val model: InstalledModel,
            val manager: ModelLeaseManager,
            val resident: ModelLease,
        ) {
            var active: Int = 0
            var idleToken: Long = 0L
            var idleFuture: ScheduledFuture<*>? = null
            var removeWhenIdle: Boolean = false
        }

        fun <T : AutoCloseable> acquire(key: String, loader: () -> T): RuntimeLease<T> {
            lock.withLock {
                if (exclusiveOwner === Thread.currentThread()) {
                    throw IllegalStateException("模型正在独占替换或删除中：$id")
                }
                while (exclusiveOwner != null || exclusiveWaiters > 0) {
                    changed.awaitUninterruptibly()
                    if (exclusiveOwner === Thread.currentThread()) {
                        throw IllegalStateException("模型正在独占替换或删除中：$id")
                    }
                }
                val existing = entries[key]
                val entry = if (existing != null) {
                    cancelIdleLocked(existing)
                    existing
                } else {
                    val manager = ModelLeaseManager { loader() as AutoCloseable }
                    val model = modelFor(key)
                    val resident = manager.acquire(model)
                    Entry(key, model, manager, resident).also { entries[key] = it }
                }
                val userLease = entry.manager.acquire(entry.model)
                entry.active += 1
                @Suppress("UNCHECKED_CAST")
                val value = userLease.handle as T
                return RuntimeLease(value) { release(key, entry, userLease) }
            }
        }

        fun loaded(): Boolean = lock.withLock {
            entries.values.any { entry ->
                val handle = entry.resident.handle
                (handle as? LoadAwareRuntime)?.isRuntimeLoaded() ?: true
            }
        }

        fun unload(): Boolean {
            val toClose = ArrayList<ModelLease>()
            lock.withLock {
                if (exclusiveOwner != null && exclusiveOwner !== Thread.currentThread()) return false
                if (entries.isEmpty()) return false
                if (entries.values.any { it.active > 0 }) return false
                val removed = entries.values.toList()
                entries.clear()
                for (entry in removed) {
                    cancelIdleLocked(entry)
                    toClose += entry.resident
                }
                changed.signalAll()
            }
            toClose.forEach(::closeQuietly)
            return toClose.isNotEmpty()
        }

        fun trim() {
            val toClose = ArrayList<ModelLease>()
            lock.withLock {
                val iterator = entries.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next().value
                    if (entry.active > 0) {
                        // 当前调用不能被中途卸载；最后一个租约结束后立即释放。
                        entry.removeWhenIdle = true
                    } else {
                        iterator.remove()
                        cancelIdleLocked(entry)
                        toClose += entry.resident
                    }
                }
            }
            toClose.forEach(::closeQuietly)
        }

        fun <T> exclusive(block: () -> T): T {
            val toClose = ArrayList<ModelLease>()
            var nested = false
            lock.withLock {
                if (exclusiveOwner === Thread.currentThread()) {
                    exclusiveDepth += 1
                    nested = true
                } else {
                    exclusiveWaiters += 1
                    try {
                        while (exclusiveOwner != null ||
                            entries.values.any { it.active > 0 }
                        ) {
                            changed.awaitUninterruptibly()
                        }
                        exclusiveOwner = Thread.currentThread()
                        exclusiveDepth = 1
                        for (entry in entries.values) {
                            cancelIdleLocked(entry)
                            toClose += entry.resident
                        }
                        entries.clear()
                    } finally {
                        exclusiveWaiters -= 1
                    }
                }
            }
            if (!nested) toClose.forEach(::closeQuietly)
            try {
                return block()
            } finally {
                lock.withLock {
                    exclusiveDepth -= 1
                    if (exclusiveDepth <= 0) {
                        exclusiveDepth = 0
                        exclusiveOwner = null
                        changed.signalAll()
                    }
                }
            }
        }

        private fun release(key: String, entry: Entry, userLease: ModelLease) {
            var toClose: ModelLease? = null
            lock.withLock {
                try {
                    userLease.close()
                } catch (_: Throwable) {
                    // 保留常驻租约时用户租约关闭不应卸载句柄；异常不破坏计数。
                }
                if (entry.active > 0) entry.active -= 1
                if (entry.active == 0) {
                    if (entry.removeWhenIdle) {
                        if (entries[key] === entry) entries.remove(key)
                        cancelIdleLocked(entry)
                        toClose = entry.resident
                    } else if (entries[key] === entry) {
                        scheduleIdleLocked(key, entry)
                    }
                    changed.signalAll()
                }
            }
            toClose?.let(::closeQuietly)
        }

        private fun scheduleIdleLocked(key: String, entry: Entry) {
            entry.idleFuture?.cancel(false)
            entry.idleFuture = null
            entry.idleToken += 1
            val token = entry.idleToken
            val delay = idleTimeoutMs
            entry.removeWhenIdle = false
            entry.idleFuture = scheduler.schedule(
                {
                    val toClose = lock.withLock {
                        if (entries[key] !== entry || entry.active > 0 || entry.idleToken != token) {
                            null
                        } else {
                            entries.remove(key)
                            entry.idleFuture = null
                            entry.idleToken += 1
                            changed.signalAll()
                            entry.resident
                        }
                    }
                    toClose?.let(::closeQuietly)
                },
                delay,
                TimeUnit.MILLISECONDS,
            )
        }

        private fun cancelIdleLocked(entry: Entry) {
            entry.idleFuture?.cancel(false)
            entry.idleFuture = null
            entry.idleToken += 1
        }

        private fun modelFor(key: String): InstalledModel = InstalledModel(
            id = id,
            version = key,
            file = File(key),
            sizeBytes = 0L,
            sha256 = "",
        )
    }
}

/** 单次操作持有的进程级模型租约；close 幂等，只释放本次租用，不直接卸载缓存模型。 */
internal class RuntimeLease<T : AutoCloseable> internal constructor(
    val value: T,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose()
        }
    }
}

private fun closeQuietly(lease: AutoCloseable) {
    try {
        lease.close()
    } catch (_: Throwable) {
        // 卸载失败不保留失效缓存条目，下一次可重新加载。
    }
}
