package io.github.djasdh.hermes_go.offline.management

import java.util.concurrent.atomic.AtomicBoolean

/** 模型加载器：把已安装模型装载为可关闭句柄。 */
fun interface ModelLoader {
    fun load(model: InstalledModel): AutoCloseable
}

/** 单个模型租约；close 幂等，仅当该模型最后一个租约关闭时卸载一次。 */
class ModelLease internal constructor(
    val model: InstalledModel,
    val handle: AutoCloseable,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose()
        }
    }
}

/** 按模型身份复用已加载句柄；加载失败不污染池，之后可重试。 */
class ModelLeaseManager(private val loader: ModelLoader) {
    private class Pooled(
        val handle: AutoCloseable,
        var leases: Int,
    )

    private val lock = Any()
    private val entries = HashMap<InstalledModel, Pooled>()

    fun acquire(model: InstalledModel): ModelLease {
        val handle = synchronized(lock) {
            val existing = entries[model]
            if (existing != null) {
                existing.leases += 1
                existing.handle
            } else {
                val loaded = loader.load(model)
                entries[model] = Pooled(loaded, 1)
                loaded
            }
        }
        return ModelLease(model, handle) {
            var toClose: AutoCloseable? = null
            synchronized(lock) {
                val current = entries[model]
                if (current != null && current.handle === handle) {
                    current.leases -= 1
                    if (current.leases <= 0) {
                        entries.remove(model)
                        toClose = current.handle
                    }
                }
            }
            toClose?.close()
        }
    }

    fun loadedCount(): Int = synchronized(lock) { entries.size }
}
