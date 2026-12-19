package io.github.djasdh.hermes_go.offline.indexing

import java.lang.reflect.Modifier
import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 紧急回归：真实机 USB 充电、电量 21%，但 Android 系统上报 battery_low=true 时，
 * 手动同步曾被 IndexSession 的旧暂停逻辑吞掉（不区分 manual / charging）。
 *
 * 生产需要在 offline.indexing 提供冻结对象：
 * `object IndexPowerPolicy { fun waitReason(manual, chargingOnly, lowBatteryPause, thermalPause,
 * charging, batteryLow, thermalStatus, percent): String? }`
 *
 * 返回值只允许 null 或 `"thermal"` / `"low_battery"` / `"charging"`。
 * 这里通过反射冻结接口，生产类尚未落地时测试应以明确 AssertionError 变红。
 */
class IndexPowerPolicyTest {
    private fun waitReason(
        manual: Boolean,
        chargingOnly: Boolean = true,
        lowBatteryPause: Boolean = true,
        thermalPause: Boolean = false,
        charging: Boolean = true,
        batteryLow: Boolean = false,
        thermalStatus: Int = 0,
        percent: Int = 50,
    ): String? = IndexPowerPolicyProbe.waitReason(
        manual = manual,
        chargingOnly = chargingOnly,
        lowBatteryPause = lowBatteryPause,
        thermalPause = thermalPause,
        charging = charging,
        batteryLow = batteryLow,
        thermalStatus = thermalStatus,
        percent = percent,
    )

    @Test
    fun usbChargingManualSyncAt21PercentIsAllowedDespiteStaleBatteryLowFlag() {
        val reason = waitReason(
            manual = true,
            chargingOnly = true,
            lowBatteryPause = true,
            thermalPause = false,
            charging = true,
            batteryLow = true,
            thermalStatus = 0,
            percent = 21,
        )
        assertNull("充电+手动+21% 即使 batteryLow=true 也不应被暂停", reason)
    }

    @Test
    fun manualSyncSkipsChargingOnlyRequirement() {
        val reason = waitReason(
            manual = true,
            chargingOnly = true,
            lowBatteryPause = true,
            thermalPause = false,
            charging = false,
            batteryLow = false,
            thermalStatus = 0,
            percent = 50,
        )
        assertNull("手动同步应跳过 chargingOnly，未充电且非低电不得返回 charging", reason)
    }

    @Test
    fun manualUnchargedLowBatteryIsStillPaused() {
        val reason = waitReason(
            manual = true,
            chargingOnly = true,
            lowBatteryPause = true,
            thermalPause = false,
            charging = false,
            batteryLow = true,
            thermalStatus = 0,
            percent = 21,
        )
        assertEquals("低电且未充电时手动同步不能跳过", "low_battery", reason)
    }

    @Test
    fun fifteenPercentOrBelowStillPausesEvenWhileChargingManually() {
        assertEquals(
            "电量 <= 15% 即使充电+手动也应暂停",
            "low_battery",
            waitReason(
                manual = true,
                chargingOnly = true,
                lowBatteryPause = true,
                thermalPause = false,
                charging = true,
                batteryLow = true,
                thermalStatus = 0,
                percent = 15,
            ),
        )
        assertNull(
            "电量 16% 且充电+手动时允许通过",
            waitReason(
                manual = true,
                chargingOnly = true,
                lowBatteryPause = true,
                thermalPause = false,
                charging = true,
                batteryLow = true,
                thermalStatus = 0,
                percent = 16,
            ),
        )
    }

    @Test
    fun automaticSyncNotChargingWaitsWithChargingReason() {
        assertEquals(
            "自动同步未充电且充电限制开启时应等待 charging",
            "charging",
            waitReason(
                manual = false,
                chargingOnly = true,
                lowBatteryPause = true,
                thermalPause = false,
                charging = false,
                batteryLow = false,
                thermalStatus = 0,
                percent = 50,
            ),
        )
        assertNull(
            "自动同步未充电但 chargingOnly=false 时不应因 charging 暂停",
            waitReason(
                manual = false,
                chargingOnly = false,
                lowBatteryPause = true,
                thermalPause = false,
                charging = false,
                batteryLow = false,
                thermalStatus = 0,
                percent = 50,
            ),
        )
    }

    @Test
    fun thermalProtectionTakesPriorityOverAllOtherReasons() {
        assertEquals(
            "热保护优先于低电、充电和手动",
            "thermal",
            waitReason(
                manual = true,
                chargingOnly = true,
                lowBatteryPause = true,
                thermalPause = true,
                charging = true,
                batteryLow = true,
                thermalStatus = 2,
                percent = 10,
            ),
        )
        assertEquals(
            "热保护优先于自动未充电等待",
            "thermal",
            waitReason(
                manual = false,
                chargingOnly = true,
                lowBatteryPause = false,
                thermalPause = true,
                charging = false,
                batteryLow = false,
                thermalStatus = 2,
                percent = 50,
            ),
        )
        assertEquals(
            "未知热状态值也应按热保护暂停",
            "thermal",
            waitReason(
                manual = true,
                chargingOnly = true,
                lowBatteryPause = true,
                thermalPause = true,
                charging = true,
                batteryLow = false,
                thermalStatus = 99,
                percent = 50,
            ),
        )
    }
}

/** 反射适配冻结的 `offline.indexing.IndexPowerPolicy` 对象，不在测试里复制生产策略。 */
private object IndexPowerPolicyProbe {
    private const val CLASS_NAME = "io.github.djasdh.hermes_go.offline.indexing.IndexPowerPolicy"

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
        val clazz = try {
            Class.forName(CLASS_NAME)
        } catch (error: ClassNotFoundException) {
            throw AssertionError(
                "缺少冻结生产对象 $CLASS_NAME：" +
                    "fun waitReason(manual, chargingOnly, lowBatteryPause, thermalPause, " +
                    "charging, batteryLow, thermalStatus, percent): String?",
                error,
            )
        }
        val method = clazz.methods.firstOrNull { method ->
            method.name == "waitReason" && method.parameterCount == 8
        } ?: throw AssertionError(
            "$CLASS_NAME 缺少 waitReason(8 参数) 方法；已声明：" +
                clazz.declaredMethods.joinToString { it.toString() },
        )
        val instance = if (Modifier.isStatic(method.modifiers)) {
            null
        } else {
            try {
                clazz.getField("INSTANCE").get(null)
            } catch (error: Exception) {
                throw AssertionError("$CLASS_NAME 应为 Kotlin object（缺少 INSTANCE）", error)
            }
        }
        val raw = try {
            method.invoke(
                instance,
                manual,
                chargingOnly,
                lowBatteryPause,
                thermalPause,
                charging,
                batteryLow,
                thermalStatus,
                percent,
            )
        } catch (error: InvocationTargetException) {
            throw error.targetException ?: error
        }
        return when (raw) {
            null -> null
            is String -> raw
            else -> throw AssertionError("$CLASS_NAME.waitReason 应返回 String?，实际为 $raw")
        }
    }
}
