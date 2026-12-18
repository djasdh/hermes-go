package io.github.djasdh.hermes_go.offline.actions

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按固定应用私有模型路径复用 M01 引擎。仅模型引擎进入此池；数据库、目录与媒体入口
 * 仍由每次 Runtime 独立创建，不持有跨调用状态。
 *
 * 同一路径的多个 VectorActions 共享同一个引擎；最后一个引用 close 时卸载引擎并移出池，
 * 之后再次创建会得到新的可加载引擎，不会遗留已关闭或重复加载的实例。
 */
internal class ModelEnginePool(private val factory: (String) -> EmbeddingEngine) {
    internal class Entry(val engine: EmbeddingEngine) {
        var leases: Int = 0
    }

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    fun acquire(path: String): ModelEngineLease {
        val key = keyOf(path)
        val entry = synchronized(lock) {
            val current = entries.getOrPut(key) { Entry(factory(path)) }
            current.leases++
            current
        }
        return ModelEngineLease(this, key, entry)
    }

    internal fun release(key: String, entry: Entry) {
        var toClose: EmbeddingEngine? = null
        synchronized(lock) {
            val current = entries[key]
            if (current !== entry) return
            entry.leases--
            if (entry.leases <= 0) {
                entries.remove(key)
                toClose = entry.engine
            }
        }
        toClose?.let { engine ->
            try {
                engine.close()
            } catch (_: Throwable) {
                // 最后一个引用释放时卸载失败不保留失效条目；下一次可重新创建。
            }
        }
    }

    internal fun size(): Int = synchronized(lock) { entries.size }

    private fun keyOf(path: String): String = File(path).absolutePath
}

internal class ModelEngineLease internal constructor(
    private val pool: ModelEnginePool,
    private val key: String,
    private val entry: ModelEnginePool.Entry,
) : AutoCloseable {
    val engine: EmbeddingEngine get() = entry.engine
    private val lock = Any()
    private var released = false

    override fun close() {
        synchronized(lock) {
            if (released) return
            released = true
        }
        pool.release(key, entry)
    }
}

internal class VectorActionRuntime(
    val core: VectorActionCore,
    private val release: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            release()
        } catch (_: Throwable) {
            // 调用方关闭时的清理错误不覆盖原结果。
        }
    }
}

/**
 * 单个 VectorActions 实例的运行时会话：首次使用才创建 Runtime，close 释放引擎租约；
 * close 后再次使用或创建新实例会重新取得可用引擎，数据库连接仍每次按需打开。
 */
internal class VectorActionSession(
    private val runtimeFactory: () -> VectorActionRuntime,
) : AutoCloseable {
    private val lock = Any()
    private var runtime: VectorActionRuntime? = null

    fun current(): VectorActionRuntime = synchronized(lock) {
        val existing = runtime
        if (existing != null && !existing.isClosed) return existing
        runtimeFactory().also { runtime = it }
    }

    override fun close() {
        val active = synchronized(lock) {
            val current = runtime
            runtime = null
            current
        }
        active?.close()
    }
}
