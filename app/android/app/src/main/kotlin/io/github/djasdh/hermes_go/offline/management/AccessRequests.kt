package io.github.djasdh.hermes_go.offline.management

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import io.flutter.plugin.common.MethodChannel

/**
 * 权限申请与系统设置跳转的生产入口，供主 Activity 接入 Flutter 通道。
 *
 * - `permissions.request`：验证参数后在主线程发起运行时权限请求，结果在
 *   [onRequestPermissionsResult] 回调中返回最新行；
 * - `permissions.settings`：打开对应系统设置页（应用详情、通知设置、通知使用权，
 *   以及 extras 中的无障碍/悬浮窗/电池优化）；
 * - 请求码与 Activity 中其他功能独立，回调命中时返回 true 由接入方跳过 super。
 */
class AccessRequests(private val activity: Activity) {
    private data class PendingRequest(
        val id: String,
        val result: MethodChannel.Result,
        val requested: Array<String>,
    )

    private var pending: PendingRequest? = null

    fun handle(
        method: String,
        args: Map<String, Any?>,
        result: MethodChannel.Result,
    ): Boolean {
        if (method != METHOD_REQUEST && method != METHOD_SETTINGS) return false
        runOnMain {
            try {
                when (method) {
                    METHOD_REQUEST -> handleRequest(args, result)
                    METHOD_SETTINGS -> handleSettings(args, result)
                }
            } catch (error: Exception) {
                result.error(
                    "UNAVAILABLE",
                    "权限操作失败：${error.message ?: error.javaClass.simpleName}",
                    null,
                )
            }
        }
        return true
    }

    /**
     * 匹配本组独立请求码；命中后把最新权限行交还给等待中的 Flutter 调用。
     * 返回 true 表示本次回调已由本组处理。
     */
    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        if (requestCode != REQUEST_CODE) return false
        val current = pending ?: return true
        pending = null
        try {
            val facts = PermissionDeviceSupport.facts(activity)
            val baseStatus = PermissionManagement.resolveStatus(
                sdkInt = facts.sdkInt,
                id = current.id,
                granted = facts.granted,
                notificationsEnabled = facts.notificationsEnabled,
                listenerEnabled = facts.listenerEnabled,
                permanentlyDenied = emptySet(),
            )
            val denied = facts.permanentlyDenied.toMutableSet()
            if (baseStatus == PermissionManagement.STATUS_GRANTED ||
                baseStatus == PermissionManagement.STATUS_PARTIAL
            ) {
                denied.remove(current.id)
            } else if (baseStatus == PermissionManagement.STATUS_DENIED && grantResults.isNotEmpty()) {
                val shouldShowRationale = current.requested.any { permission ->
                    try {
                        activity.shouldShowRequestPermissionRationale(permission)
                    } catch (_: Exception) {
                        false
                    }
                }
                if (shouldShowRationale) denied.remove(current.id) else denied.add(current.id)
            }
            PermissionDeviceSupport.updatePermanentlyDenied(activity, denied)
            val updatedFacts = facts.copy(permanentlyDenied = denied.toSet())
            val row = PermissionDeviceSupport.permissionRow(activity, current.id, updatedFacts)
            current.result.success(linkedMapOf("item" to row))
        } catch (error: Exception) {
            current.result.error(
                "UNAVAILABLE",
                "读取权限结果失败：${error.message ?: error.javaClass.simpleName}",
                null,
            )
        }
        return true
    }

    /** 释放等待中的结果，避免引擎销毁时 Flutter 调用悬挂。 */
    fun dispose() {
        runOnMain {
            val current = pending ?: return@runOnMain
            pending = null
            try {
                current.result.error("CANCELLED", "权限请求已取消", null)
            } catch (_: Exception) {
                // 引擎销毁后结果回调可能已不可用。
            }
        }
    }

    private fun handleRequest(args: Map<String, Any?>, result: MethodChannel.Result) {
        val id = parseId(args, result) ?: return
        if (id !in PermissionManagement.PERMISSION_IDS) {
            result.error("UNKNOWN_PERMISSION", "未知权限 id：$id", null)
            return
        }
        val facts = PermissionDeviceSupport.facts(activity)
        val status = PermissionManagement.resolveStatus(
            sdkInt = facts.sdkInt,
            id = id,
            granted = facts.granted,
            notificationsEnabled = facts.notificationsEnabled,
            listenerEnabled = facts.listenerEnabled,
            permanentlyDenied = facts.permanentlyDenied,
        )
        if (status == PermissionManagement.STATUS_GRANTED) {
            val row = PermissionDeviceSupport.permissionRow(activity, id, facts)
            result.success(linkedMapOf("item" to row))
            return
        }
        val permissions = PermissionManagement.requestPermissions(facts.sdkInt, id)
        if (permissions.isEmpty() || status == PermissionManagement.STATUS_BLOCKED) {
            // 设置类权限（通知监听）或永久拒绝/通知关闭：跳到对应系统设置页。
            val intent = settingsIntentForStatus(id, status, facts)
            if (intent != null && startActivity(intent)) {
                val row = PermissionDeviceSupport.permissionRow(activity, id, facts)
                result.success(linkedMapOf("item" to row))
            } else {
                result.error("UNAVAILABLE", "无法打开系统设置", null)
            }
            return
        }
        if (pending != null) {
            result.error("BUSY", "已有权限请求尚未返回", null)
            return
        }
        val requested = permissions.toTypedArray()
        pending = PendingRequest(id, result, requested)
        try {
            activity.requestPermissions(requested, REQUEST_CODE)
        } catch (error: Exception) {
            pending = null
            result.error(
                "UNAVAILABLE",
                "无法发起权限请求：${error.message ?: error.javaClass.simpleName}",
                null,
            )
        }
    }

    private fun handleSettings(args: Map<String, Any?>, result: MethodChannel.Result) {
        val id = parseId(args, result) ?: return
        if (PermissionDeviceSupport.isExtraId(id)) {
            val intent = extraSettingsIntent(id)
            if (intent != null && startActivity(intent)) {
                result.success(linkedMapOf("opened" to true))
            } else {
                result.error("UNAVAILABLE", "无法打开系统设置", null)
            }
            return
        }
        if (id !in PermissionManagement.PERMISSION_IDS) {
            result.error("UNKNOWN_PERMISSION", "未知权限 id：$id", null)
            return
        }
        val facts = PermissionDeviceSupport.facts(activity)
        val status = PermissionManagement.resolveStatus(
            sdkInt = facts.sdkInt,
            id = id,
            granted = facts.granted,
            notificationsEnabled = facts.notificationsEnabled,
            listenerEnabled = facts.listenerEnabled,
            permanentlyDenied = facts.permanentlyDenied,
        )
        val canRequestAgain = status == PermissionManagement.STATUS_DENIED &&
            id !in facts.permanentlyDenied
        val route = PermissionManagement.settingsRoute(
            sdkInt = facts.sdkInt,
            id = id,
            status = status,
            canRequestAgain = canRequestAgain,
        )
        val action = route["action"] as? String
        if (action == PermissionManagement.ACTION_NONE) {
            result.success(linkedMapOf("opened" to false))
            return
        }
        val effectiveAction = when (action) {
            PermissionManagement.ACTION_APP_SETTINGS,
            PermissionManagement.ACTION_NOTIFICATION_SETTINGS,
            PermissionManagement.ACTION_LISTENER_SETTINGS -> action
            else -> if (id == PermissionManagement.ID_NOTIFICATIONS) {
                PermissionManagement.ACTION_NOTIFICATION_SETTINGS
            } else {
                PermissionManagement.ACTION_APP_SETTINGS
            }
        }
        val intent = settingsIntentForAction(effectiveAction)
        if (intent != null && startActivity(intent)) {
            result.success(linkedMapOf("opened" to true))
        } else {
            result.error("UNAVAILABLE", "无法打开系统设置", null)
        }
    }

    private fun settingsIntentForStatus(
        id: String,
        status: String,
        facts: PermissionFacts,
    ): Intent? {
        val canRequestAgain = status == PermissionManagement.STATUS_DENIED &&
            id !in facts.permanentlyDenied
        val route = PermissionManagement.settingsRoute(
            sdkInt = facts.sdkInt,
            id = id,
            status = status,
            canRequestAgain = canRequestAgain,
        )
        val action = when (route["action"] as? String) {
            PermissionManagement.ACTION_APP_SETTINGS -> PermissionManagement.ACTION_APP_SETTINGS
            PermissionManagement.ACTION_NOTIFICATION_SETTINGS -> PermissionManagement.ACTION_NOTIFICATION_SETTINGS
            PermissionManagement.ACTION_LISTENER_SETTINGS -> PermissionManagement.ACTION_LISTENER_SETTINGS
            else -> if (id == PermissionManagement.ID_NOTIFICATIONS) {
                PermissionManagement.ACTION_NOTIFICATION_SETTINGS
            } else {
                PermissionManagement.ACTION_APP_SETTINGS
            }
        }
        return settingsIntentForAction(action)
    }

    private fun settingsIntentForAction(action: String): Intent? = when (action) {
        PermissionManagement.ACTION_APP_SETTINGS ->
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}"),
            )
        PermissionManagement.ACTION_NOTIFICATION_SETTINGS ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        PermissionManagement.ACTION_LISTENER_SETTINGS ->
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        else -> null
    }

    private fun extraSettingsIntent(id: String): Intent? = when (id) {
        PermissionDeviceSupport.EXTRA_ID_ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        PermissionDeviceSupport.EXTRA_ID_OVERLAY ->
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}"),
            )
        PermissionDeviceSupport.EXTRA_ID_BATTERY ->
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        else -> null
    }

    private fun startActivity(intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    private fun parseId(args: Map<String, Any?>, result: MethodChannel.Result): String? {
        val raw = args["id"]
        if (raw !is String || raw.isBlank()) {
            result.error("BAD_ARGS", "权限 id 不能为空", null)
            return null
        }
        return raw
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            activity.runOnUiThread(block)
        }
    }

    companion object {
        /** 与 Activity 中其他功能的 requestCode 保持独立（例如通知权限 4712）。 */
        const val REQUEST_CODE: Int = 4731
        const val METHOD_REQUEST: String = "permissions.request"
        const val METHOD_SETTINGS: String = "permissions.settings"
    }
}
