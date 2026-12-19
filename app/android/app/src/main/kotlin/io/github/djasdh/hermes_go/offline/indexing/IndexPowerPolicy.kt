package io.github.djasdh.hermes_go.offline.indexing

/**
 * 后台索引的统一电源/热策略。
 *
 * 返回值是交给 UI 的等待原因（null 表示可以运行）：
 * - `thermal`：热保护开启且温度达到 MODERATE(>=2) 或范围外未知值；优先级最高，手动也不绕过。
 * - `low_battery`：低电量保护开启且电量 <=15%（即使充电+手动也暂停），或系统低电量且不满足
 *   “手动同步 + 正在充电”的免暂停条件。
 * - `charging`：仅自动同步且开启仅充电策略时，未充电需要等待。
 *
 * 手动同步跳过仅充电限制，但不会跳过真正的低电量（<=15% 或未充电的低电）与热保护。
 */
object IndexPowerPolicy {
    fun waitReason(
        manual: Boolean,
        chargingOnly: Boolean,
        lowBatteryPause: Boolean,
        thermalPause: Boolean,
        charging: Boolean,
        batteryLow: Boolean,
        thermalStatus: Int,
        percent: Int,
    ): String? {
        if (thermalPause && (thermalStatus !in 0..1)) return "thermal"
        if (lowBatteryPause) {
            val criticalLow = percent in 0..15
            if (criticalLow) return "low_battery"
            if (batteryLow && !(manual && charging)) return "low_battery"
        }
        if (!manual && chargingOnly && !charging) return "charging"
        return null
    }
}
