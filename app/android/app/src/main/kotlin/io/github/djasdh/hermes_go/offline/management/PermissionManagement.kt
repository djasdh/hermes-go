package io.github.djasdh.hermes_go.offline.management

/**
 * 离线来源权限的纯逻辑契约：运行时权限请求集合、状态判定、批量刷新与设置路由。
 *
 * 不读取 Android 系统状态，所有事实由调用方传入，便于在 API 26/32/33/34+ 组合下验证。
 */
object PermissionManagement {
    const val ID_IMAGES = "images"
    const val ID_VIDEOS = "videos"
    const val ID_AUDIO = "audio"
    const val ID_CONTACTS = "contacts"
    const val ID_CALENDAR = "calendar"
    const val ID_NOTIFICATIONS = "notifications"
    const val ID_LISTENER = "listener"

    val PERMISSION_IDS: List<String> = listOf(
        ID_IMAGES,
        ID_VIDEOS,
        ID_AUDIO,
        ID_CONTACTS,
        ID_CALENDAR,
        ID_NOTIFICATIONS,
        ID_LISTENER,
    )

    const val PERMISSION_READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val PERMISSION_READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val PERMISSION_READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val PERMISSION_READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
    const val PERMISSION_READ_MEDIA_VISUAL_USER_SELECTED =
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    const val PERMISSION_READ_CONTACTS = "android.permission.READ_CONTACTS"
    const val PERMISSION_READ_CALENDAR = "android.permission.READ_CALENDAR"
    const val PERMISSION_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    const val STATUS_GRANTED = "granted"
    const val STATUS_PARTIAL = "partial"
    const val STATUS_DENIED = "denied"
    const val STATUS_BLOCKED = "blocked"

    const val ACTION_NONE = "none"
    const val ACTION_REQUEST = "request"
    const val ACTION_APP_SETTINGS = "app_settings"
    const val ACTION_NOTIFICATION_SETTINGS = "notification_settings"
    const val ACTION_LISTENER_SETTINGS = "listener_settings"

    const val SETTINGS_APP_DETAILS = "android.settings.APPLICATION_DETAILS_SETTINGS"
    const val SETTINGS_APP_NOTIFICATIONS = "android.settings.APP_NOTIFICATION_SETTINGS"
    const val SETTINGS_NOTIFICATION_LISTENER = "android.settings.NOTIFICATION_LISTENER_SETTINGS"

    /** 指定 API 级别与来源 id 需要申请的运行时权限；系统设置类权限返回空列表。 */
    fun requestPermissions(sdkInt: Int, id: String): List<String> {
        requireKnownId(id)
        return when (id) {
            ID_IMAGES -> mediaPermissions(sdkInt, PERMISSION_READ_MEDIA_IMAGES)
            ID_VIDEOS -> mediaPermissions(sdkInt, PERMISSION_READ_MEDIA_VIDEO)
            ID_AUDIO -> if (sdkInt >= 33) listOf(PERMISSION_READ_MEDIA_AUDIO) else listOf(PERMISSION_READ_EXTERNAL_STORAGE)
            ID_CONTACTS -> listOf(PERMISSION_READ_CONTACTS)
            ID_CALENDAR -> listOf(PERMISSION_READ_CALENDAR)
            ID_NOTIFICATIONS -> if (sdkInt >= 33) listOf(PERMISSION_POST_NOTIFICATIONS) else emptyList()
            ID_LISTENER -> emptyList()
            else -> emptyList()
        }
    }

    private fun mediaPermissions(sdkInt: Int, fullPermission: String): List<String> = when {
        sdkInt >= 34 -> listOf(fullPermission, PERMISSION_READ_MEDIA_VISUAL_USER_SELECTED)
        sdkInt >= 33 -> listOf(fullPermission)
        else -> listOf(PERMISSION_READ_EXTERNAL_STORAGE)
    }

    /**
     * 根据真实授权与系统开关计算单个来源状态。
     *
     * 永久拒绝只在本来就是 denied 时转为 blocked；已有 granted/partial 不被旧拒绝污染。
     */
    fun resolveStatus(
        sdkInt: Int,
        id: String,
        granted: Set<String>,
        notificationsEnabled: Boolean,
        listenerEnabled: Boolean,
        permanentlyDenied: Set<String>,
    ): String {
        requireKnownId(id)
        val base = when (id) {
            ID_IMAGES -> mediaStatus(sdkInt, granted, PERMISSION_READ_MEDIA_IMAGES)
            ID_VIDEOS -> mediaStatus(sdkInt, granted, PERMISSION_READ_MEDIA_VIDEO)
            ID_AUDIO -> if (sdkInt >= 33) {
                if (PERMISSION_READ_MEDIA_AUDIO in granted) STATUS_GRANTED else STATUS_DENIED
            } else {
                if (PERMISSION_READ_EXTERNAL_STORAGE in granted) STATUS_GRANTED else STATUS_DENIED
            }
            ID_CONTACTS -> if (PERMISSION_READ_CONTACTS in granted) STATUS_GRANTED else STATUS_DENIED
            ID_CALENDAR -> if (PERMISSION_READ_CALENDAR in granted) STATUS_GRANTED else STATUS_DENIED
            ID_NOTIFICATIONS -> notificationStatus(sdkInt, granted, notificationsEnabled)
            ID_LISTENER -> if (listenerEnabled) STATUS_GRANTED else STATUS_DENIED
            else -> STATUS_DENIED
        }
        if (id == ID_LISTENER) return base
        if (base == STATUS_GRANTED || base == STATUS_PARTIAL) return base
        if (id in permanentlyDenied) return STATUS_BLOCKED
        return base
    }

    private fun mediaStatus(sdkInt: Int, granted: Set<String>, fullPermission: String): String = when {
        sdkInt >= 34 -> when {
            fullPermission in granted -> STATUS_GRANTED
            PERMISSION_READ_MEDIA_VISUAL_USER_SELECTED in granted -> STATUS_PARTIAL
            else -> STATUS_DENIED
        }
        sdkInt >= 33 -> if (fullPermission in granted) STATUS_GRANTED else STATUS_DENIED
        else -> if (PERMISSION_READ_EXTERNAL_STORAGE in granted) STATUS_GRANTED else STATUS_DENIED
    }

    private fun notificationStatus(
        sdkInt: Int,
        granted: Set<String>,
        notificationsEnabled: Boolean,
    ): String {
        if (!notificationsEnabled) return STATUS_BLOCKED
        if (sdkInt >= 33 && PERMISSION_POST_NOTIFICATIONS !in granted) return STATUS_DENIED
        return STATUS_GRANTED
    }

    /** 按固定顺序重新计算全部七项状态；不修改调用方传入的集合。 */
    fun refreshStatuses(
        sdkInt: Int,
        granted: Set<String>,
        notificationsEnabled: Boolean,
        listenerEnabled: Boolean,
        permanentlyDenied: Set<String>,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>(PERMISSION_IDS.size)
        for (id in PERMISSION_IDS) {
            result[id] = resolveStatus(
                sdkInt = sdkInt,
                id = id,
                granted = granted,
                notificationsEnabled = notificationsEnabled,
                listenerEnabled = listenerEnabled,
                permanentlyDenied = permanentlyDenied,
            )
        }
        return result
    }

    /**
     * 拒绝后的处理路由：
     * - granted/partial 不需要动作；
     * - 通知监听固定跳系统通知使用权；
     * - 可再次申请时发起运行时请求；
     * - 永久拒绝或通知被关闭时跳到对应系统设置页。
     */
    fun settingsRoute(
        sdkInt: Int,
        id: String,
        status: String,
        canRequestAgain: Boolean,
    ): Map<String, Any?> {
        requireKnownId(id)
        if (status == STATUS_GRANTED || status == STATUS_PARTIAL) {
            return route(ACTION_NONE, emptyList(), null)
        }
        if (id == ID_LISTENER) {
            return route(ACTION_LISTENER_SETTINGS, emptyList(), SETTINGS_NOTIFICATION_LISTENER)
        }
        if (id == ID_NOTIFICATIONS) {
            if (status == STATUS_BLOCKED || !canRequestAgain) {
                return route(ACTION_NOTIFICATION_SETTINGS, emptyList(), SETTINGS_APP_NOTIFICATIONS)
            }
            val permissions = requestPermissions(sdkInt, id)
            if (permissions.isNotEmpty()) {
                return route(ACTION_REQUEST, permissions, null)
            }
            return route(ACTION_NOTIFICATION_SETTINGS, emptyList(), SETTINGS_APP_NOTIFICATIONS)
        }
        if (status == STATUS_BLOCKED) {
            return route(ACTION_APP_SETTINGS, emptyList(), SETTINGS_APP_DETAILS)
        }
        if (canRequestAgain) {
            val permissions = requestPermissions(sdkInt, id)
            if (permissions.isNotEmpty()) {
                return route(ACTION_REQUEST, permissions, null)
            }
        }
        return route(ACTION_APP_SETTINGS, emptyList(), SETTINGS_APP_DETAILS)
    }

    private fun route(action: String, permissions: List<String>, settingsAction: String?): Map<String, Any?> =
        linkedMapOf(
            "action" to action,
            "permissions" to permissions,
            "settingsAction" to settingsAction,
        )

    private fun requireKnownId(id: String) {
        if (id !in PERMISSION_IDS) {
            throw IllegalArgumentException("未知权限 id：$id")
        }
    }
}
