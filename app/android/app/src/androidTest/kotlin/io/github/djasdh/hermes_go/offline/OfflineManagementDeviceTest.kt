package io.github.djasdh.hermes_go.offline

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * CH41–CH52 独立设备黑盒探针。
 *
 * 只通过反射调用未来实现
 * `io.github.djasdh.hermes_go.offline.OfflineManagement(context: Context)
 *  .call(method: String, args: Map<String, Any?>): Map<String, Any?>`。
 * 本文件不包含生产实现，也不伪造任何结果；缺少生产类时测试必须 RED。
 * 仅在隔离模拟器运行（宿主运行器与探针双重校验），禁止触碰真机。
 */
@Suppress("DEPRECATION")
class OfflineManagementDeviceTest : InstrumentationTestCase() {
    private val targetContext: Context get() = instrumentation.targetContext

    private val runToken: String by lazy {
        argument("offline_token")?.takeIf { it.isNotBlank() }
            ?: java.util.UUID.randomUUID().toString().replace("-", "").take(12)
    }
    private val cleanupRequested: Boolean
        get() = argument("offline_cleanup") in setOf("1", "true", "yes")

    private fun argument(key: String): String? {
        val bundle = try {
            instrumentation.javaClass.getMethod("getArguments").invoke(instrumentation) as? Bundle
        } catch (_: Exception) {
            null
        }
        return bundle?.getString(key)
    }

    private fun rootDir(): File =
        File(targetContext.filesDir, "offline-acceptance/$runToken").apply { mkdirs() }

    private fun assertEmulatorOnly() {
        val fingerprint = Build.FINGERPRINT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val product = Build.PRODUCT.lowercase()
        val model = Build.MODEL.lowercase()
        val emulator = hardware.contains("ranchu") ||
            hardware.contains("goldfish") ||
            fingerprint.contains("generic") ||
            product.startsWith("sdk") ||
            product.contains("sdk_gphone") ||
            model.contains("emulator") ||
            model.startsWith("sdk_gphone")
        assertTrue(
            "仅允许在明确指定的隔离模拟器运行，拒绝真机：fingerprint=$fingerprint hardware=$hardware product=$product model=$model",
            emulator,
        )
    }

    private fun isolatedContext(root: File): Context {
        val files = File(root, "files").apply { mkdirs() }
        val cache = File(root, "cache").apply { mkdirs() }
        val noBackup = File(root, "no_backup").apply { mkdirs() }
        val databases = File(root, "databases").apply { mkdirs() }
        val base = targetContext
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
            override fun getNoBackupFilesDir(): File = noBackup
            override fun getDatabasePath(name: String): File =
                File(databases, name).also { it.parentFile?.mkdirs() }
            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun deleteDatabase(name: String): Boolean =
                SQLiteDatabase.deleteDatabase(getDatabasePath(name))
        }
    }

    private fun newManager(root: File): Any {
        val clazz = try {
            Class.forName("io.github.djasdh.hermes_go.offline.OfflineManagement")
        } catch (e: ClassNotFoundException) {
            throw AssertionError(
                "RED: 缺少生产类 io.github.djasdh.hermes_go.offline.OfflineManagement（尚未实现）",
                e,
            )
        }
        val constructor = try {
            clazz.getConstructor(Context::class.java)
        } catch (e: NoSuchMethodException) {
            throw AssertionError("OfflineManagement 缺少构造器 (Context)", e)
        }
        return try {
            constructor.newInstance(isolatedContext(root))
        } catch (e: InvocationTargetException) {
            throw AssertionError("OfflineManagement 构造失败", e.targetException)
        } catch (e: ReflectiveOperationException) {
            throw AssertionError("OfflineManagement 构造失败", e)
        }
    }

    private fun call(
        manager: Any,
        method: String,
        args: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> {
        val callable = try {
            manager.javaClass.getMethod("call", String::class.java, Map::class.java)
        } catch (e: NoSuchMethodException) {
            throw AssertionError("OfflineManagement 缺少 call(String, Map) 方法", e)
        }
        val result = try {
            callable.invoke(manager, method, args)
        } catch (e: InvocationTargetException) {
            throw AssertionError("$method 抛出异常：${e.targetException}", e.targetException)
        } catch (e: ReflectiveOperationException) {
            throw AssertionError("$method 反射调用失败", e)
        }
        @Suppress("UNCHECKED_CAST")
        return result as? Map<String, Any?>
            ?: throw AssertionError("$method 必须返回 Map<String, Any?>，实际 ${result?.javaClass?.name}")
    }

    @Suppress("UNCHECKED_CAST")
    private fun rowMap(value: Any?, where: String): Map<String, Any?> =
        value as? Map<String, Any?> ?: throw AssertionError("$where 必须是 Map，实际 $value")

    private fun listMaps(value: Any?, where: String): List<Map<String, Any?>> {
        val list = value as? List<*> ?: throw AssertionError("$where 必须是 List，实际 $value")
        return list.mapIndexed { index, item -> rowMap(item, "$where[$index]") }
    }

    private fun requireString(row: Map<String, Any?>, key: String, where: String): String =
        row[key] as? String
            ?: throw AssertionError("$where 缺少字符串字段 $key：$row")

    private fun requireBool(row: Map<String, Any?>, key: String, where: String): Boolean =
        row[key] as? Boolean
            ?: throw AssertionError("$where 缺少布尔字段 $key：$row")

    private fun requireLong(row: Map<String, Any?>, key: String, where: String): Long {
        val value = row[key] as? Number
            ?: throw AssertionError("$where 缺少整数字段 $key：$row")
        val result = value.toLong()
        if (value is Double || value is Float) {
            assertTrue("$where.$key 必须是整数，实际 $value", value.toDouble() == result.toDouble())
        }
        return result
    }

    private fun modelsMap(manager: Any): Map<String, Map<String, Any?>> {
        val result = call(manager, "models.list")
        val rows = listMaps(
            result["items"] ?: throw AssertionError("models.list 缺少 items：$result"),
            "models.list.items",
        )
        val ids = rows.mapIndexed { i, row -> requireString(row, "id", "models.list.items[$i]") }
        assertEquals("models.list items 必须为 embedding/vision", MODEL_IDS, ids)
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        for (row in rows) {
            val id = row["id"] as String
            val label = "models.list[$id]"
            val available = requireBool(row, "available", label)
            val state = requireString(row, "state", label)
            assertTrue("$label.state 非法：$state", state in MODEL_STATES)
            assertEquals("$label.available 与 state 不一致", state == "ready", available)
            assertTrue("$label.size_bytes 不能为负", requireLong(row, "size_bytes", label) >= 0)
            byId[id] = row
        }
        return byId
    }

    private fun permissionsMap(manager: Any): Map<String, Map<String, Any?>> {
        val result = call(manager, "permissions.list")
        val rows = listMaps(
            result["items"] ?: throw AssertionError("permissions.list 缺少 items：$result"),
            "permissions.list.items",
        )
        val ids = rows.mapIndexed { i, row ->
            requireString(row, "id", "permissions.list.items[$i]")
        }
        assertEquals("permissions.list items id 不符", PERMISSION_IDS, ids)
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        for (row in rows) {
            val id = row["id"] as String
            val label = "permissions.list[$id]"
            val state = requireString(row, "state", label)
            assertTrue("$label.state 非法：$state", state in PERMISSION_STATES)
            val granted = requireBool(row, "granted", label)
            assertEquals("$label.granted 与 state 不一致", state != "denied", granted)
            byId[id] = row
        }
        return byId
    }

    private fun validateStatus(
        status: Map<String, Any?>,
        where: String,
    ): Map<String, Map<String, Any?>> {
        val state = requireString(status, "state", where)
        assertTrue("$where.state 非法：$state", state in INDEX_STATES)
        val paused = requireBool(status, "paused", where)
        val pendingModel = requireBool(status, "pending_model", where)
        requireBool(status, "running", where)
        if (paused) assertEquals("$where paused=true 时 state 必须为 paused", "paused", state)
        if (state == "paused") assertTrue("$where state=paused 时 paused 必须为 true", paused)
        if (state == "waiting_model") {
            assertTrue("$where state=waiting_model 时 pending_model 必须为 true", pendingModel)
        }
        if (state == "running") assertTrue("$where running 时 paused 必须为 false", !paused)

        val sourceRows = listMaps(
            status["sources"] ?: throw AssertionError("$where 缺少 sources：$status"),
            "$where.sources",
        )
        val ids = sourceRows.mapIndexed { i, row ->
            requireString(row, "id", "$where.sources[$i]")
        }
        assertEquals("$where.sources 行 id 顺序不符", SOURCE_IDS, ids)
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        for (row in sourceRows) {
            val id = row["id"] as String
            val label = "$where.sources[$id]"
            requireBool(row, "enabled", label)
            val rowState = requireString(row, "state", label)
            assertTrue("$label.state 非法：$rowState", rowState in SOURCE_STATES)
            val permission = requireString(row, "permission", label)
            assertTrue("$label.permission 非法：$permission", permission in PERMISSION_STATES)
            for (key in listOf("total", "indexed", "pending", "failed")) {
                val value = requireLong(row, key, label)
                assertTrue("$label.$key 不能为负：$value", value >= 0)
            }
            val total = requireLong(row, "total", label)
            val indexed = requireLong(row, "indexed", label)
            assertTrue("$label.indexed($indexed) 不能超过 total($total)", indexed <= total)
            byId[id] = row
        }
        return byId
    }

    private fun awaitStatus(
        manager: Any,
        timeoutMs: Long,
        description: String,
        predicate: (Map<String, Any?>, Map<String, Map<String, Any?>>) -> Boolean,
    ): Map<String, Any?> {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: Map<String, Any?> = emptyMap()
        while (true) {
            last = call(manager, "index.status")
            val rows = validateStatus(last, "index.status")
            if (predicate(last, rows)) return last
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("等待 $description 超时（${timeoutMs}ms），最后状态：$last")
            }
            Thread.sleep(200)
        }
    }

    private fun systemPermissionState(id: String): String {
        val ctx = targetContext
        fun granted(permission: String): Boolean =
            ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        return when (id) {
            "images" -> mediaPermissionState(Manifest.permission.READ_MEDIA_IMAGES)
            "videos" -> mediaPermissionState(Manifest.permission.READ_MEDIA_VIDEO)
            "audio" -> if (Build.VERSION.SDK_INT >= 33) {
                if (granted(Manifest.permission.READ_MEDIA_AUDIO)) "granted" else "denied"
            } else {
                if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) "granted" else "denied"
            }
            "contacts" -> if (granted(Manifest.permission.READ_CONTACTS)) "granted" else "denied"
            "calendar" -> if (granted(Manifest.permission.READ_CALENDAR)) "granted" else "denied"
            "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
                if (granted(Manifest.permission.POST_NOTIFICATIONS)) "granted" else "denied"
            } else {
                "granted"
            }
            "listener" -> if (notificationListenerGranted()) "granted" else "denied"
            else -> throw AssertionError("未知权限 id：$id")
        }
    }

    private fun mediaPermissionState(fullPermission: String): String {
        val ctx = targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            if (ctx.checkSelfPermission(fullPermission) == PackageManager.PERMISSION_GRANTED) {
                return "granted"
            }
            if (Build.VERSION.SDK_INT >= 34 &&
                ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                return "partial"
            }
            return "denied"
        }
        return if (ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) "granted" else "denied"
    }

    private fun notificationListenerGranted(): Boolean {
        val component = ComponentName(
            targetContext,
            "io.github.djasdh.hermes_go.offline.actions.PhoneNotificationListener",
        )
        return if (Build.VERSION.SDK_INT >= 27) {
            val manager = targetContext.getSystemService(NotificationManager::class.java)
            manager?.isNotificationListenerAccessGranted(component) == true
        } else {
            val enabled = Settings.Secure.getString(
                targetContext.contentResolver,
                "enabled_notification_listeners",
            ) ?: ""
            enabled.split(':').any { it.startsWith(component.flattenToString()) }
        }
    }

    private fun insertFixtureImage(prefix: String): Uri {
        assertTrue("MediaStore 夹具需要 API 29+", Build.VERSION.SDK_INT >= 29)
        val name = "$prefix-${System.nanoTime()}.png"
        val resolver = targetContext.contentResolver
        val uri = checkNotNull(
            resolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                },
            ),
        ) { "无法向 MediaStore 插入测试图片 $name" }
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xff336699.toInt())
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG 编码失败" }
                bitmap.recycle()
            }
            val updated = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null,
            )
            check(updated == 1) { "发布测试图片失败 updated=$updated" }
            return uri
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun deleteUri(uri: Uri?) {
        if (uri == null) return
        try {
            targetContext.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.w("OfflineAcceptance", "清理测试图片失败：$uri", e)
        }
    }

    private fun deleteFixtureImages(prefix: String) {
        try {
            val resolver = targetContext.contentResolver
            val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val uris = resolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?",
                arrayOf("$prefix%"),
                null,
            )?.use { cursor ->
                val result = ArrayList<Uri>()
                while (cursor.moveToNext()) {
                    result.add(ContentUris.withAppendedId(collection, cursor.getLong(0)))
                }
                result
            } ?: emptyList()
            for (uri in uris) resolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.w("OfflineAcceptance", "按前缀清理测试图片失败：$prefix", e)
        }
    }

    private fun cleanupRoot(root: File, manager: Any?) {
        if (manager != null) {
            runCatching { call(manager, "index.pause") }
            runCatching { call(manager, "index.clear") }
        }
        root.deleteRecursively()
    }

    private fun verifyAfterBackground(manager: Any, minTotal: Long, resumeTimeoutMs: Long) {
        val status = call(manager, "index.status")
        val rows = validateStatus(status, "index.status")
        assertFalse("后台/恢复后不应保持 paused", requireBool(status, "paused", "index.status"))
        val image = rows.getValue("image")
        val total = requireLong(image, "total", "index.status.sources[image]")
        assertTrue("后台/恢复后 total 不得丢失：预期至少 $minTotal，实际 $total", total >= minTotal)
        val embedding = call(manager, "models.info", mapOf("id" to "embedding"))
        if (!requireBool(embedding, "available", "models.info[embedding]")) {
            val waiting = awaitStatus(manager, 5_000, "无模型等待") { s, _ ->
                requireBool(s, "pending_model", "index.status") && s["state"] == "waiting_model"
            }
            val waitingRows = validateStatus(waiting, "index.status")
            assertEquals(
                "无模型时不得伪造 indexed",
                0L,
                requireLong(waitingRows.getValue("image"), "indexed", "index.status.sources[image]"),
            )
        } else {
            awaitStatus(manager, resumeTimeoutMs, "后台/恢复索引进展") { s, r ->
                s["state"] != "error" &&
                    (s["state"] == "idle" ||
                        requireLong(r.getValue("image"), "indexed", "index.status.sources[image]") >= 1L)
            }
        }
    }

    // CH41：模型清单与详情契约。
    fun testCh41ModelsContract() {
        assertEmulatorOnly()
        val root = rootDir()
        try {
            val manager = newManager(root)
            val models = modelsMap(manager)
            for (id in MODEL_IDS) {
                val row = models.getValue(id)
                val info = call(manager, "models.info", mapOf("id" to id))
                assertEquals("models.info[$id].id", id, requireString(info, "id", "models.info[$id]"))
                assertEquals(
                    "models.info[$id].available 应与 models.list 一致",
                    requireBool(row, "available", "models.list[$id]"),
                    requireBool(info, "available", "models.info[$id]"),
                )
                assertEquals(
                    "models.info[$id].state 应与 models.list 一致",
                    requireString(row, "state", "models.list[$id]"),
                    requireString(info, "state", "models.info[$id]"),
                )
                assertEquals(
                    "models.info[$id].size_bytes 应与 models.list 一致",
                    requireLong(row, "size_bytes", "models.list[$id]"),
                    requireLong(info, "size_bytes", "models.info[$id]"),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // CH42：权限清单必须与真实系统授权一致。
    fun testCh42PermissionsMatchSystem() {
        assertEmulatorOnly()
        val root = rootDir()
        try {
            val manager = newManager(root)
            val permissions = permissionsMap(manager)
            for (id in PERMISSION_IDS) {
                val row = permissions.getValue(id)
                assertEquals(
                    "permissions.list[$id] 与系统真实授权不一致",
                    systemPermissionState(id),
                    requireString(row, "state", "permissions.list[$id]"),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // CH43：索引状态固定七行，来源权限与 permissions.list 联动。
    fun testCh43IndexStatusSources() {
        assertEmulatorOnly()
        val root = rootDir()
        try {
            val manager = newManager(root)
            val permissions = permissionsMap(manager)
            val status = call(manager, "index.status")
            val rows = validateStatus(status, "index.status")
            for ((sourceId, permissionId) in SOURCE_PERMISSION_LINKS) {
                val expected = requireString(
                    permissions.getValue(permissionId),
                    "state",
                    "permissions.list[$permissionId]",
                )
                assertEquals(
                    "index.status.sources[$sourceId].permission 必须联动 $permissionId",
                    expected,
                    requireString(
                        rows.getValue(sourceId),
                        "permission",
                        "index.status.sources[$sourceId]",
                    ),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // CH44：sync / pause / resume 状态机。
    fun testCh44SyncPauseResume() {
        assertEmulatorOnly()
        val root = rootDir()
        var manager: Any? = null
        try {
            manager = newManager(root)
            val paused = call(manager, "index.pause")
            validateStatus(paused, "index.pause")
            assertTrue("index.pause 后 paused 应为 true", requireBool(paused, "paused", "index.pause"))

            val syncPaused = call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 2))
            validateStatus(syncPaused, "index.sync(paused)")
            assertTrue("暂停中 sync 不得解除暂停", requireBool(syncPaused, "paused", "index.sync(paused)"))

            val resumed = call(manager, "index.resume")
            validateStatus(resumed, "index.resume")
            assertFalse("index.resume 后 paused 应为 false", requireBool(resumed, "paused", "index.resume"))

            val synced = call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 2))
            validateStatus(synced, "index.sync")
            assertFalse("resume 后 sync 不应保持暂停", requireBool(synced, "paused", "index.sync"))

            val pausedAgain = call(manager, "index.pause")
            validateStatus(pausedAgain, "index.pause(again)")
            assertTrue("再次 pause 应生效", requireBool(pausedAgain, "paused", "index.pause(again)"))
            val resumedAgain = call(manager, "index.resume")
            validateStatus(resumedAgain, "index.resume(again)")
            assertFalse("再次 resume 应生效", requireBool(resumedAgain, "paused", "index.resume(again)"))
        } finally {
            cleanupRoot(root, manager)
        }
    }

    // CH45：configure / rebuild / clear 与系统原件隔离。
    fun testCh45RebuildClearConfigure() {
        assertEmulatorOnly()
        val root = rootDir()
        var manager: Any? = null
        val fixture = insertFixtureImage("offline-ch45-$runToken")
        try {
            manager = newManager(root)
            val configured = call(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image", "contact"),
                    "auto_incremental" to true,
                    "batch_size" to 2,
                ),
            )
            val configuredRows = validateStatus(configured, "index.configure")
            assertTrue("configure 应启用 image", requireBool(configuredRows.getValue("image"), "enabled", "configure[image]"))
            assertTrue("configure 应启用 contact", requireBool(configuredRows.getValue("contact"), "enabled", "configure[contact]"))
            assertFalse("configure 应禁用未列出的 video", requireBool(configuredRows.getValue("video"), "enabled", "configure[video]"))

            val manager2 = newManager(root)
            val persisted = validateStatus(call(manager2, "index.status"), "index.status")
            assertTrue("configure 应持久化 image.enabled", requireBool(persisted.getValue("image"), "enabled", "status[image]"))
            assertTrue("configure 应持久化 contact.enabled", requireBool(persisted.getValue("contact"), "enabled", "status[contact]"))
            assertFalse("configure 应持久化 video 禁用", requireBool(persisted.getValue("video"), "enabled", "status[video]"))

            validateStatus(
                call(manager2, "index.rebuild", mapOf("sources" to listOf("image"))),
                "index.rebuild",
            )

            val cleared = call(manager2, "index.clear")
            val clearedRows = validateStatus(cleared, "index.clear")
            for (id in SOURCE_IDS) {
                val row = clearedRows.getValue(id)
                for (key in listOf("total", "indexed", "pending", "failed")) {
                    assertEquals(
                        "index.clear 后 sources[$id].$key 必须为 0",
                        0L,
                        requireLong(row, key, "index.clear.sources[$id]"),
                    )
                }
            }
            assertTrue("index.clear 应保留来源配置", requireBool(clearedRows.getValue("image"), "enabled", "clear[image]"))

            val originalExists = targetContext.contentResolver.query(
                fixture,
                arrayOf(MediaStore.Images.Media._ID),
                null,
                null,
                null,
            )?.use { it.count } ?: 0
            assertEquals("index.clear 不得删除 MediaStore 原件", 1, originalExists)

            val models = listMaps(call(manager2, "models.list")["items"], "models.list.items")
            assertEquals(
                "index.clear 不得删除模型清单",
                MODEL_IDS,
                models.map { requireString(it, "id", "models.list.items") },
            )
            manager = manager2
        } finally {
            deleteUri(fixture)
            cleanupRoot(root, manager)
        }
    }

    // CH46：失败列表与存储统计契约。
    fun testCh46FailuresAndStorage() {
        assertEmulatorOnly()
        val root = rootDir()
        var manager: Any? = null
        try {
            manager = newManager(root)
            val failures = call(manager, "index.failures")
            val rows = listMaps(
                failures["items"] ?: throw AssertionError("index.failures 缺少 items：$failures"),
                "index.failures.items",
            )
            for ((index, row) in rows.withIndex()) {
                val label = "index.failures.items[$index]"
                val source = requireString(row, "source", label)
                assertTrue("$label.source 非法：$source", source in SOURCE_IDS)
                val message = requireString(row, "message", label)
                assertTrue("$label.message 不能为空", message.isNotBlank())
                if (row.containsKey("at")) {
                    assertTrue("$label.at 不能为负", requireLong(row, "at", label) >= 0)
                }
                if (row.containsKey("retryable")) {
                    requireBool(row, "retryable", label)
                }
            }
            val stats = call(manager, "storage.stats")
            val keys = listOf("index_bytes", "vector_bytes", "model_bytes", "cache_bytes", "total_bytes")
            val values = keys.associateWith { key ->
                val value = requireLong(stats, key, "storage.stats")
                assertTrue("storage.stats.$key 不能为负：$value", value >= 0)
                value
            }
            val total = values.getValue("total_bytes")
            for (key in keys) {
                if (key == "total_bytes") continue
                assertTrue(
                    "storage.stats.total_bytes($total) 不应小于 $key(${values.getValue(key)})",
                    total >= values.getValue(key),
                )
            }
        } finally {
            cleanupRoot(root, manager)
        }
    }

    // CH47：无模型时真实 MediaStore 夹具必须等待，不得伪造完成。
    fun testCh47NoModelWait() {
        assertEmulatorOnly()
        val root = rootDir()
        var manager: Any? = null
        val fixture = insertFixtureImage("offline-ch47-$runToken")
        try {
            manager = newManager(root)
            val embedding = call(manager, "models.info", mapOf("id" to "embedding"))
            assertFalse(
                "CH47 使用隔离空模型目录，embedding 必须不可用",
                requireBool(embedding, "available", "models.info[embedding]"),
            )
            validateStatus(
                call(
                    manager,
                    "index.configure",
                    mapOf(
                        "enabled_sources" to listOf("image"),
                        "auto_incremental" to false,
                        "batch_size" to 4,
                    ),
                ),
                "index.configure",
            )
            validateStatus(
                call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 4)),
                "index.sync",
            )
            val waiting = awaitStatus(manager, 10_000, "无模型等待") { status, rows ->
                val image = rows.getValue("image")
                requireBool(status, "pending_model", "index.status") &&
                    status["state"] == "waiting_model" &&
                    requireLong(image, "total", "index.status.sources[image]") >= 1L
            }
            val image = validateStatus(waiting, "index.status").getValue("image")
            assertEquals(
                "无模型时来源状态必须为 waiting_model",
                "waiting_model",
                requireString(image, "state", "index.status.sources[image]"),
            )
            assertEquals(
                "无模型不得伪造 indexed",
                0L,
                requireLong(image, "indexed", "index.status.sources[image]"),
            )
            assertTrue(
                "无模型必须保留 pending 计数",
                requireLong(image, "pending", "index.status.sources[image]") >= 1L,
            )
        } finally {
            deleteUri(fixture)
            cleanupRoot(root, manager)
        }
    }

    // CH48：真实 Home 后继续/断点恢复（阶段一）。
    fun testCh48HomeStart() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch48-$runToken"
        val fixture = insertFixtureImage(prefix)
        var manager: Any? = null
        try {
            manager = newManager(root)
            validateStatus(
                call(
                    manager,
                    "index.configure",
                    mapOf(
                        "enabled_sources" to listOf("image"),
                        "auto_incremental" to false,
                        "batch_size" to 4,
                    ),
                ),
                "index.configure",
            )
            validateStatus(
                call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 4)),
                "index.sync",
            )
            awaitStatus(manager, 10_000, "Home 前初始扫描") { _, rows ->
                requireLong(rows.getValue("image"), "total", "index.status.sources[image]") >= 1L
            }
            File(root, "ch48.started").writeText(Process.myPid().toString())
            // 成功后保留 root 与夹具给宿主 Home 切换后的阶段二清理。
        } catch (e: Throwable) {
            deleteUri(fixture)
            cleanupRoot(root, manager)
            throw e
        }
    }

    // CH48：阶段二验证 Home 后状态与进展。
    fun testCh48HomeVerify() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch48-$runToken"
        var manager: Any? = null
        try {
            assertTrue("缺少阶段一标记 ch48.started", File(root, "ch48.started").isFile)
            manager = newManager(root)
            verifyAfterBackground(manager, 1L, 20_000)
        } finally {
            deleteFixtureImages(prefix)
            cleanupRoot(root, manager)
        }
    }

    // CH49：真实锁屏/唤醒后继续/断点恢复（阶段一）。
    fun testCh49LockStart() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch49-$runToken"
        val fixture = insertFixtureImage(prefix)
        var manager: Any? = null
        try {
            manager = newManager(root)
            validateStatus(
                call(
                    manager,
                    "index.configure",
                    mapOf(
                        "enabled_sources" to listOf("image"),
                        "auto_incremental" to false,
                        "batch_size" to 4,
                    ),
                ),
                "index.configure",
            )
            validateStatus(
                call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 4)),
                "index.sync",
            )
            awaitStatus(manager, 10_000, "锁屏前初始扫描") { _, rows ->
                requireLong(rows.getValue("image"), "total", "index.status.sources[image]") >= 1L
            }
            File(root, "ch49.started").writeText(Process.myPid().toString())
        } catch (e: Throwable) {
            deleteUri(fixture)
            cleanupRoot(root, manager)
            throw e
        }
    }

    // CH49：阶段二验证锁屏/唤醒后状态与进展。
    fun testCh49LockVerify() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch49-$runToken"
        var manager: Any? = null
        try {
            assertTrue("缺少阶段一标记 ch49.started", File(root, "ch49.started").isFile)
            manager = newManager(root)
            verifyAfterBackground(manager, 1L, 20_000)
        } finally {
            deleteFixtureImages(prefix)
            cleanupRoot(root, manager)
        }
    }

    // CH50：进程回收前启动索引并记录 PID（阶段一）。
    fun testCh50ProcessStart() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch50-$runToken"
        val fixtures = ArrayList<Uri>()
        var manager: Any? = null
        try {
            repeat(3) { fixtures.add(insertFixtureImage(prefix)) }
            manager = newManager(root)
            File(root, "ch50.pid").writeText(Process.myPid().toString())
            validateStatus(
                call(
                    manager,
                    "index.configure",
                    mapOf(
                        "enabled_sources" to listOf("image"),
                        "auto_incremental" to false,
                        "batch_size" to 2,
                    ),
                ),
                "index.configure",
            )
            validateStatus(
                call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 2)),
                "index.sync",
            )
            val status = awaitStatus(manager, 12_000, "进程回收前扫描") { _, rows ->
                requireLong(rows.getValue("image"), "total", "index.status.sources[image]") >= 3L
            }
            val total = requireLong(
                validateStatus(status, "index.status").getValue("image"),
                "total",
                "index.status.sources[image]",
            )
            File(root, "ch50.total").writeText(total.toString())
        } catch (e: Throwable) {
            fixtures.forEach(::deleteUri)
            cleanupRoot(root, manager)
            throw e
        }
    }

    // CH50：阶段二断言 PID 已变化、断点未丢失并继续恢复。
    fun testCh50ProcessVerify() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch50-$runToken"
        var manager: Any? = null
        try {
            val pidFile = File(root, "ch50.pid")
            assertTrue("缺少阶段一记录 ch50.pid", pidFile.isFile)
            val oldPid = pidFile.readText().trim().toLongOrNull()
                ?: throw AssertionError("ch50.pid 内容非法：${pidFile.readText()}")
            assertTrue(
                "进程未被回收：阶段一 PID 与阶段二相同（$oldPid）",
                Process.myPid().toLong() != oldPid,
            )
            manager = newManager(root)
            val expectedTotal = File(root, "ch50.total").readText().trim().toLongOrNull() ?: 3L
            verifyAfterBackground(manager, expectedTotal, 30_000)
        } finally {
            deleteFixtureImages(prefix)
            cleanupRoot(root, manager)
        }
    }

    // CH51：权限拒绝/授予/撤销逐步联动探针，由宿主切换 pm grant/revoke。
    fun testCh51PermissionStep() {
        assertEmulatorOnly()
        val permissionId = argument("offline_permission")
            ?: throw AssertionError("缺少 instrumentation 参数 offline_permission")
        val expected = argument("offline_expect")
            ?: throw AssertionError("缺少 instrumentation 参数 offline_expect")
        val step = argument("offline_step") ?: "baseline"
        assertTrue("offline_expect 非法：$expected", expected in PERMISSION_STATES)
        val sourceId = when (permissionId) {
            "images" -> "image"
            "contacts" -> "contact"
            else -> throw AssertionError("CH51 不支持的权限 id：$permissionId")
        }
        val root = rootDir()
        var manager: Any? = null
        var fixture: Uri? = null
        try {
            manager = newManager(root)
            val permissions = permissionsMap(manager)
            val permissionRow = permissions.getValue(permissionId)
            val actualSystem = systemPermissionState(permissionId)
            assertEquals(
                "宿主要求权限 $permissionId 为 $expected，但系统实况为 $actualSystem",
                expected,
                actualSystem,
            )
            assertEquals(
                "permissions.list[$permissionId] 必须反映系统实况 $actualSystem",
                actualSystem,
                requireString(permissionRow, "state", "permissions.list[$permissionId]"),
            )
            val status = call(manager, "index.status")
            val rows = validateStatus(status, "index.status")
            assertEquals(
                "index.status.sources[$sourceId].permission 必须联动 $permissionId",
                expected,
                requireString(
                    rows.getValue(sourceId),
                    "permission",
                    "index.status.sources[$sourceId]",
                ),
            )
            when (step) {
                "baseline" -> {
                    assertEquals("baseline 步骤只验证 denied", "denied", expected)
                    validateStatus(
                        call(manager, "index.sync", mapOf("sources" to listOf(sourceId))),
                        "index.sync(denied)",
                    )
                    val after = validateStatus(
                        call(manager, "index.status"),
                        "index.status(after denied sync)",
                    )
                    assertEquals(
                        "拒绝权限时 $sourceId 必须为 permission_denied",
                        "permission_denied",
                        requireString(after.getValue(sourceId), "state", "index.status.sources[$sourceId]"),
                    )
                }
                "granted" -> {
                    assertEquals("granted 步骤期望 granted", "granted", expected)
                    validateStatus(
                        call(
                            manager,
                            "index.configure",
                            mapOf(
                                "enabled_sources" to listOf(sourceId),
                                "auto_incremental" to true,
                                "batch_size" to 4,
                            ),
                        ),
                        "index.configure(granted)",
                    )
                    validateStatus(
                        call(manager, "index.sync", mapOf("sources" to listOf(sourceId), "limit" to 4)),
                        "index.sync(granted)",
                    )
                    val current = validateStatus(
                        call(manager, "index.status"),
                        "index.status(granted)",
                    )
                    assertFalse(
                        "授予权限后 $sourceId 不应仍为 permission_denied",
                        requireString(current.getValue(sourceId), "state", "index.status.sources[$sourceId]") ==
                            "permission_denied",
                    )
                    if (permissionId == "images") {
                        fixture = insertFixtureImage("offline-ch51-$runToken")
                        awaitStatus(manager, 10_000, "授权后自动发现 images") { _, sourceRows ->
                            requireLong(
                                sourceRows.getValue("image"),
                                "total",
                                "index.status.sources[image]",
                            ) >= 1L
                        }
                    }
                }
                "revoked" -> {
                    assertEquals("revoked 步骤期望 denied", "denied", expected)
                    validateStatus(
                        call(manager, "index.sync", mapOf("sources" to listOf(sourceId))),
                        "index.sync(revoked)",
                    )
                    val after = validateStatus(
                        call(manager, "index.status"),
                        "index.status(revoked)",
                    )
                    assertEquals(
                        "撤销权限后 $sourceId 必须为 permission_denied",
                        "permission_denied",
                        requireString(after.getValue(sourceId), "state", "index.status.sources[$sourceId]"),
                    )
                }
                else -> throw AssertionError("未知 offline_step：$step")
            }
        } finally {
            deleteUri(fixture)
            if (cleanupRequested) {
                cleanupRoot(root, manager)
            }
        }
    }

    // CH52：真实 MediaStore 新增图片后无需手动 sync 的自动增量。
    fun testCh52AutoIncremental() {
        assertEmulatorOnly()
        val root = rootDir()
        val prefix = "offline-ch52-$runToken"
        var manager: Any? = null
        var second: Uri? = null
        val first = insertFixtureImage(prefix)
        try {
            manager = newManager(root)
            validateStatus(
                call(
                    manager,
                    "index.configure",
                    mapOf(
                        "enabled_sources" to listOf("image"),
                        "auto_incremental" to true,
                        "batch_size" to 4,
                    ),
                ),
                "index.configure",
            )
            validateStatus(
                call(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 4)),
                "index.sync",
            )
            val baseline = awaitStatus(manager, 10_000, "自动增量基线") { _, rows ->
                requireLong(rows.getValue("image"), "total", "index.status.sources[image]") >= 1L
            }
            val before = requireLong(
                validateStatus(baseline, "index.status").getValue("image"),
                "total",
                "index.status.sources[image]",
            )
            second = insertFixtureImage(prefix)
            // 此处不调用 index.sync；只轮询 index.status 等待自动增量发现新条目。
            val after = awaitStatus(manager, 20_000, "新增媒体自动增量发现") { _, rows ->
                requireLong(rows.getValue("image"), "total", "index.status.sources[image]") > before
            }
            val afterRows = validateStatus(after, "index.status")
            val afterImage = afterRows.getValue("image")
            assertTrue(
                "自动增量后 total 应大于基线 $before",
                requireLong(afterImage, "total", "index.status.sources[image]") > before,
            )
            val embedding = call(manager, "models.info", mapOf("id" to "embedding"))
            if (!requireBool(embedding, "available", "models.info[embedding]")) {
                assertTrue(
                    "无模型时自动增量必须保持 pending_model",
                    requireBool(after, "pending_model", "index.status"),
                )
                assertEquals(
                    "无模型时自动增量不得伪造 indexed",
                    0L,
                    requireLong(afterImage, "indexed", "index.status.sources[image]"),
                )
            }
        } finally {
            deleteUri(first)
            deleteUri(second)
            cleanupRoot(root, manager)
        }
    }

    companion object {
        private val MODEL_IDS = listOf("embedding", "vision")
        private val PERMISSION_IDS = listOf(
            "images",
            "videos",
            "audio",
            "contacts",
            "calendar",
            "notifications",
            "listener",
        )
        private val SOURCE_IDS = listOf(
            "image",
            "video",
            "audio",
            "contact",
            "calendar",
            "notification",
            "annotation",
        )
        private val MODEL_STATES = setOf("ready", "missing", "invalid", "error")
        private val PERMISSION_STATES = setOf("granted", "partial", "denied")
        private val INDEX_STATES = setOf(
            "idle",
            "running",
            "paused",
            "waiting_model",
            "permission_denied",
            "error",
        )
        private val SOURCE_STATES = setOf(
            "idle",
            "ready",
            "running",
            "paused",
            "waiting_model",
            "permission_denied",
            "error",
        )
        private val SOURCE_PERMISSION_LINKS = mapOf(
            "image" to "images",
            "video" to "videos",
            "audio" to "audio",
            "contact" to "contacts",
            "calendar" to "calendar",
            "notification" to "listener",
        )
    }
}
