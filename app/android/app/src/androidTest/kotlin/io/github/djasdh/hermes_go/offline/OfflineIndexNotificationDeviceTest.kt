package io.github.djasdh.hermes_go.offline

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.service.notification.StatusBarNotification
import android.test.InstrumentationTestCase
import android.util.Log
import io.github.djasdh.hermes_go.offline.indexing.IndexJobsService
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

/**
 * 独立设备行为验收：离线索引通知（真实模型 + 真实 MediaStore 合成图片）。
 *
 * 只通过 Android 公开行为验证，不做源码/字符串静态检查：
 * - `testManualSyncForegroundNotification`：用户 `index.sync` 手动前台服务真正工作期间，
 *   `NotificationManager.activeNotifications` 中必须存在 id=4720、渠道 `hermes_offline_index`
 *   的通知，标题含「正在建立记忆」，展开文案含 Hermes Go / 锁屏 / 不要或请勿强行停止，
 *   带进度条与「暂停」操作；点击暂停后撤掉通知，任务自然结束后也撤掉通知。
 * - `testAutomaticAndRecoveryJobNotification`：`index.pause` 后 `index.resume` 的恢复路径与
 *   `auto_incremental=true` 插入新图的自动增量路径均走 JobScheduler（不启动前台服务），
 *   在真实持久化向量增长期间同样必须出现满足上述契约的通知，且任务结束后撤掉。
 *
 * 仅在隔离模拟器运行（宿主脚本与测试双重拒绝真机）；不修改生产代码、不向仓库加入模型。
 */
@Suppress("DEPRECATION")
class OfflineIndexNotificationDeviceTest : InstrumentationTestCase() {
    private val targetContext: Context get() = instrumentation.targetContext
    private val notificationManager: NotificationManager
        get() = targetContext.getSystemService(NotificationManager::class.java)
    private val runToken: String
        get() = argument("offline_token")?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().replace("-", "").take(12)

    private fun argument(key: String): String? {
        val bundle = try {
            instrumentation.javaClass.getMethod("getArguments").invoke(instrumentation) as? Bundle
        } catch (_: Exception) {
            null
        }
        return bundle?.getString(key)
    }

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
            "仅允许在隔离模拟器运行通知行为验收，拒绝真机：fingerprint=$fingerprint hardware=$hardware product=$product model=$model",
            emulator,
        )
    }

    private fun modelFile(): File =
        File(targetContext.filesDir, "models/$EMBEDDING_MODEL_FILE")

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun assertModelReady(file: File) {
        assertTrue("缺少真实模型权重：${file.absolutePath}（应由测试脚本推入模拟器）", file.isFile)
        assertEquals("模型文件大小不符：${file.absolutePath}", MODEL_BYTES, file.length())
        val header = ByteArray(8)
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
            assertEquals("模型文件头读取不完整", header.size, offset)
        }
        assertEquals("模型文件头不是 LITERTLM", "LITERTLM", String(header, Charsets.US_ASCII))
        val expectedHash = argument("offline_expect_model_sha256")
        if (!expectedHash.isNullOrBlank()) {
            val actual = sha256(file)
            assertEquals("应用私有模型文件 SHA-256 与宿主权重不一致", expectedHash.lowercase(), actual)
        }
    }

    private fun assertDeviceReady() {
        assertModelReady(modelFile())
        assertEquals(
            "READ_MEDIA_IMAGES 运行时权限必须由测试脚本预先授予",
            PackageManager.PERMISSION_GRANTED,
            targetContext.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES),
        )
        if (Build.VERSION.SDK_INT >= 33) {
            assertEquals(
                "POST_NOTIFICATIONS 运行时权限必须由测试脚本预先授予",
                PackageManager.PERMISSION_GRANTED,
                targetContext.checkSelfPermission("android.permission.POST_NOTIFICATIONS"),
            )
        }
        assertTrue("系统通知总开关未开启（areNotificationsEnabled=false）", notificationManager.areNotificationsEnabled())
    }

    private fun writeDiagnostic(name: String, content: String) {
        try {
            val dir = File(targetContext.filesDir, "offline-index-notification").apply { mkdirs() }
            File(dir, name).writeText(content)
        } catch (error: Throwable) {
            Log.w(TAG, "写诊断文件 $name 失败", error)
        }
    }

    private fun syntheticPng(index: Int): ByteArray {
        val size = 96
        val colors = intArrayOf(
            0xFFE53935.toInt(),
            0xFF43A047.toInt(),
            0xFF1E88E5.toInt(),
            0xFFFDD835.toInt(),
            0xFF00ACC1.toInt(),
            0xFF8E24AA.toInt(),
            0xFFFB8C00.toInt(),
        )
        val base = colors[index % colors.size]
        val accent = colors[(index + 2) % colors.size]
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val on = when (index) {
                    0 -> true
                    1 -> ((x / 8 + y / 8) % 2 == 0)
                    2 -> ((x + y) % 16 < 8)
                    3 -> (y % 16 < 8)
                    4 -> (x % 16 < 8)
                    5 -> (abs(x - y) % 16 < 8)
                    else -> ((x / 12 + y / 12) % 2 == 0)
                }
                pixels[y * size + x] = if (on) base else accent
            }
        }
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        return try {
            val output = ByteArrayOutputStream()
            assertTrue("合成 PNG 编码失败 index=$index", bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun insertSyntheticImage(name: String, png: ByteArray): Uri {
        assertTrue("MediaStore 合成图片需要 API 29+", Build.VERSION.SDK_INT >= 29)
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
        ) { "无法向 MediaStore 插入合成图片 $name" }
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output -> output.write(png) }
            val updated = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null,
            )
            check(updated == 1) { "发布合成图片失败 updated=$updated" }
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun deleteUri(uri: Uri?) {
        if (uri == null) return
        try {
            targetContext.contentResolver.delete(uri, null, null)
        } catch (error: Throwable) {
            Log.w(TAG, "删除合成图片失败：$uri", error)
        }
    }

    private fun mediaFixtureCount(prefix: String): Int {
        val resolver = targetContext.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return resolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?",
            arrayOf("$prefix%"),
            null,
        )?.use { it.count } ?: 0
    }

    private fun awaitMediaFixtures(prefix: String, expected: Int, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val count = mediaFixtureCount(prefix)
            if (count >= expected) return
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("等待 MediaStore 合成图片可见超时：预期 $expected，实际 $count，prefix=$prefix")
            }
            Thread.sleep(200)
        }
    }

    private fun resolveFixtureSourceId(uri: Uri, name: String): String {
        val numericId = ContentUris.parseId(uri)
        val volumes = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.getExternalVolumeNames(targetContext).ifEmpty { setOf("external_primary") }.sorted()
        } else {
            listOf("external")
        }
        for (volume in volumes) {
            val collection = MediaStore.Images.Media.getContentUri(volume)
            val id = targetContext.contentResolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media._ID} = ? AND ${MediaStore.Images.Media.DISPLAY_NAME} = ?",
                arrayOf(numericId.toString(), name),
                null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            if (id == numericId) {
                val sourceId = "image:$volume:$id"
                assertTrue(
                    "source_id 格式必须为 image:<volume>:<id>，实际 $sourceId",
                    Regex("^image:[^:]+:\\d+$").matches(sourceId),
                )
                return sourceId
            }
        }
        throw AssertionError(
            "无法在真实 MediaStore 外部卷中定位合成图片 name=$name id=$numericId volumes=$volumes",
        )
    }

    private data class VectorProbe(
        val imageCount: Long,
        val distinctImageSources: Long,
        val imageSourceIds: Set<String>,
        val databaseBytes: Long,
    )

    /** 独立只读 OPEN_READONLY 探针：直接读取持久化 phone-vectors.db，不经过 OfflineManagement。 */
    private fun probePersistedImageVectors(): VectorProbe {
        val databaseFile = targetContext.getDatabasePath("phone-vectors.db")
        if (!databaseFile.isFile || databaseFile.length() <= 0L) {
            return VectorProbe(0L, 0L, emptySet(), 0L)
        }
        val database = try {
            SQLiteDatabase.openDatabase(
                databaseFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        } catch (error: Throwable) {
            throw AssertionError("无法只读打开持久化向量库 ${databaseFile.absolutePath}：${error.message}", error)
        }
        database.use { db ->
            val hasVectorsTable = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='vectors' LIMIT 1",
                null,
            ).use { it.moveToFirst() }
            if (!hasVectorsTable) return VectorProbe(0L, 0L, emptySet(), databaseFile.length())
            val count = db.rawQuery(
                "SELECT COUNT(*) FROM vectors WHERE source_type = ?",
                arrayOf("image"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getLong(0)
            }
            val distinctSources = db.rawQuery(
                "SELECT COUNT(DISTINCT source_id) FROM vectors WHERE source_type = ?",
                arrayOf("image"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getLong(0)
            }
            val sourceIds = LinkedHashSet<String>()
            db.rawQuery(
                "SELECT DISTINCT source_id FROM vectors " +
                    "WHERE source_type = ? AND dimensions > 0 AND length(vector) > 0",
                arrayOf("image"),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val sourceId = cursor.getString(0)
                    if (!sourceId.isNullOrBlank()) sourceIds.add(sourceId)
                }
            }
            return VectorProbe(count, distinctSources, sourceIds, databaseFile.length())
        }
    }

    private fun newManager(): Any {
        val clazz = try {
            Class.forName("io.github.djasdh.hermes_go.offline.OfflineManagement")
        } catch (error: ClassNotFoundException) {
            throw AssertionError(
                "RED: 缺少生产类 io.github.djasdh.hermes_go.offline.OfflineManagement（尚未实现）",
                error,
            )
        }
        val constructor = try {
            clazz.getConstructor(Context::class.java)
        } catch (error: NoSuchMethodException) {
            throw AssertionError("OfflineManagement 缺少构造器 (Context)", error)
        }
        return try {
            constructor.newInstance(targetContext)
        } catch (error: InvocationTargetException) {
            throw AssertionError("OfflineManagement 构造失败", error.targetException)
        } catch (error: ReflectiveOperationException) {
            throw AssertionError("OfflineManagement 构造失败", error)
        }
    }

    private fun call(
        manager: Any,
        method: String,
        args: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> {
        val callable = try {
            manager.javaClass.getMethod("call", String::class.java, Map::class.java)
        } catch (error: NoSuchMethodException) {
            throw AssertionError("OfflineManagement 缺少 call(String, Map)", error)
        }
        val result = try {
            callable.invoke(manager, method, args)
        } catch (error: InvocationTargetException) {
            throw AssertionError("$method 抛出异常：${error.targetException}", error.targetException)
        } catch (error: ReflectiveOperationException) {
            throw AssertionError("$method 反射调用失败", error)
        }
        @Suppress("UNCHECKED_CAST")
        return result as? Map<String, Any?>
            ?: throw AssertionError("$method 必须返回 Map<String, Any?>，实际 ${result?.javaClass?.name}")
    }

    private fun requireString(row: Map<String, Any?>, key: String, where: String): String =
        row[key] as? String ?: throw AssertionError("$where 缺少字符串字段 $key：$row")

    private fun requireBool(row: Map<String, Any?>, key: String, where: String): Boolean =
        row[key] as? Boolean ?: throw AssertionError("$where 缺少布尔字段 $key：$row")

    private fun requireNumber(row: Map<String, Any?>, key: String, where: String): Long =
        (row[key] as? Number)?.toLong() ?: throw AssertionError("$where 缺少数值字段 $key：$row")

    private fun validateStatus(status: Map<String, Any?>, where: String) {
        requireString(status, "state", where)
        requireBool(status, "running", where)
        requireBool(status, "paused", where)
        requireBool(status, "pending_model", where)
        val sources = status["sources"] as? List<*>
            ?: throw AssertionError("$where 缺少 sources：$status")
        val ids = sources.mapIndexed { index, value ->
            val row = value as? Map<*, *> ?: throw AssertionError("$where.sources[$index] 不是 Map")
            @Suppress("UNCHECKED_CAST")
            val map = row as Map<String, Any?>
            requireString(map, "id", "$where.sources[$index]")
        }
        assertEquals("$where.sources 行 id 不符", SOURCE_IDS, ids)
        for (value in sources) {
            @Suppress("UNCHECKED_CAST")
            val row = value as Map<String, Any?>
            val id = row["id"] as String
            val label = "$where.sources[$id]"
            requireBool(row, "enabled", label)
            requireString(row, "state", label)
            requireString(row, "permission", label)
            for (key in listOf("total", "indexed", "pending", "failed")) {
                val number = requireNumber(row, key, label)
                assertTrue("$label.$key 不能为负：$number", number >= 0)
            }
        }
    }

    private fun callStatus(
        manager: Any,
        method: String,
        args: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> {
        val result = call(manager, method, args)
        validateStatus(result, method)
        return result
    }

    private fun awaitStatus(
        manager: Any,
        timeoutMs: Long,
        description: String,
        predicate: (Map<String, Any?>) -> Boolean,
    ): Map<String, Any?> {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: Map<String, Any?>? = null
        while (true) {
            last = call(manager, "index.status")
            if (predicate(last)) return last
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("等待 $description 超时（${timeoutMs}ms）；最后状态=$last")
            }
            Thread.sleep(100)
        }
    }

    private fun runShell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            input.bufferedReader().use { it.readText() }
        }
    }

    private fun serviceDump(): String = try {
        runShell("dumpsys activity services $TARGET_PACKAGE")
    } catch (error: Throwable) {
        "dumpsys_error=${error.javaClass.name}: ${error.message}"
    }

    private fun indexServiceRunning(): Boolean = serviceDump().contains("IndexJobsService")

    private fun awaitNoIndexService(timeoutMs: Long, label: String) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (indexServiceRunning()) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("$label: 等待 IndexJobsService 前台服务停止超时；dumpsys=${serviceDump()}")
            }
            Thread.sleep(100)
        }
    }

    private fun activeIndexNotification(): StatusBarNotification? {
        val active = notificationManager.activeNotifications ?: emptyArray()
        return active.firstOrNull { sbn ->
            sbn.packageName == TARGET_PACKAGE && sbn.id == NOTIFICATION_ID
        }
    }

    private fun describeActiveNotifications(): String {
        val active = notificationManager.activeNotifications ?: emptyArray()
        if (active.isEmpty()) return "[]"
        return active.joinToString(prefix = "[", postfix = "]") { sbn ->
            val n = sbn.notification
            val extras = n.extras
            "id=${sbn.id},tag=${sbn.tag},channel=${n.channelId}," +
                "title=${extras.getCharSequence(Notification.EXTRA_TITLE)}," +
                "text=${extras.getCharSequence(Notification.EXTRA_TEXT)}," +
                "bigText=${extras.getCharSequence(Notification.EXTRA_BIG_TEXT)}," +
                "actions=${n.actions?.joinToString("|") { it.title?.toString().orEmpty() }}"
        }
    }

    private fun describeIndexNotification(sbn: StatusBarNotification): String {
        val n = sbn.notification
        val extras = n.extras
        return "id=${sbn.id},channel=${n.channelId}," +
            "title=${extras.getCharSequence(Notification.EXTRA_TITLE)}," +
            "titleBig=${extras.getCharSequence(Notification.EXTRA_TITLE_BIG)}," +
            "text=${extras.getCharSequence(Notification.EXTRA_TEXT)}," +
            "bigText=${extras.getCharSequence(Notification.EXTRA_BIG_TEXT)}," +
            "subText=${extras.getCharSequence(Notification.EXTRA_SUB_TEXT)}," +
            "progress=${extras.getInt(Notification.EXTRA_PROGRESS, -1)}," +
            "progressMax=${extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1)}," +
            "indeterminate=${extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)}," +
            "actions=${n.actions?.joinToString("|") { it.title?.toString().orEmpty() }}"
    }

    private fun assertIndexNotificationContract(sbn: StatusBarNotification, where: String) {
        val n = sbn.notification
        assertEquals("$where: 通知 id 必须为 $NOTIFICATION_ID", NOTIFICATION_ID, sbn.id)
        assertEquals(
            "$where: 通知渠道必须为 $CHANNEL_ID（实际 ${n.channelId}）",
            CHANNEL_ID,
            n.channelId,
        )
        val extras = n.extras
        val title = listOf(
            extras.getCharSequence(Notification.EXTRA_TITLE),
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG),
        ).filterNotNull().joinToString(" ").trim()
        assertTrue(
            "$where: 通知标题必须包含「正在建立记忆」，实际=「$title」（完整通知=${describeIndexNotification(sbn)}）",
            title.contains("正在建立记忆"),
        )
        val collapsed = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val expanded = bigText.ifBlank { collapsed }
        assertTrue("$where: 展开文案不能为空（通知=${describeIndexNotification(sbn)}）", expanded.isNotBlank())
        assertTrue(
            "$where: 展开文案必须包含「Hermes Go」，实际=「$expanded」",
            expanded.contains("Hermes Go"),
        )
        assertTrue(
            "$where: 展开文案必须包含「锁屏」，实际=「$expanded」",
            expanded.contains("锁屏"),
        )
        assertTrue(
            "$where: 展开文案必须包含「不要强行停止」或「请勿强行停止」，实际=「$expanded」",
            expanded.contains("不要强行停止") || expanded.contains("请勿强行停止"),
        )
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val hasProgress = extras.containsKey(Notification.EXTRA_PROGRESS_MAX) &&
            extras.containsKey(Notification.EXTRA_PROGRESS) &&
            (indeterminate || (progressMax > 0 && progress in 0..progressMax))
        assertTrue(
            "$where: 通知必须带进度条（progress=$progress/$progressMax indeterminate=$indeterminate " +
                "keys=${extras.keySet()}；通知=${describeIndexNotification(sbn)}）",
            hasProgress,
        )
        val actions = n.actions ?: emptyArray()
        val pauseAction = actions.firstOrNull { action ->
            action.title?.toString()?.contains("暂停") == true
        }
        assertTrue(
            "$where: 通知必须提供「暂停」操作，实际=${actions.map { it.title?.toString() }}",
            pauseAction != null,
        )
        assertTrue(
            "$where: 「暂停」操作必须带 PendingIntent",
            pauseAction?.actionIntent != null,
        )
    }

    private fun awaitIndexNotification(
        manager: Any?,
        timeoutMs: Long,
        label: String,
        diagnostics: StringBuilder,
    ): StatusBarNotification {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val found = activeIndexNotification()
            if (found != null) {
                diagnostics.append("${label}_notification_found=true\n")
                diagnostics.append("${label}_notification=${describeIndexNotification(found)}\n")
                return found
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                val status = runCatching { manager?.let { call(it, "index.status") } }.getOrNull()
                diagnostics.append("${label}_notification_missing=true\n")
                diagnostics.append("${label}_active=${describeActiveNotifications()}\n")
                diagnostics.append("${label}_status=$status\n")
                throw AssertionError(
                    "$label: 在 ${timeoutMs}ms 内未在 NotificationManager.activeNotifications 找到 " +
                        "channel=$CHANNEL_ID id=$NOTIFICATION_ID 通知；当前 active=${describeActiveNotifications()}；status=$status",
                )
            }
            Thread.sleep(100)
        }
    }

    private fun awaitNoIndexNotification(timeoutMs: Long, label: String) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val found = activeIndexNotification()
            if (found == null) return
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError(
                    "$label: 在 ${timeoutMs}ms 内 $NOTIFICATION_ID 通知未被撤掉；active=${describeIndexNotification(found)}",
                )
            }
            Thread.sleep(100)
        }
    }

    /**
     * 等待真实图片向量落库（证明任务正在真正工作），同时每个轮询周期都要求通知存在并满足契约。
     */
    private fun awaitWorkWhileNotificationPresent(
        expectedSourceIds: Set<String>,
        minimumMatched: Int,
        timeoutMs: Long,
        label: String,
        diagnostics: StringBuilder,
    ): VectorProbe {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastProbe = VectorProbe(0L, 0L, emptySet(), 0L)
        var lastNotificationDescribe = "none"
        while (true) {
            lastProbe = probePersistedImageVectors()
            val matched = expectedSourceIds.intersect(lastProbe.imageSourceIds)
            val current = activeIndexNotification()
            lastNotificationDescribe = if (current == null) "none" else describeIndexNotification(current)
            if (matched.size >= minimumMatched) {
                if (current == null) {
                    diagnostics.append("${label}_notification_gone_during_work=true\n")
                    throw AssertionError(
                        "$label: 图片向量已落库（matched=${matched.size}/${expectedSourceIds.size}），" +
                            "但工作期间 $NOTIFICATION_ID 通知不存在（active=${describeActiveNotifications()}）",
                    )
                }
                assertIndexNotificationContract(current, "$label(工作期间)")
                diagnostics.append(
                    "${label}_work_with_notification=vector_count=${lastProbe.imageCount}," +
                        "matched_fixture=${matched.size},source_ids=${matched.joinToString(",")}\n",
                )
                return lastProbe
            }
            if (current == null) {
                diagnostics.append("${label}_notification_gone_before_work=true\n")
                throw AssertionError(
                    "$label: 工作尚未完成（vector_count=${lastProbe.imageCount}，" +
                        "matched=${matched.size}/${expectedSourceIds.size}）时 $NOTIFICATION_ID 通知已消失",
                )
            }
            assertIndexNotificationContract(current, "$label(等待工作)")
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError(
                    "$label: 等待真实图片向量落库超时（${timeoutMs}ms）；vector_count=${lastProbe.imageCount}，" +
                        "persisted=${lastProbe.imageSourceIds}，expected=$expectedSourceIds；通知=$lastNotificationDescribe",
                )
            }
            Thread.sleep(100)
        }
    }

    /**
     * 等待任务自然结束（active=false 且非 paused）并确认通知被撤掉。
     * 用于验证通知不仅在启动瞬间存在，也会在结束/停止后撤掉。
     */
    private fun awaitCompletionAndNotificationGone(
        manager: Any,
        label: String,
        timeoutMs: Long,
        minimumPersisted: Long,
        requiredSourceIds: Set<String>,
        diagnostics: StringBuilder,
    ): VectorProbe {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastStatus: Map<String, Any?>? = null
        var lastProbe = VectorProbe(0L, 0L, emptySet(), 0L)
        while (true) {
            lastProbe = probePersistedImageVectors()
            lastStatus = callStatus(manager, "index.status")
            val active = lastStatus["active"] as? Boolean
            val paused = requireBool(lastStatus, "paused", "$label.index.status")
            val requiredPresent = requiredSourceIds.all { it in lastProbe.imageSourceIds }
            if (active == false && !paused && lastProbe.imageCount >= minimumPersisted && requiredPresent) {
                diagnostics.append(
                    "${label}_completed=true,vector_count=${lastProbe.imageCount}," +
                        "source_ids=${lastProbe.imageSourceIds}\n",
                )
                awaitNoIndexNotification(20_000, "$label(结束撤掉)")
                diagnostics.append("${label}_notification_removed_after_finish=true\n")
                return lastProbe
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                diagnostics.append("${label}_completion_timeout=true\n")
                throw AssertionError(
                    "$label: 等待任务自然结束超时（${timeoutMs}ms）；status=$lastStatus，" +
                        "vector_count=${lastProbe.imageCount}（至少需要 $minimumPersisted），" +
                        "required_missing=${requiredSourceIds - lastProbe.imageSourceIds}，" +
                        "active=${describeActiveNotifications()}",
                )
            }
            Thread.sleep(100)
        }
    }

    /**
     * 等待 JobScheduler 工作期间出现通知；若任务已经真实工作并结束但仍从未出现通知，立即给出明确 RED。
     */
    private fun awaitJobNotificationWithWork(
        manager: Any,
        expectedNewSourceIds: Set<String>,
        timeoutMs: Long,
        label: String,
        diagnostics: StringBuilder,
    ): StatusBarNotification {
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + timeoutMs
        var lastProbe = VectorProbe(0L, 0L, emptySet(), 0L)
        var lastStatus: Map<String, Any?>? = null
        while (true) {
            val found = activeIndexNotification()
            if (found != null) {
                diagnostics.append("${label}_notification_found=true,after_ms=${SystemClock.elapsedRealtime() - startedAt}\n")
                diagnostics.append("${label}_notification=${describeIndexNotification(found)}\n")
                return found
            }
            lastProbe = probePersistedImageVectors()
            @Suppress("UNCHECKED_CAST")
            lastStatus = call(manager, "index.status")
            val active = lastStatus["active"] as? Boolean
            val paused = lastStatus["paused"] as? Boolean
            val matched = expectedNewSourceIds.intersect(lastProbe.imageSourceIds)
            if (paused == true) {
                throw AssertionError("$label: JobScheduler 任务意外处于 paused=true；status=$lastStatus")
            }
            if (active == false && matched.isNotEmpty()) {
                diagnostics.append("${label}_notification_never_observed=true\n")
                diagnostics.append("${label}_active=${describeActiveNotifications()}\n")
                diagnostics.append("${label}_status=$lastStatus\n")
                throw AssertionError(
                    "$label: JobScheduler 已真实完成工作（持久化图片向量=${lastProbe.imageCount}，" +
                        "匹配新图=${matched.size}/${expectedNewSourceIds.size}，source_ids=$matched），" +
                        "但工作期间从未在 NotificationManager.activeNotifications 找到 " +
                        "channel=$CHANNEL_ID id=$NOTIFICATION_ID 通知；当前 active=${describeActiveNotifications()}",
                )
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                diagnostics.append("${label}_notification_timeout=true\n")
                diagnostics.append("${label}_active=${describeActiveNotifications()}\n")
                diagnostics.append("${label}_status=$lastStatus\n")
                throw AssertionError(
                    "$label: 等待 JobScheduler 工作期间通知超时（${timeoutMs}ms）；" +
                        "vector_count=${lastProbe.imageCount}，matched_new=${matched.size}/${expectedNewSourceIds.size}，" +
                        "active=${describeActiveNotifications()}，status=$lastStatus",
                )
            }
            Thread.sleep(100)
        }
    }

    private fun resetIndex(manager: Any) {
        callStatus(manager, "index.pause")
        runCatching { targetContext.stopService(Intent(targetContext, IndexJobsService::class.java)) }
        Thread.sleep(300)
        callStatus(manager, "index.clear")
        notificationManager.cancel(NOTIFICATION_ID)
        awaitNoIndexNotification(5_000, "reset")
    }

    private fun cleanup(
        manager: Any?,
        fixtures: List<Uri>,
        prefix: String,
        diagnostics: StringBuilder,
        diagName: String,
        label: String,
    ) {
        try {
            manager?.let { active ->
                runCatching {
                    call(active, "index.pause")
                    call(
                        active,
                        "index.configure",
                        mapOf(
                            "enabled_sources" to listOf("image"),
                            "auto_incremental" to false,
                            "batch_size" to 1,
                        ),
                    )
                }
            }
            for (uri in fixtures) deleteUri(uri)
            diagnostics.append("cleanup_fixtures_remaining=${mediaFixtureCount(prefix)}\n")
            runCatching { targetContext.stopService(Intent(targetContext, IndexJobsService::class.java)) }
            manager?.let { active ->
                runCatching { call(active, "index.clear") }
            }
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (error: Throwable) {
            diagnostics.append("cleanup_error=${error.javaClass.name}: ${error.message}\n")
        } finally {
            writeDiagnostic(diagName, diagnostics.toString())
        }
    }

    // 独立行为验收 1：用户 index.sync 手动前台服务通知 + 暂停撤掉 + 结束撤掉。
    fun testManualSyncForegroundNotification() {
        assertEmulatorOnly()
        val diagnostics = StringBuilder()
        diagnostics.append("status=running\n")
        diagnostics.append("method=manual_sync\n")
        diagnostics.append("token=$runToken\n")
        val prefix = "offline-index-notify-manual-$runToken-"
        val fixtures = ArrayList<Uri>()
        val expectedSourceIds = ArrayList<String>()
        var manager: Any? = null
        var failure: Throwable? = null
        try {
            assertDeviceReady()
            manager = newManager()
            resetIndex(manager)
            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to false,
                    "batch_size" to 1,
                    "charging_only" to false,
                    "low_battery_pause" to false,
                ),
            )
            val baseline = probePersistedImageVectors()
            diagnostics.append("baseline_image_vectors=${baseline.imageCount}\n")
            assertEquals("index.clear 后独立探针应看到 0 条图片向量", 0L, baseline.imageCount)
            for (index in 0 until 3) {
                val name = "$prefix$index.png"
                val uri = insertSyntheticImage(name, syntheticPng(index))
                fixtures.add(uri)
                expectedSourceIds.add(resolveFixtureSourceId(uri, name))
            }
            awaitMediaFixtures(prefix, 3, 15_000)
            diagnostics.append("fixtures_inserted=3,expected_source_ids=${expectedSourceIds.joinToString(",")}\n")

            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 3))
            val notification = awaitIndexNotification(manager, 30_000, "manual_sync", diagnostics)
            assertIndexNotificationContract(notification, "manual_sync")
            val serviceDump = serviceDump()
            val hasForegroundService = serviceDump.contains("IndexJobsService")
            diagnostics.append("manual_sync_has_index_service=$hasForegroundService\n")
            assertTrue(
                "手动 index.sync 工作期间应运行 IndexJobsService 前台服务；dumpsys=$serviceDump",
                hasForegroundService,
            )
            awaitWorkWhileNotificationPresent(
                expectedSourceIds.toSet(),
                1,
                60_000,
                "manual_sync",
                diagnostics,
            )
            val pauseTarget = awaitIndexNotification(manager, 5_000, "manual_sync_pause_target", diagnostics)
            val pauseAction = (pauseTarget.notification.actions ?: emptyArray())
                .firstOrNull { it.title?.toString()?.contains("暂停") == true }
                ?: throw AssertionError("手动同步通知缺少「暂停」操作：${describeIndexNotification(pauseTarget)}")
            pauseAction.actionIntent.send()
            diagnostics.append("manual_sync_pause_action_sent=true\n")
            awaitStatus(manager, 15_000, "manual_sync 暂停状态") { status ->
                requireBool(status, "paused", "index.status") &&
                    requireString(status, "state", "index.status") == "paused"
            }
            awaitNoIndexNotification(15_000, "manual_sync(暂停撤掉)")
            diagnostics.append("manual_sync_pause_notification_removed=true\n")

            // 暂停撤掉后再跑一次有限任务，验证自然结束后通知也撤掉。
            callStatus(manager, "index.clear")
            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to false,
                    "batch_size" to 1,
                    "charging_only" to false,
                    "low_battery_pause" to false,
                ),
            )
            notificationManager.cancel(NOTIFICATION_ID)
            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 1))
            val finishNotification = awaitIndexNotification(manager, 30_000, "manual_finish", diagnostics)
            assertIndexNotificationContract(finishNotification, "manual_finish")
            awaitCompletionAndNotificationGone(
                manager,
                "manual_finish",
                90_000,
                1L,
                emptySet(),
                diagnostics,
            )
            diagnostics.append("manual_sync_verified=true\n")
            diagnostics.append("status=ok\n")
            Log.i(TAG, "Manual sync notification behavior verified")
        } catch (error: Throwable) {
            failure = error
            diagnostics.append("status=failed\n")
            diagnostics.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostics.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
        } finally {
            cleanup(manager, fixtures, prefix, diagnostics, "manual-result.txt", "manual_sync")
        }
        if (failure != null) {
            throw AssertionError("手动同步通知行为验收失败：${failure.message}", failure)
        }
    }

    // 独立行为验收 2：自动/恢复 JobScheduler 工作期间通知 + 结束撤掉。
    fun testAutomaticAndRecoveryJobNotification() {
        assertEmulatorOnly()
        val diagnostics = StringBuilder()
        diagnostics.append("status=running\n")
        diagnostics.append("method=auto_recovery_job\n")
        diagnostics.append("token=$runToken\n")
        val prefix = "offline-index-notify-job-$runToken-"
        val fixtures = ArrayList<Uri>()
        val expectedSourceIds = ArrayList<String>()
        var manager: Any? = null
        var failure: Throwable? = null
        try {
            assertDeviceReady()
            manager = newManager()
            resetIndex(manager)
            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to false,
                    "batch_size" to 1,
                    "charging_only" to false,
                    "low_battery_pause" to false,
                ),
            )
            val baseline = probePersistedImageVectors()
            diagnostics.append("baseline_image_vectors=${baseline.imageCount}\n")
            assertEquals("index.clear 后独立探针应看到 0 条图片向量", 0L, baseline.imageCount)
            for (index in 0 until 3) {
                val name = "$prefix$index.png"
                val uri = insertSyntheticImage(name, syntheticPng(index))
                fixtures.add(uri)
                expectedSourceIds.add(resolveFixtureSourceId(uri, name))
            }
            awaitMediaFixtures(prefix, 3, 15_000)
            diagnostics.append("fixtures_inserted=3,expected_source_ids=${expectedSourceIds.joinToString(",")}\n")

            // ── 恢复路径：sync 后立即 pause 保留 active 状态，再 resume 仅调度 JobScheduler。
            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 3))
            val paused = callStatus(manager, "index.pause")
            assertTrue("index.pause 后 paused 应为 true", requireBool(paused, "paused", "index.pause"))
            awaitNoIndexNotification(15_000, "recovery_setup_pause")
            awaitNoIndexService(20_000, "recovery_setup_pause")
            Thread.sleep(500)
            val beforeResume = probePersistedImageVectors()
            diagnostics.append("recovery_before_resume_vectors=${beforeResume.imageCount}\n")
            val recoveryNewIds = expectedSourceIds.filter { it !in beforeResume.imageSourceIds }.toSet()
            assertTrue(
                "恢复路径需要至少一张尚未索引的合成图，实际 before=$beforeResume expected=$expectedSourceIds",
                recoveryNewIds.isNotEmpty(),
            )
            val resumed = callStatus(manager, "index.resume")
            assertFalse("index.resume 后 paused 应为 false", requireBool(resumed, "paused", "index.resume"))
            diagnostics.append("recovery_resumed=true\n")
            val recoveryNotification = awaitJobNotificationWithWork(
                manager,
                recoveryNewIds,
                120_000,
                "recovery_job",
                diagnostics,
            )
            assertIndexNotificationContract(recoveryNotification, "recovery_job")
            val recoveryServices = serviceDump()
            val recoveryHasForeground = recoveryServices.contains("IndexJobsService")
            diagnostics.append("recovery_has_index_service=$recoveryHasForeground\n")
            assertFalse(
                "恢复 JobScheduler 阶段不应依赖 IndexJobsService 前台服务；dumpsys=$recoveryServices",
                recoveryHasForeground,
            )
            awaitWorkWhileNotificationPresent(
                recoveryNewIds,
                1,
                90_000,
                "recovery_job",
                diagnostics,
            )
            awaitCompletionAndNotificationGone(
                manager,
                "recovery_job",
                120_000,
                3L,
                expectedSourceIds.toSet(),
                diagnostics,
            )
            diagnostics.append("recovery_job_verified=true\n")

            // ── 自动增量路径：仅插入新图，不调用 index.sync，由 ContentObserver -> JobScheduler 工作。
            val autoBaseline = probePersistedImageVectors()
            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to true,
                    "batch_size" to 1,
                    "charging_only" to false,
                    "low_battery_pause" to false,
                ),
            )
            val autoSourceIds = ArrayList<String>()
            for (index in 0 until 2) {
                val name = "${prefix}auto$index.png"
                val uri = insertSyntheticImage(name, syntheticPng(index + 3))
                fixtures.add(uri)
                autoSourceIds.add(resolveFixtureSourceId(uri, name))
            }
            awaitMediaFixtures(prefix, 5, 15_000)
            diagnostics.append("auto_fixtures_inserted=2,expected_source_ids=${autoSourceIds.joinToString(",")}\n")
            val autoNotification = awaitJobNotificationWithWork(
                manager,
                autoSourceIds.toSet(),
                120_000,
                "auto_job",
                diagnostics,
            )
            assertIndexNotificationContract(autoNotification, "auto_job")
            val autoServices = serviceDump()
            val autoHasForeground = autoServices.contains("IndexJobsService")
            diagnostics.append("auto_has_index_service=$autoHasForeground\n")
            assertFalse(
                "自动增量 JobScheduler 阶段不应依赖 IndexJobsService 前台服务；dumpsys=$autoServices",
                autoHasForeground,
            )
            awaitWorkWhileNotificationPresent(
                autoSourceIds.toSet(),
                1,
                90_000,
                "auto_job",
                diagnostics,
            )
            awaitCompletionAndNotificationGone(
                manager,
                "auto_job",
                120_000,
                autoBaseline.imageCount + autoSourceIds.size,
                autoSourceIds.toSet(),
                diagnostics,
            )
            diagnostics.append("auto_job_verified=true\n")
            diagnostics.append("status=ok\n")
            Log.i(TAG, "Automatic and recovery JobScheduler notification behavior verified")
        } catch (error: Throwable) {
            failure = error
            diagnostics.append("status=failed\n")
            diagnostics.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostics.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
            diagnostics.append("active_notifications=${describeActiveNotifications()}\n")
            val schedulerDump = runCatching { runShell("dumpsys jobscheduler") }
                .getOrElse { "err:${it.message}" }
                .lineSequence()
                .filter { it.contains("IndexJobsJobService") || it.contains("JOB #") }
                .take(40)
                .joinToString(" | ")
            diagnostics.append("index_jobscheduler_dump=$schedulerDump\n")
        } finally {
            cleanup(manager, fixtures, prefix, diagnostics, "job-result.txt", "auto_recovery_job")
        }
        if (failure != null) {
            throw AssertionError("自动/恢复 JobScheduler 通知行为验收失败：${failure.message}", failure)
        }
    }

    companion object {
        private const val TAG = "OfflineIndexNotify"
        private const val TARGET_PACKAGE = "io.github.djasdh.hermes_go"
        private const val EMBEDDING_MODEL_FILE = "embeddinggemma-2-740m-litert-lm.litertlm"
        private const val MODEL_BYTES = 484622336L
        private const val CHANNEL_ID = "hermes_offline_index"
        private const val NOTIFICATION_ID = 4720
        private val SOURCE_IDS = listOf(
            "image",
            "video",
            "audio",
            "contact",
            "calendar",
            "notification",
            "annotation",
        )
    }
}
