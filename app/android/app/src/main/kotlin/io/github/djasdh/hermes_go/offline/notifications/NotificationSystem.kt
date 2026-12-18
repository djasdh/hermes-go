package io.github.djasdh.hermes_go.offline.notifications

import android.app.Notification as AndroidNotification
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * Android 通知监听系统接口的薄封装：权限判断、连接状态、活动通知读取与回调转换。
 *
 * 本对象不注册服务、不保存连接状态或历史记录；“是否已连接”必须由调用方根据
 * NotificationListenerService 的 onListenerConnected/onListenerDisconnected 回调提供。
 */
object NotificationSystem {

    /**
     * 判断本应用是否出现在系统“通知使用权”已授权列表中。
     *
     * 使用 AndroidX 官方推荐的已启用监听包集合，而不是把活动通知为空当作有权限。
     */
    fun hasAccess(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /** 无权限时抛出 [NotificationPermissionException]，让调用方能与“没有记录”区分。 */
    fun requireAccess(context: Context) {
        if (!hasAccess(context)) {
            throw NotificationPermissionException("未授予通知监听权限：${context.packageName}")
        }
    }

    /**
     * 连接状态直接透传调用方从系统事件得到的值。
     *
     * Android 没有公开的“当前监听服务是否已连接”同步查询，因此这里不缓存任何状态，
     * 调用方在 onListenerConnected 后传 true、onListenerDisconnected 后传 false。
     */
    fun isConnected(listenerConnected: Boolean): Boolean = listenerConnected

    /**
     * 读取当前活动通知并转换为契约数据。
     *
     * 只表示系统当前仍在通知栏中的通知，不能据此恢复已消失的完整历史。
     * 无监听权限时抛出 [NotificationPermissionException]。
     */
    fun getActiveNotifications(service: NotificationListenerService): List<NotificationData> {
        requireAccess(service)
        return try {
            service.activeNotifications.map { sbn -> toNotificationData(sbn, service) }
        } catch (e: SecurityException) {
            throw NotificationPermissionException("读取活动通知被系统拒绝：${e.message}")
        }
    }

    /** 将单个系统通知（StatusBarNotification）转换为可持久化的字段。 */
    fun toNotificationData(sbn: StatusBarNotification, context: Context? = null): NotificationData {
        val notification = sbn.notification
        val extras: Bundle? = notification.extras
        val textLines = extras?.getCharSequenceArray(AndroidNotification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString() }
            ?: emptyList()
        val flags = notification.flags
        return NotificationData(
            key = sbn.key,
            packageName = sbn.packageName,
            notificationId = sbn.id,
            postTime = sbn.postTime,
            appName = resolveAppName(context, sbn.packageName),
            tag = sbn.tag,
            channelId = notification.channelId,
            category = notification.category,
            groupKey = notification.group,
            title = extras?.getCharSequence(AndroidNotification.EXTRA_TITLE)?.toString(),
            text = extras?.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString(),
            bigText = extras?.getCharSequence(AndroidNotification.EXTRA_BIG_TEXT)?.toString(),
            subText = extras?.getCharSequence(AndroidNotification.EXTRA_SUB_TEXT)?.toString(),
            textLines = textLines,
            whenTime = notification.`when`.takeIf { it > 0L },
            ongoing = (flags and AndroidNotification.FLAG_ONGOING_EVENT) != 0,
            groupSummary = (flags and AndroidNotification.FLAG_GROUP_SUMMARY) != 0,
        )
    }

    /** 将 onNotificationPosted 的系统回调转换为 posted 事件。 */
    fun fromPosted(
        sbn: StatusBarNotification,
        timestamp: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): NotificationEvent {
        val data = toNotificationData(sbn, context)
        return NotificationEvents.posted(data, timestamp)
    }

    /**
     * 将 onNotificationRemoved 的系统回调转换为 removed 事件。
     *
     * 回调仍可能带有被移除的通知内容，转换后一并放入事件；removalReason 原样保留。
     */
    fun fromRemoved(
        sbn: StatusBarNotification,
        removalReason: Int? = null,
        timestamp: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): NotificationEvent {
        val data = toNotificationData(sbn, context)
        return NotificationEvents.removed(
            notificationKey = data.key,
            timestamp = timestamp,
            removalReason = removalReason,
            notification = data,
        )
    }

    /** 将 onListenerConnected 系统回调转换为 connected 事件。 */
    fun fromConnected(timestamp: Long = System.currentTimeMillis()): NotificationEvent =
        NotificationEvents.connected(timestamp)

    /** 将 onListenerDisconnected 系统回调转换为 disconnected 事件。 */
    fun fromDisconnected(timestamp: Long = System.currentTimeMillis()): NotificationEvent =
        NotificationEvents.disconnected(timestamp)

    @Suppress("DEPRECATION")
    private fun resolveAppName(context: Context?, packageName: String): String? {
        if (context == null) return null
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
