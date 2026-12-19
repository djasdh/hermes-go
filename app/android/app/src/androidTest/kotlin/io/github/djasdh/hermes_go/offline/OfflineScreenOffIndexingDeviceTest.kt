package io.github.djasdh.hermes_go.offline

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.UUID

/**
 * 独立真实模型验收：真实模拟器电源键息屏，确认 !PowerManager.isInteractive，
 * 在未唤醒前验证至少 2 张指定新图已完成持久化，再恢复屏幕。
 *
 * 不复用/不改动 CH49 与既有真实模型断言。测试线程不使用 WakeLock、不保持屏幕常亮；
 * 轮询只读取 PowerManager 状态与只读 SQLite OPEN_READONLY 数据库，不阻断设备息屏。
 * 仅允许在隔离模拟器运行真实权重；不修改生产代码、不向仓库加入模型文件。
 */
@Suppress("DEPRECATION")
class OfflineScreenOffIndexingDeviceTest : InstrumentationTestCase() {
    private val targetContext: Context get() = instrumentation.targetContext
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
            "仅允许在隔离模拟器运行息屏建库验收，拒绝真机：fingerprint=$fingerprint hardware=$hardware product=$product model=$model",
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

    private fun writeDiagnostic(name: String, content: String) {
        try {
            val dir = File(targetContext.filesDir, "offline-real-model").apply { mkdirs() }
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
        )
        val base = colors[index % colors.size]
        val accent = colors[(index + 1) % colors.size]
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val on = when (index % 3) {
                    0 -> true
                    1 -> ((x / 8 + y / 8) % 2 == 0)
                    else -> ((x + y) % 16 < 8)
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

    /**
     * 实际 MediaStore 图片的 source_id 格式：`image:<volume>:<MediaStore _id>`。
     * 直接按真实外部卷与数字 ID 解析，避免硬编码卷名。
     */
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

    /** 只读 OPEN_READONLY 读取持久化 phone-vectors.db，不经过 OfflineManagement，也不修改运行库。 */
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

    private fun awaitAtLeastFixtureSourceIds(
        expectedSourceIds: Set<String>,
        minimum: Int,
        timeoutMs: Long,
        description: String,
        diagnostics: StringBuilder,
    ): VectorProbe {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val probe = probePersistedImageVectors()
            val persistedExpected = expectedSourceIds.intersect(probe.imageSourceIds)
            if (persistedExpected.size >= minimum) {
                diagnostics.append(
                    "$description=persisted_fixture_ids=${persistedExpected.size}," +
                        "expected=$expectedSourceIds,persisted=$persistedExpected," +
                        "total_image=${probe.imageCount},distinct=${probe.distinctImageSources}\n",
                )
                return probe
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                val detail = "等待 $description 超时（${timeoutMs}ms）：至少需要 $minimum 张指定新图持久化，" +
                    "实际=${persistedExpected.size}（$persistedExpected），期望=$expectedSourceIds"
                diagnostics.append("$description=TIMEOUT $detail\n")
                throw AssertionError(detail)
            }
            Thread.sleep(250)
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

    private fun runShell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            input.bufferedReader().use { it.readText() }
        }
    }

    /**
     * 恢复交互屏幕；不使用 WakeLock 或 FLAG_KEEP_SCREEN_ON。
     * 测试轮询运行在 instrumentation 线程，不占 UI 主线程，也不会阻止设备进入息屏。
     */
    private fun ensureInteractiveScreen(reason: String, diagnostics: StringBuilder) {
        val powerManager = targetContext.getSystemService(PowerManager::class.java)
        if (!powerManager.isInteractive) {
            diagnostics.append("wake_screen_$reason=1\n")
            runShell("input keyevent KEYCODE_WAKEUP")
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!powerManager.isInteractive && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
            }
        }
        try {
            runShell("wm dismiss-keyguard")
        } catch (error: Throwable) {
            diagnostics.append("dismiss_keyguard_${reason}_error=${error.javaClass.name}: ${error.message}\n")
        }
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!powerManager.isInteractive && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100)
        }
        diagnostics.append("screen_interactive_${reason}=${powerManager.isInteractive}\n")
        assertTrue("无法使屏幕恢复为交互状态（$reason）", powerManager.isInteractive)
    }

    private fun turnOffScreenWithPowerKey(diagnostics: StringBuilder) {
        val powerManager = targetContext.getSystemService(PowerManager::class.java)
        assertTrue("发送电源键前屏幕应为交互状态", powerManager.isInteractive)
        runShell("input keyevent KEYCODE_POWER")
        diagnostics.append("power_key_sent=1\n")
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (powerManager.isInteractive && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100)
        }
        diagnostics.append("interactive_after_power=${powerManager.isInteractive}\n")
        assertFalse(
            "真实模拟器电源键后 PowerManager.isInteractive 必须为 false",
            powerManager.isInteractive,
        )
    }

    /**
     * 独立真实模型验收：真实电源键息屏后，在未唤醒前直接只读 SQLite 检查至少 2 张
     * 本次指定新图的精确 source_id 已有持久化非空向量；最后恢复屏幕并清理测试数据。
     */
    fun testRealModelIndexesAtLeastTwoImagesWhileScreenOff() {
        assertEmulatorOnly()
        val modelFile = modelFile()
        val prefix = "offline-screen-off-$runToken-"
        val fixtures = ArrayList<Uri>()
        val expectedSourceIds = ArrayList<String>(3)
        var manager: Any? = null
        val diagnostics = StringBuilder()
        val powerManager = targetContext.getSystemService(PowerManager::class.java)
        diagnostics.append("status=running\n")
        diagnostics.append("token=$runToken\n")
        diagnostics.append("prefix=$prefix\n")
        diagnostics.append("initial_interactive=${powerManager.isInteractive}\n")
        diagnostics.append("database_path=${targetContext.getDatabasePath("phone-vectors.db").absolutePath}\n")
        var failure: Throwable? = null
        try {
            assertModelReady(modelFile)
            assertEquals(
                "READ_MEDIA_IMAGES 运行时权限必须由测试脚本预先授予",
                PackageManager.PERMISSION_GRANTED,
                targetContext.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES),
            )
            ensureInteractiveScreen("initial", diagnostics)
            manager = newManager()
            callStatus(manager, "index.clear")
            val baseline = probePersistedImageVectors()
            diagnostics.append("baseline_image_vectors=${baseline.imageCount}\n")
            assertEquals("index.clear 后只读探针应看到 0 条图片向量", 0L, baseline.imageCount)
            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to false,
                    "batch_size" to 1,
                ),
            )
            for (index in 0 until 3) {
                val name = "$prefix$index.png"
                val uri = insertSyntheticImage(name, syntheticPng(index))
                fixtures.add(uri)
                expectedSourceIds.add(resolveFixtureSourceId(uri, name))
            }
            awaitMediaFixtures(prefix, 3, 15_000)
            diagnostics.append("expected_fixture_source_ids=${expectedSourceIds.joinToString(",")}\n")
            diagnostics.append("fixtures_visible=${mediaFixtureCount(prefix)}\n")

            // 真实电源键息屏并确认 !isInteractive；此后测试线程只轮询状态与只读数据库。
            turnOffScreenWithPowerKey(diagnostics)
            assertFalse("息屏后 PowerManager.isInteractive 必须为 false", powerManager.isInteractive)

            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 3))
            val probe = awaitAtLeastFixtureSourceIds(
                expectedSourceIds.toSet(),
                2,
                180_000,
                "screen_off_two_fixture_source_ids",
                diagnostics,
            )
            val persistedFixtureCount = expectedSourceIds.count { it in probe.imageSourceIds }
            diagnostics.append("screen_off_persisted_fixture_count=$persistedFixtureCount\n")
            assertFalse(
                "验证持久化结果时设备必须仍未唤醒（isInteractive=false）",
                powerManager.isInteractive,
            )
            assertTrue(
                "未唤醒前数据库至少应有 2 张指定新图的持久化向量：实际=$persistedFixtureCount，" +
                    "期望=$expectedSourceIds，持久化=$probe.imageSourceIds",
                persistedFixtureCount >= 2,
            )
            assertTrue(
                "未唤醒前持久化图片向量总数至少为 2：实际=${probe.imageCount}",
                probe.imageCount >= 2L,
            )
            diagnostics.append("screen_off_verified=true\n")
            diagnostics.append("status=ok\n")
            Log.i(TAG, "Screen-off indexing ok: persisted=$persistedFixtureCount probe=$probe")
        } catch (error: Throwable) {
            failure = error
            diagnostics.append("status=failed\n")
            diagnostics.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostics.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
        } finally {
            try {
                ensureInteractiveScreen("restore", diagnostics)
            } catch (restoreError: Throwable) {
                diagnostics.append("screen_restore_error=${restoreError.javaClass.name}: ${restoreError.message}\n")
                if (failure == null) failure = restoreError else failure.addSuppressed(restoreError)
            }
            for (uri in fixtures) deleteUri(uri)
            val activeManager = manager
            if (activeManager != null) {
                runCatching { call(activeManager, "index.pause") }
                runCatching { call(activeManager, "index.clear") }
            }
            diagnostics.append("cleanup_fixtures_remaining=${mediaFixtureCount(prefix)}\n")
            diagnostics.append("final_interactive=${powerManager.isInteractive}\n")
            writeDiagnostic("screen-off-result.txt", diagnostics.toString())
        }
        if (failure != null) {
            throw AssertionError("息屏建库黑盒失败：${failure.message}", failure)
        }
    }

    companion object {
        private const val TAG = "OfflineScreenOff"
        private const val TARGET_PACKAGE = "io.github.djasdh.hermes_go"
        private const val EMBEDDING_MODEL_FILE = "embeddinggemma-2-740m-litert-lm.litertlm"
        private const val MODEL_BYTES = 484622336L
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
