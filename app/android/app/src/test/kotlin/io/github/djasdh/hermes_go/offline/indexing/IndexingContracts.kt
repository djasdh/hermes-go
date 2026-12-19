package io.github.djasdh.hermes_go.offline.indexing

/**
 * 后台增量索引的冻结契约（测试先行）。
 *
 * 生产实现应放在本包（例如后续新增 `BackgroundIndexing.kt` / `BackgroundIndexingSession` 的实现），
 * 保持这里的数据字段与调用语义；基线只有普通同步接口，因此测试通过
 * [BackgroundIndexingSessions.open] 的测试适配器接入现有 `SearchActions`，先得到可编译的红测。
 *
 * 相关的 Android 官方后台调度约束（用于解释字段取值，不引入 Android 依赖）：
 * - WorkManager 的 Constraints：`setRequiresCharging(true)`、
 *   `setRequiresBatteryNotLow(true)`、`setRequiresStorageNotLow(true)`、`setRequiresDeviceIdle(true)`；
 *   持久化工作跨进程死亡/重启恢复（https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work）。
 * - Doze / App Standby 会延后后台任务，前台查询不应等待后台建库
 *   （https://developer.android.com/training/monitoring-device-state/doze-standby）。
 * - 用户发起的工作可通过 `setExpedited(true)` / 前台服务提升优先级；批量后台索引只应让路，
 *   不能长期占用前台或全局锁（https://developer.android.com/develop/background-work/background-tasks/expedited）。
 * - `PowerManager.getCurrentThermalStatus()`（API 29+）返回 0..6：
 *   NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN
 *   （https://developer.android.com/reference/android/os/PowerManager#getCurrentThermalStatus()）。
 */
data class DeviceConditions(
    /** 是否正在充电（对应 JobInfo.isRequireCharging / WorkManager requiresCharging）。 */
    val charging: Boolean,
    /** 电量是否处于系统低电量状态（对应 JobInfo.isRequireBatteryNotLow）。 */
    val batteryLow: Boolean,
    /** `PowerManager.getCurrentThermalStatus()` 的 0..6 整数；未知值按过热处理。 */
    val thermalStatus: Int = 0,
)

/** 后台索引暂停原因。优先级由实现固定，测试会分别验证单项约束。 */
enum class IndexPauseReason(val wire: String) {
    /** 应用处于前台，后台建库让路给前台查询。 */
    FOREGROUND("foreground"),
    /** 未充电。 */
    NOT_CHARGING("not_charging"),
    /** 低电量。 */
    BATTERY_LOW("battery_low"),
    /** 热状态达到 MODERATE(2) 或更高（未知值也暂停）。 */
    THERMAL("thermal"),
}

/** 单次后台步允许处理的最大分片（嵌入/回查单位）数，不是来源条目数。 */
data class StepBudget(val maxShards: Int) {
    init {
        require(maxShards > 0) { "maxShards 必须大于 0" }
    }
}

data class StepReport(
    /** 非 null 表示本次没有做任何索引工作，已停在持久化检查点上。 */
    val pauseReason: IndexPauseReason?,
    /** 所有启用来源当前范围是否都处理完。暂停时通常为 false。 */
    val done: Boolean,
    /** 本步实际发生的嵌入次数（用于验证去重、分片预算与恢复不会重做）。 */
    val embedded: Int,
    /** 未完成时下一次恢复所用的不透明游标。 */
    val nextCursor: String?,
    /** 各来源覆盖信息；字段沿用 SearchActions coverage 的 complete/status/permission 等。 */
    val coverage: Map<String, Map<String, Any?>>,
)

/**
 * 后台索引会话的冻结接口。实现必须：
 * - 所有进度/控制/模型空间信息持久化，进程恢复后不重复嵌入已提交分片；
 * - 每次 `step` 最多嵌入 `budget.maxShards` 个分片；
 * - 前台活跃时立即让路（返回 FOREGROUND，不读写嵌入），恢复后从检查点继续；
 * - 不满足设备条件时暂停且不删除/修改已索引向量；
 * - 按来源独立启停、重建，不触碰其它来源；
 * - 模型空间/版本变化时隔离旧空间并重建，不把新查询混入旧向量空间；
 * - 权限不足只跳过并标记，不当作删除；权限恢复后覆盖状态能恢复完整。
 */
interface BackgroundIndexingSession : AutoCloseable {
    /** 前台开始/结束；前台期间 `step` 必须暂停。 */
    fun setForeground(active: Boolean)

    /** 按来源启用/停用后台索引；停用不删除已有向量。 */
    fun setSourceEnabled(source: String, enabled: Boolean)

    /** 请求重建单个来源：丢弃该来源进度并重新嵌入当前快照，不影响其它来源。 */
    fun requestRebuild(source: String)

    /**
     * 在给定设备条件与预算下推进一步。
     * 暂停判定顺序固定为：FOREGROUND -> NOT_CHARGING -> BATTERY_LOW -> THERMAL。
     * 热状态 MODERATE(2) 及以上或不在 0..6 的值都视为 THERMAL。
     */
    fun step(conditions: DeviceConditions, budget: StepBudget): StepReport

    override fun close() {}
}
