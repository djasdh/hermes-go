package io.github.djasdh.hermes_go.offline.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G 组纯逻辑契约：Android API 26/32/33/34+ 的运行时权限请求、授权状态、
 * 拒绝后的系统设置路由与权限刷新。
 */
class PermissionStoragePermissionTest {
    private val externalStorage = "android.permission.READ_EXTERNAL_STORAGE"
    private val mediaImages = "android.permission.READ_MEDIA_IMAGES"
    private val mediaVideo = "android.permission.READ_MEDIA_VIDEO"
    private val mediaAudio = "android.permission.READ_MEDIA_AUDIO"
    private val visualSelected = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    private val contacts = "android.permission.READ_CONTACTS"
    private val calendar = "android.permission.READ_CALENDAR"
    private val postNotifications = "android.permission.POST_NOTIFICATIONS"

    private val permissionOrder = listOf(
        "images",
        "videos",
        "audio",
        "contacts",
        "calendar",
        "notifications",
        "listener",
    )

    @Test
    fun runtimePermissionRequestsFollowApi26To34Rules() {
        for (sdk in listOf(26, 32)) {
            assertEquals(listOf(externalStorage), PermissionStorageReflection.requestPermissions(sdk, "images"))
            assertEquals(listOf(externalStorage), PermissionStorageReflection.requestPermissions(sdk, "videos"))
            assertEquals(listOf(externalStorage), PermissionStorageReflection.requestPermissions(sdk, "audio"))
            assertEquals(listOf(contacts), PermissionStorageReflection.requestPermissions(sdk, "contacts"))
            assertEquals(listOf(calendar), PermissionStorageReflection.requestPermissions(sdk, "calendar"))
            assertEquals(emptyList<String>(), PermissionStorageReflection.requestPermissions(sdk, "notifications"))
            assertEquals(emptyList<String>(), PermissionStorageReflection.requestPermissions(sdk, "listener"))
        }

        assertEquals(listOf(mediaImages), PermissionStorageReflection.requestPermissions(33, "images"))
        assertEquals(listOf(mediaVideo), PermissionStorageReflection.requestPermissions(33, "videos"))
        assertEquals(listOf(mediaAudio), PermissionStorageReflection.requestPermissions(33, "audio"))
        assertEquals(listOf(postNotifications), PermissionStorageReflection.requestPermissions(33, "notifications"))
        assertEquals(emptyList<String>(), PermissionStorageReflection.requestPermissions(33, "listener"))

        for (sdk in listOf(34, 35, 36)) {
            assertEquals(
                listOf(mediaImages, visualSelected),
                PermissionStorageReflection.requestPermissions(sdk, "images"),
            )
            assertEquals(
                listOf(mediaVideo, visualSelected),
                PermissionStorageReflection.requestPermissions(sdk, "videos"),
            )
            assertEquals(listOf(mediaAudio), PermissionStorageReflection.requestPermissions(sdk, "audio"))
            assertEquals(listOf(contacts), PermissionStorageReflection.requestPermissions(sdk, "contacts"))
            assertEquals(listOf(calendar), PermissionStorageReflection.requestPermissions(sdk, "calendar"))
            assertEquals(
                listOf(postNotifications),
                PermissionStorageReflection.requestPermissions(sdk, "notifications"),
            )
            assertEquals(emptyList<String>(), PermissionStorageReflection.requestPermissions(sdk, "listener"))
        }
    }

    @Test
    fun invalidPermissionIdIsRejectedByRequestAndStatusResolution() {
        val badRequest = runCatching { PermissionStorageReflection.requestPermissions(34, "sms") }.exceptionOrNull()
        assertTrue("未知权限 id 应显式拒绝：$badRequest", badRequest is IllegalArgumentException)

        val badStatus = runCatching {
            PermissionStorageReflection.resolveStatus(
                sdkInt = 34,
                id = "sms",
                granted = emptySet(),
                notificationsEnabled = true,
                listenerEnabled = false,
            )
        }.exceptionOrNull()
        assertTrue("未知权限状态查询应显式拒绝：$badStatus", badStatus is IllegalArgumentException)
    }

    @Test
    fun statusesCoverLegacyMediaSplitMediaPartialAudioNotificationsAndListener() {
        val none = emptySet<String>()
        fun status(
            sdk: Int,
            id: String,
            granted: Set<String> = none,
            notificationsEnabled: Boolean = true,
            listenerEnabled: Boolean = false,
            permanentlyDenied: Set<String> = none,
        ): String = PermissionStorageReflection.resolveStatus(
            sdkInt = sdk,
            id = id,
            granted = granted,
            notificationsEnabled = notificationsEnabled,
            listenerEnabled = listenerEnabled,
            permanentlyDenied = permanentlyDenied,
        )

        // API 26/32：图片、视频、音频共享 READ_EXTERNAL_STORAGE。
        assertEquals("granted", status(26, "images", setOf(externalStorage)))
        assertEquals("granted", status(32, "videos", setOf(externalStorage)))
        assertEquals("granted", status(32, "audio", setOf(externalStorage)))
        assertEquals("denied", status(32, "images", none))
        assertEquals("denied", status(32, "audio", setOf(mediaImages, mediaAudio)))

        // API 33：图片与视频分权；部分照片权限在 33 尚不存在。
        assertEquals("granted", status(33, "images", setOf(mediaImages)))
        assertEquals("granted", status(33, "videos", setOf(mediaVideo)))
        assertEquals("denied", status(33, "images", setOf(mediaVideo)))
        assertEquals("denied", status(33, "images", setOf(visualSelected)))
        assertEquals("denied", status(33, "videos", setOf(mediaImages, visualSelected)))
        assertEquals("granted", status(33, "audio", setOf(mediaAudio)))
        assertEquals("denied", status(33, "audio", setOf(externalStorage)))

        // API 34+：完整授权优先，仅选中权限时为部分授权。
        assertEquals("granted", status(34, "images", setOf(mediaImages)))
        assertEquals("partial", status(34, "images", setOf(visualSelected)))
        assertEquals("partial", status(34, "videos", setOf(visualSelected)))
        assertEquals("partial", status(34, "images", setOf(mediaVideo, visualSelected)))
        assertEquals("granted", status(34, "images", setOf(mediaImages, visualSelected)))
        assertEquals("denied", status(34, "images", none))
        assertEquals("denied", status(34, "videos", setOf(mediaImages)))

        // 联系人/日历只认各自读取权限。
        assertEquals("granted", status(34, "contacts", setOf(contacts)))
        assertEquals("denied", status(34, "contacts", setOf(calendar)))
        assertEquals("granted", status(34, "calendar", setOf(calendar)))
        assertEquals("denied", status(34, "calendar", setOf(contacts)))

        // 通知：33+ 必须同时有运行时权限且应用通知开关打开；关闭开关为 blocked。
        assertEquals("granted", status(32, "notifications", none, notificationsEnabled = true))
        assertEquals("blocked", status(32, "notifications", none, notificationsEnabled = false))
        assertEquals("granted", status(33, "notifications", setOf(postNotifications), notificationsEnabled = true))
        assertEquals("denied", status(33, "notifications", none, notificationsEnabled = true))
        assertEquals("blocked", status(33, "notifications", setOf(postNotifications), notificationsEnabled = false))

        // 监听服务不靠运行时权限，只看系统“通知使用权”。
        assertEquals("granted", status(34, "listener", none, listenerEnabled = true))
        assertEquals("denied", status(34, "listener", none, listenerEnabled = false))

        // 永久拒绝后状态变为 blocked；已有授权/部分授权不被旧拒绝污染。
        assertEquals("blocked", status(34, "images", none, permanentlyDenied = setOf("images")))
        assertEquals("blocked", status(34, "audio", none, permanentlyDenied = setOf("audio")))
        assertEquals("granted", status(34, "audio", setOf(mediaAudio), permanentlyDenied = setOf("audio")))
        assertEquals("partial", status(34, "images", setOf(visualSelected), permanentlyDenied = setOf("images")))
    }

    @Test
    fun refreshStatusesRecalculatesAllSevenSourcesFromFreshFactsWithoutStaleCache() {
        val initial = PermissionStorageReflection.refreshStatuses(
            sdkInt = 34,
            granted = setOf(mediaImages, visualSelected, mediaAudio, contacts, calendar),
            notificationsEnabled = false,
            listenerEnabled = false,
            permanentlyDenied = setOf("notifications"),
        )

        assertEquals(permissionOrder, initial.keys.toList())
        assertEquals("granted", initial["images"])
        assertEquals("partial", initial["videos"])
        assertEquals("granted", initial["audio"])
        assertEquals("granted", initial["contacts"])
        assertEquals("granted", initial["calendar"])
        assertEquals("blocked", initial["notifications"])
        assertEquals("denied", initial["listener"])

        // 用户在系统里补权并打开通知开关后，刷新立即反映新事实。
        val refreshed = PermissionStorageReflection.refreshStatuses(
            sdkInt = 34,
            granted = setOf(
                mediaImages,
                mediaVideo,
                visualSelected,
                mediaAudio,
                contacts,
                calendar,
                postNotifications,
            ),
            notificationsEnabled = true,
            listenerEnabled = true,
            permanentlyDenied = emptySet(),
        )
        assertEquals(permissionOrder, refreshed.keys.toList())
        for (id in permissionOrder) {
            assertEquals("刷新后 $id 应为 granted", "granted", refreshed[id])
        }
        assertEquals("刷新不能修改调用方持有的旧快照", "granted", initial["images"])

        // 撤销授权与关闭通知开关、撤销监听后刷新结果回退，不保留旧 granted。
        val revoked = PermissionStorageReflection.refreshStatuses(
            sdkInt = 34,
            granted = setOf(visualSelected, externalStorage),
            notificationsEnabled = false,
            listenerEnabled = false,
            permanentlyDenied = setOf("audio", "contacts", "calendar"),
        )
        assertEquals("partial", revoked["images"])
        assertEquals("partial", revoked["videos"])
        assertEquals("blocked", revoked["audio"])
        assertEquals("blocked", revoked["contacts"])
        assertEquals("blocked", revoked["calendar"])
        assertEquals("blocked", revoked["notifications"])
        assertEquals("denied", revoked["listener"])
    }

    @Test
    fun postDenialRoutingChoosesRuntimeRequestOrSystemSettingsScreen() {
        fun route(
            sdk: Int,
            id: String,
            status: String,
            canRequestAgain: Boolean,
        ): Map<String, Any?> = PermissionStorageReflection.settingsRoute(sdk, id, status, canRequestAgain)

        val imageBlocked = route(34, "images", "blocked", false)
        assertEquals(
            setOf("action", "permissions", "settingsAction"),
            imageBlocked.keys,
        )
        assertEquals("app_settings", imageBlocked["action"])
        assertEquals(emptyList<String>(), imageBlocked["permissions"])
        assertEquals("android.settings.APPLICATION_DETAILS_SETTINGS", imageBlocked["settingsAction"])

        val imageRetry = route(34, "images", "denied", true)
        assertEquals("request", imageRetry["action"])
        assertEquals(listOf(mediaImages, visualSelected), imageRetry["permissions"])
        assertNull(imageRetry["settingsAction"])

        val legacyAudio = route(32, "audio", "denied", true)
        assertEquals("request", legacyAudio["action"])
        assertEquals(listOf(externalStorage), legacyAudio["permissions"])

        val notificationRetry = route(33, "notifications", "denied", true)
        assertEquals("request", notificationRetry["action"])
        assertEquals(listOf(postNotifications), notificationRetry["permissions"])

        val notificationBlocked = route(34, "notifications", "blocked", true)
        assertEquals("notification_settings", notificationBlocked["action"])
        assertEquals(emptyList<String>(), notificationBlocked["permissions"])
        assertEquals("android.settings.APP_NOTIFICATION_SETTINGS", notificationBlocked["settingsAction"])

        val listenerDenied = route(34, "listener", "denied", true)
        assertEquals("listener_settings", listenerDenied["action"])
        assertEquals(emptyList<String>(), listenerDenied["permissions"])
        assertEquals("android.settings.NOTIFICATION_LISTENER_SETTINGS", listenerDenied["settingsAction"])

        val contactsBlocked = route(34, "contacts", "denied", false)
        assertEquals("app_settings", contactsBlocked["action"])
        assertEquals("android.settings.APPLICATION_DETAILS_SETTINGS", contactsBlocked["settingsAction"])

        for (status in listOf("granted", "partial")) {
            val done = route(34, "images", status, false)
            assertEquals("none", done["action"])
            assertEquals(emptyList<String>(), done["permissions"])
            assertNull(done["settingsAction"])
        }

        val modelBlockedNotification = route(32, "notifications", "blocked", false)
        assertEquals("notification_settings", modelBlockedNotification["action"])
        assertFalse(modelBlockedNotification["action"] == "request")
    }
}
