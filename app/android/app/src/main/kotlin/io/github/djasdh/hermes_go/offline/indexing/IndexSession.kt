package io.github.djasdh.hermes_go.offline.indexing

import io.github.djasdh.hermes_go.offline.actions.SearchActions

/**
 * 后台增量索引会话的生产入口。
 *
 * 受管来源来自构造参数；启用状态、重建与清理会持久化到 SearchActions 的状态存储。
 * `step` 在给定设备条件与分片预算下推进，返回可直接映射到冻结契约的字段：
 * `pauseReason`（小写 wire 或 null）、`done`、`embedded`、`nextCursor`、`coverage`。
 */
class IndexSession(
    private val actions: SearchActions,
    sources: List<String>,
) : AutoCloseable {
    private val managedSources: List<String> = actions.normalizeIndexSources(sources)
    @Volatile
    private var foreground: Boolean = false
    private val controlLock = Any()

    fun setForeground(active: Boolean) {
        foreground = active
    }

    fun setSourceEnabled(source: String, enabled: Boolean) {
        synchronized(controlLock) {
            actions.setIndexSourceEnabled(source, enabled)
        }
    }

    fun requestRebuild(source: String) {
        synchronized(controlLock) {
            actions.rebuildIndexSource(source)
        }
    }

    /** 仅清理指定系统来源的向量与扫描状态，不触碰其它来源及自定义集合。 */
    fun clear(sources: List<String>) {
        synchronized(controlLock) {
            actions.clearIndexSources(sources)
        }
    }

    /**
     * 推进一步。暂停优先级固定为 FOREGROUND -> NOT_CHARGING -> BATTERY_LOW -> THERMAL；
     * 热状态只允许 0(NONE) 与 1(LIGHT)，MODERATE(>=2) 及范围外未知值均暂停。
     */
    fun step(
        charging: Boolean,
        batteryLow: Boolean,
        thermalStatus: Int,
        maxShards: Int,
    ): Map<String, Any?> {
        require(maxShards > 0) { "maxShards 必须大于 0" }
        val pause = pauseReason(charging, batteryLow, thermalStatus)
        if (pause != null) {
            val coverage = actions.indexCoverageFor(managedSources)
            return linkedMapOf(
                "pauseReason" to pause,
                "done" to false,
                "embedded" to 0,
                "nextCursor" to null,
                "coverage" to coverage,
            )
        }
        val enabled = actions.enabledIndexSources(managedSources)
        val result = actions.syncIndexBackground(enabled, maxShards)
        @Suppress("UNCHECKED_CAST")
        val rawCoverage = result["coverage"] as? Map<String, Any?> ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val coverage = LinkedHashMap<String, Map<String, Any?>>(
            (rawCoverage["sources"] as? Map<String, Map<String, Any?>>) ?: emptyMap(),
        )
        val missing = managedSources.filter { it !in coverage }
        if (missing.isNotEmpty()) coverage.putAll(actions.indexCoverageFor(missing))
        @Suppress("UNCHECKED_CAST")
        val stats = result["stats"] as? Map<String, Any?> ?: emptyMap()
        val embedded = (stats["embedded"] as? Number)?.toInt() ?: 0
        return linkedMapOf(
            "pauseReason" to null,
            "done" to (result["done"] == true),
            "embedded" to embedded,
            "nextCursor" to (result["next_cursor"] as? String),
            "coverage" to coverage,
        )
    }

    override fun close() {
        // 每次后台调用自行释放嵌入资源；会话本身不持有需要额外关闭的连接。
    }

    private fun pauseReason(
        charging: Boolean,
        batteryLow: Boolean,
        thermalStatus: Int,
    ): String? {
        if (foreground) return "foreground"
        if (!charging) return "not_charging"
        if (batteryLow) return "battery_low"
        if (thermalStatus !in 0..6 || thermalStatus >= 2) return "thermal"
        return null
    }
}
