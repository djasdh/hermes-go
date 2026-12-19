package io.github.djasdh.hermes_go.offline.management

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import io.github.djasdh.hermes_go.offline.actions.AndroidNotificationHistoryGateway
import io.github.djasdh.hermes_go.offline.actions.AnnotationStore
import io.github.djasdh.hermes_go.offline.actions.PhoneNotificationListener
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import io.github.djasdh.hermes_go.phone.a11y.PhoneA11yService
import java.io.File
import java.nio.file.Files

/**
 * 离线管理的只读查询与安全清理入口。
 *
 * `permissions.list` / `storage.stats` / `storage.clear` 都返回 Map；需要交互的
 * `permissions.request` / `permissions.settings` 由 [AccessRequests] 处理。
 * 所有状态均从系统与真实私有仓库即时读取，不缓存权限或存储结果。
 */
class DeviceAccess(private val context: Context) {
    private val appContext: Context
        get() = context.applicationContext ?: context

    fun call(method: String, args: Map<String, Any?>): Map<String, Any?> = when (method) {
        "permissions.list" -> permissionsList(appContext)
        "storage.stats" -> StorageDeviceSupport.stats(appContext)
        "storage.clear" -> StorageDeviceSupport.clear(appContext, args["category"])
        else -> throw IllegalArgumentException("未知离线管理方法：$method")
    }

    private fun permissionsList(context: Context): Map<String, Any?> {
        val facts = PermissionDeviceSupport.facts(context)
        val items = PermissionManagement.PERMISSION_IDS.map { id ->
            PermissionDeviceSupport.permissionRow(context, id, facts)
        }
        return linkedMapOf(
            "items" to items,
            "extras" to PermissionDeviceSupport.extraRows(context),
        )
    }
}

internal data class PermissionFacts(
    val sdkInt: Int,
    val granted: Set<String>,
    val notificationsEnabled: Boolean,
    val listenerEnabled: Boolean,
    val permanentlyDenied: Set<String>,
)

internal object PermissionDeviceSupport {
    private const val PREFS_NAME = "hermes_offline_permissions"
    private const val KEY_PERMANENTLY_DENIED = "permanently_denied"

    const val EXTRA_ID_ACCESSIBILITY = "accessibility"
    const val EXTRA_ID_OVERLAY = "overlay"
    const val EXTRA_ID_BATTERY = "battery"

    private val PERMISSION_NAMES: Map<String, String> = linkedMapOf(
        PermissionManagement.ID_IMAGES to "图片",
        PermissionManagement.ID_VIDEOS to "视频",
        PermissionManagement.ID_AUDIO to "音频",
        PermissionManagement.ID_CONTACTS to "联系人",
        PermissionManagement.ID_CALENDAR to "日历",
        PermissionManagement.ID_NOTIFICATIONS to "通知",
        PermissionManagement.ID_LISTENER to "通知监听",
    )

    private val EXTRA_IDS: List<String> = listOf(
        EXTRA_ID_ACCESSIBILITY,
        EXTRA_ID_OVERLAY,
        EXTRA_ID_BATTERY,
    )

    private val TRACKED_PERMISSIONS: List<String> = listOf(
        PermissionManagement.PERMISSION_READ_EXTERNAL_STORAGE,
        PermissionManagement.PERMISSION_READ_MEDIA_IMAGES,
        PermissionManagement.PERMISSION_READ_MEDIA_VIDEO,
        PermissionManagement.PERMISSION_READ_MEDIA_AUDIO,
        PermissionManagement.PERMISSION_READ_MEDIA_VISUAL_USER_SELECTED,
        PermissionManagement.PERMISSION_READ_CONTACTS,
        PermissionManagement.PERMISSION_READ_CALENDAR,
        PermissionManagement.PERMISSION_POST_NOTIFICATIONS,
    )

    fun facts(context: Context): PermissionFacts {
        val app = context.applicationContext ?: context
        val granted = HashSet<String>()
        for (permission in TRACKED_PERMISSIONS) {
            val state = try {
                app.checkSelfPermission(permission)
            } catch (_: Exception) {
                PackageManager.PERMISSION_DENIED
            }
            if (state == PackageManager.PERMISSION_GRANTED) granted += permission
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val notificationsEnabled = try {
            manager?.areNotificationsEnabled() ?: true
        } catch (_: Exception) {
            true
        }
        val listenerEnabled = listenerEnabled(app, manager)
        return PermissionFacts(
            sdkInt = Build.VERSION.SDK_INT,
            granted = granted,
            notificationsEnabled = notificationsEnabled,
            listenerEnabled = listenerEnabled,
            permanentlyDenied = permanentlyDenied(app),
        )
    }

    private fun listenerEnabled(context: Context, manager: NotificationManager?): Boolean {
        val component = ComponentName(context, PhoneNotificationListener::class.java)
        return try {
            if (Build.VERSION.SDK_INT >= 27) {
                manager?.isNotificationListenerAccessGranted(component) == true
            } else {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners",
                ) ?: return false
                val full = component.flattenToString()
                val short = component.flattenToShortString()
                enabled.split(':').any { raw ->
                    val entry = raw.trim()
                    entry.isNotEmpty() &&
                        (entry == full || entry == short || ComponentName.unflattenFromString(entry) == component)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun permanentlyDenied(context: Context): Set<String> {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getStringSet(KEY_PERMANENTLY_DENIED, emptySet()) ?: emptySet()
        return stored.filterTo(LinkedHashSet()) { it in PermissionManagement.PERMISSION_IDS }
    }

    @Synchronized
    fun updatePermanentlyDenied(context: Context, ids: Set<String>) {
        val app = context.applicationContext ?: context
        val sanitized = ids.filterTo(LinkedHashSet()) { it in PermissionManagement.PERMISSION_IDS }
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_PERMANENTLY_DENIED, sanitized)
            .apply()
    }

    fun isExtraId(id: String): Boolean = id in EXTRA_IDS

    fun permissionRow(
        context: Context,
        id: String,
        facts: PermissionFacts = facts(context),
    ): Map<String, Any?> {
        val status = PermissionManagement.resolveStatus(
            sdkInt = facts.sdkInt,
            id = id,
            granted = facts.granted,
            notificationsEnabled = facts.notificationsEnabled,
            listenerEnabled = facts.listenerEnabled,
            permanentlyDenied = facts.permanentlyDenied,
        )
        val state = systemState(facts, id)
        val runtimePermissions = PermissionManagement.requestPermissions(facts.sdkInt, id)
        val requestable = runtimePermissions.isNotEmpty() &&
            status != PermissionManagement.STATUS_GRANTED &&
            status != PermissionManagement.STATUS_BLOCKED
        return linkedMapOf(
            "id" to id,
            "name" to (PERMISSION_NAMES[id] ?: id),
            "status" to status,
            "state" to state,
            "granted" to (state != PermissionManagement.STATUS_DENIED),
            "requestable" to requestable,
        )
    }

    /** 设备验收要求 state 只反映系统运行时授权（granted/partial/denied）。 */
    private fun systemState(facts: PermissionFacts, id: String): String = when (id) {
        PermissionManagement.ID_IMAGES ->
            mediaSystemState(facts, PermissionManagement.PERMISSION_READ_MEDIA_IMAGES)
        PermissionManagement.ID_VIDEOS ->
            mediaSystemState(facts, PermissionManagement.PERMISSION_READ_MEDIA_VIDEO)
        PermissionManagement.ID_AUDIO -> when {
            facts.sdkInt >= 33 ->
                if (PermissionManagement.PERMISSION_READ_MEDIA_AUDIO in facts.granted) "granted" else "denied"
            else -> if (PermissionManagement.PERMISSION_READ_EXTERNAL_STORAGE in facts.granted) "granted" else "denied"
        }
        PermissionManagement.ID_CONTACTS ->
            if (PermissionManagement.PERMISSION_READ_CONTACTS in facts.granted) "granted" else "denied"
        PermissionManagement.ID_CALENDAR ->
            if (PermissionManagement.PERMISSION_READ_CALENDAR in facts.granted) "granted" else "denied"
        PermissionManagement.ID_NOTIFICATIONS -> when {
            facts.sdkInt >= 33 ->
                if (PermissionManagement.PERMISSION_POST_NOTIFICATIONS in facts.granted) "granted" else "denied"
            else -> "granted"
        }
        PermissionManagement.ID_LISTENER -> if (facts.listenerEnabled) "granted" else "denied"
        else -> "denied"
    }

    private fun mediaSystemState(facts: PermissionFacts, fullPermission: String): String = when {
        facts.sdkInt >= 34 -> when {
            fullPermission in facts.granted -> "granted"
            PermissionManagement.PERMISSION_READ_MEDIA_VISUAL_USER_SELECTED in facts.granted -> "partial"
            else -> "denied"
        }
        facts.sdkInt >= 33 -> if (fullPermission in facts.granted) "granted" else "denied"
        else -> if (PermissionManagement.PERMISSION_READ_EXTERNAL_STORAGE in facts.granted) "granted" else "denied"
    }

    fun extraRows(context: Context): List<Map<String, Any?>> {
        val app = context.applicationContext ?: context
        val accessibility = try {
            PhoneA11yService.isEnabled(app)
        } catch (_: Exception) {
            false
        }
        val overlay = try {
            Settings.canDrawOverlays(app)
        } catch (_: Exception) {
            false
        }
        val battery = try {
            app.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(app.packageName) == true
        } catch (_: Exception) {
            false
        }
        return listOf(
            extraRow(
                EXTRA_ID_ACCESSIBILITY,
                "无障碍",
                accessibility,
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
            ),
            extraRow(
                EXTRA_ID_OVERLAY,
                "悬浮窗",
                overlay,
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            ),
            extraRow(
                EXTRA_ID_BATTERY,
                "电池优化",
                battery,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            ),
        )
    }

    private fun extraRow(
        id: String,
        name: String,
        enabled: Boolean,
        settingsAction: String,
    ): Map<String, Any?> {
        val state = if (enabled) "granted" else "denied"
        return linkedMapOf(
            "id" to id,
            "name" to name,
            "status" to state,
            "state" to state,
            "granted" to enabled,
            "requestable" to false,
            "settingsAction" to settingsAction,
        )
    }
}

internal object StorageDeviceSupport {
    private val LOCK = Any()

    private const val VECTOR_DATABASE_FILE = "phone-vectors.db"
    private const val NOTIFICATION_DATABASE_FILE = "phone-notifications.db"
    private const val SEARCH_INDEX_FILE = "phone-search-index.json"
    private const val ANNOTATIONS_FILE = "annotations.json"
    private const val ANNOTATION_SOURCE_TYPE = "annotation"
    private const val NOTIFICATION_SOURCE_TYPE = "notification"

    private val SQLITE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")

    private val VECTOR_DATABASE_FILES: Set<String> =
        SQLITE_SUFFIXES.mapTo(HashSet()) { "$VECTOR_DATABASE_FILE$it" }

    private val NOTIFICATION_DATABASE_FILES: Set<String> =
        SQLITE_SUFFIXES.mapTo(HashSet()) { "$NOTIFICATION_DATABASE_FILE$it" }

    private val SEARCH_INDEX_FILES: Set<String> = setOf(SEARCH_INDEX_FILE, "$SEARCH_INDEX_FILE.tmp")
    private val ANNOTATION_FILES: Set<String> = setOf(ANNOTATIONS_FILE, "$ANNOTATIONS_FILE.tmp")

    private val CATEGORY_NAMES: Map<String, String> = linkedMapOf(
        StorageManagement.CATEGORY_MODELS to "模型文件",
        StorageManagement.CATEGORY_VECTORS to "向量索引",
        StorageManagement.CATEGORY_NOTIFICATIONS to "通知历史",
        StorageManagement.CATEGORY_ANNOTATIONS to "图像标注",
        StorageManagement.CATEGORY_CACHE to "临时缓存",
    )

    /** 这些目录属于其他子系统（例如运行时 PRoot 暂存），不是离线受管缓存。 */
    private val UNMANAGED_CACHE_TOP_LEVEL: Set<String> = setOf(
        "hermes-proot",
    )

    fun stats(context: Context): Map<String, Any?> = synchronized(LOCK) {
        statsFromEntries(scan(context.applicationContext ?: context))
    }

    fun clear(context: Context, rawCategory: Any?): Map<String, Any?> = synchronized(LOCK) {
        val category = rawCategory as? String
            ?: throw IllegalArgumentException("BAD_ARGS: category 必填")
        if (category !in StorageManagement.categoryIds()) {
            throw IllegalArgumentException("UNKNOWN_CATEGORY: $category")
        }
        if (!StorageManagement.isClearable(category)) {
            throw IllegalArgumentException("NOT_CLEARABLE: $category")
        }
        val app = context.applicationContext ?: context
        when (category) {
            StorageManagement.CATEGORY_NOTIFICATIONS -> clearNotifications(app)
            StorageManagement.CATEGORY_ANNOTATIONS -> clearAnnotations(app)
            StorageManagement.CATEGORY_CACHE -> clearCache(app)
        }
        statsFromEntries(scan(app))
    }

    private fun statsFromEntries(entries: List<Map<String, Any?>>): Map<String, Any?> {
        val pure = StorageManagement.stats(entries)
        val rawItems = pure["items"] as? List<*> ?: emptyList<Any?>()
        val bytesById = LinkedHashMap<String, Long>()
        for (raw in rawItems) {
            val item = raw as? Map<*, *> ?: continue
            val id = item["id"] as? String ?: continue
            val bytes = (item["bytes"] as? Number)?.toLong() ?: 0L
            bytesById[id] = bytes.coerceAtLeast(0L)
        }
        val items = StorageManagement.categoryIds().map { id ->
            linkedMapOf<String, Any?>(
                "id" to id,
                "name" to (CATEGORY_NAMES[id] ?: id),
                "bytes" to bytesById[id].orZero(),
                "clearable" to StorageManagement.isClearable(id),
            )
        }
        var searchIndexBytes = 0L
        for (entry in entries) {
            val path = entry["path"] as? String ?: continue
            if (path == "databases/$SEARCH_INDEX_FILE" || path == "databases/$SEARCH_INDEX_FILE.tmp") {
                searchIndexBytes += ((entry["bytes"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            }
        }
        val modelBytes = bytesById[StorageManagement.CATEGORY_MODELS].orZero()
        val vectorsTotal = bytesById[StorageManagement.CATEGORY_VECTORS].orZero()
        val notificationsBytes = bytesById[StorageManagement.CATEGORY_NOTIFICATIONS].orZero()
        val annotationsBytes = bytesById[StorageManagement.CATEGORY_ANNOTATIONS].orZero()
        val cacheBytes = bytesById[StorageManagement.CATEGORY_CACHE].orZero()
        val vectorBytes = (vectorsTotal - searchIndexBytes).coerceAtLeast(0L)
        val indexBytes = searchIndexBytes + notificationsBytes + annotationsBytes
        val totalBytes = bytesById.values.sum().coerceAtLeast(0L)
        return linkedMapOf(
            "items" to items,
            "totalBytes" to totalBytes,
            "index_bytes" to indexBytes,
            "vector_bytes" to vectorBytes,
            "model_bytes" to modelBytes,
            "cache_bytes" to cacheBytes,
            "total_bytes" to totalBytes,
        )
    }

    private fun walkFiles(
        root: File,
        prefix: String,
        out: MutableList<Map<String, Any?>>,
        skipTopLevel: Set<String> = emptySet(),
    ) {
        val rootCanonical = try {
            root.canonicalFile
        } catch (_: Exception) {
            return
        }
        if (!rootCanonical.isDirectory) return
        val rootPrefix = rootCanonical.path + File.separator

        fun walk(dir: File, relative: String, top: Boolean) {
            val children = try {
                dir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: return
            for (child in children) {
                if (isSymbolicLink(child)) continue
                val canonical = try {
                    child.canonicalFile
                } catch (_: Exception) {
                    continue
                }
                if (canonical != rootCanonical && !canonical.path.startsWith(rootPrefix)) continue
                if (top && canonical.name in skipTopLevel) continue
                val childRelative = if (relative.isEmpty()) canonical.name else "$relative/${canonical.name}"
                if (canonical.isDirectory) {
                    walk(canonical, childRelative, top = false)
                } else if (canonical.isFile) {
                    val path = "$prefix/$childRelative"
                    if (StorageManagement.classify(path) == null) continue
                    out += linkedMapOf<String, Any?>(
                        "path" to path,
                        "bytes" to canonical.length().coerceAtLeast(0L),
                    )
                }
            }
        }

        walk(rootCanonical, "", top = true)
    }

    private fun scan(context: Context): List<Map<String, Any?>> {
        val entries = ArrayList<Map<String, Any?>>()
        val filesDir = context.filesDir
        walkFiles(File(filesDir, "models"), "files/models", entries)

        val offlineDir = File(filesDir, "offline")
        for (name in ANNOTATION_FILES) {
            val file = File(offlineDir, name)
            if (isRegularFile(file)) {
                entries += linkedMapOf<String, Any?>(
                    "path" to "files/offline/$name",
                    "bytes" to file.length().coerceAtLeast(0L),
                )
            }
        }

        val databasesDir = databaseDirectory(context)
        for (name in VECTOR_DATABASE_FILES + SEARCH_INDEX_FILES + NOTIFICATION_DATABASE_FILES) {
            val file = File(databasesDir, name)
            if (isRegularFile(file)) {
                entries += linkedMapOf<String, Any?>(
                    "path" to "databases/$name",
                    "bytes" to file.length().coerceAtLeast(0L),
                )
            }
        }

        walkFiles(
            root = context.cacheDir,
            prefix = "cache",
            out = entries,
            skipTopLevel = UNMANAGED_CACHE_TOP_LEVEL,
        )
        return entries
    }

    private fun clearNotifications(context: Context) {
        val databaseFile = context.getDatabasePath(NOTIFICATION_DATABASE_FILE)
        if (databaseFile.exists() && databaseFile.isFile) {
            // 通过生产网关/NotificationHistoryStore 清空记录，避免在线删除数据库文件。
            AndroidNotificationHistoryGateway(context)
                .deleteMatching(filter = null, cutoffTime = null, deleteAll = true)
        }
        clearVectorsBySourceType(context, NOTIFICATION_SOURCE_TYPE)
    }

    private fun clearAnnotations(context: Context) {
        val file = File(File(context.filesDir, "offline"), ANNOTATIONS_FILE)
        if (file.exists() && file.isFile) {
            AnnotationStore(file).transaction { records ->
                records.clear()
            }
        }
        val tmp = File(file.parentFile, "$ANNOTATIONS_FILE.tmp")
        if (tmp.exists() && tmp.isFile) {
            try {
                tmp.delete()
            } catch (_: Exception) {
                // 临时文件删除失败不影响已经清空的标注存储。
            }
        }
        clearVectorsBySourceType(context, ANNOTATION_SOURCE_TYPE)
    }

    private fun clearVectorsBySourceType(context: Context, sourceType: String) {
        val databaseFile = context.getDatabasePath(VECTOR_DATABASE_FILE)
        if (!databaseFile.exists() || !databaseFile.isFile) return
        // 只按来源类型定向删除关联向量；自定义集合（custom|*）与其他来源不受影响。
        VectorStore(databaseFile).deleteByFilter(VectorFilter(sourceTypes = listOf(sourceType)))
    }

    private fun clearCache(context: Context) {
        val cacheDir = context.cacheDir
        val entries = ArrayList<Map<String, Any?>>()
        walkFiles(
            root = cacheDir,
            prefix = "cache",
            out = entries,
            skipTopLevel = UNMANAGED_CACHE_TOP_LEVEL,
        )
        val plan = StorageManagement.planClear(StorageManagement.CATEGORY_CACHE, entries)
        val paths = plan["paths"] as? List<*> ?: emptyList<Any?>()
        val rootCanonical = try {
            cacheDir.canonicalFile
        } catch (_: Exception) {
            return
        }
        val rootPrefix = rootCanonical.path + File.separator
        for (raw in paths) {
            val relative = raw as? String ?: continue
            if (!relative.startsWith("cache/")) continue
            if (StorageManagement.classify(relative) != StorageManagement.CATEGORY_CACHE) continue
            val candidate = File(rootCanonical, relative.removePrefix("cache/"))
            if (isSymbolicLink(candidate)) continue
            val canonical = try {
                candidate.canonicalFile
            } catch (_: Exception) {
                continue
            }
            if (!canonical.path.startsWith(rootPrefix)) continue
            if (!canonical.isFile) continue
            try {
                canonical.delete()
            } catch (_: Exception) {
                // 单个缓存文件失败不阻断其余受管缓存清理。
            }
        }
        pruneEmptyDirectories(rootCanonical, rootCanonical)
    }

    private fun pruneEmptyDirectories(directory: File, root: File) {
        val children = try {
            directory.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: return
        val rootPrefix = root.path + File.separator
        for (child in children) {
            if (isSymbolicLink(child)) continue
            val canonical = try {
                child.canonicalFile
            } catch (_: Exception) {
                continue
            }
            if (!canonical.path.startsWith(rootPrefix) || !canonical.isDirectory) continue
            if (directory == root && canonical.name in UNMANAGED_CACHE_TOP_LEVEL) continue
            pruneEmptyDirectories(canonical, root)
            val remaining = try {
                canonical.listFiles()
            } catch (_: SecurityException) {
                null
            }
            if (remaining != null && remaining.isEmpty()) {
                try {
                    canonical.delete()
                } catch (_: Exception) {
                    // 保持空目录不影响清理结果。
                }
            }
        }
    }

    private fun databaseDirectory(context: Context): File =
        context.getDatabasePath(VECTOR_DATABASE_FILE).absoluteFile.parentFile
            ?: File(context.filesDir, "databases")

    private fun isRegularFile(file: File): Boolean = try {
        !isSymbolicLink(file) && file.isFile
    } catch (_: Exception) {
        false
    }

    private fun isSymbolicLink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Exception) {
        false
    }

    private fun Long?.orZero(): Long = this?.coerceAtLeast(0L) ?: 0L
}
