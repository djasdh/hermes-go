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
import android.os.SystemClock
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import android.util.Log
import io.github.djasdh.hermes_go.offline.models.EmbeddingModel
import io.github.djasdh.hermes_go.offline.models.EmbeddingModelConfig
import io.github.djasdh.hermes_go.offline.models.ImageInput
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 真实 embedding 权重与真实 MediaStore 图片的黑盒验收（独立于 CH41–52 的无权重探针）。
 *
 * 使用真实应用 Context（而非无权重 ContextWrapper），要求权重已由测试脚本通过
 * adb 推入模拟器并放到生产路径：
 *   files/models/embeddinggemma-2-740m-litert-lm.litertlm
 *
 * `testCpuModelCapability` 只验证模拟器 CPU 是否能加载并运行真实模型。
 * `testRealModelHomeIndexPauseResumeIncremental` 通过反射调用 OfflineManagement，
 * 在单个 instrumentation 进程内用 shell 发送 Home，再由测试直接读取持久化的
 * phone-vectors.db 统计图片向量数量，避免 instrumentation 退出导致进程回收误判。
 *
 * 仅允许在隔离模拟器运行；不修改生产代码、不写入仓库模型文件。
 */
@Suppress("DEPRECATION")
class OfflineRealModelDeviceTest : InstrumentationTestCase() {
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
            "仅允许在隔离模拟器运行真实模型验收，拒绝真机：fingerprint=$fingerprint hardware=$hardware product=$product model=$model",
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
        assertTrue("缺少真实模型权重：${file.absolutePath}（应由 real_model_probe.py 推入模拟器）", file.isFile)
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
            0xFFE53935.toInt(), // red
            0xFF43A047.toInt(), // green
            0xFF1E88E5.toInt(), // blue
            0xFFFDD835.toInt(), // yellow
            0xFF00ACC1.toInt(), // cyan
            0xFF8E24AA.toInt(), // purple
            0xFFFB8C00.toInt(), // orange (incremental)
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

    /**
     * 实际 MediaStore 图片的 source_id 格式由 MediaLibrary/MediaIds 固定为
     * `image:<volume>:<MediaStore _id>`（API 29+ volume 来自 MediaStore.getExternalVolumeNames()，
     * 模拟器通常为 `external_primary`）。这里直接查询真实 MediaStore 卷与数字 ID，避免硬编码卷名。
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

    private data class VectorProbe(
        val imageCount: Long,
        val distinctImageSources: Long,
        val imageSourceIds: Set<String>,
        val databaseBytes: Long,
    )

    /**
     * 独立只读探针：以 SQLiteDatabase.OPEN_READONLY 直接读取持久化 phone-vectors.db，
     * 不经过 OfflineManagement 接口，也不修改运行中的向量库。
     * 图片向量必须具有 source_type='image'、正维度与非空向量 BLOB 才计入精确集合。
     */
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

    private fun awaitPersistedImageVectors(
        minCount: Long,
        timeoutMs: Long,
        description: String,
        diagnostics: StringBuilder,
    ): VectorProbe {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val probe = probePersistedImageVectors()
            if (probe.imageCount >= minCount) {
                diagnostics.append(
                    "$description=image=${probe.imageCount},distinct=${probe.distinctImageSources}," +
                        "nonempty_source_ids=${probe.imageSourceIds.size},bytes=${probe.databaseBytes}\n",
                )
                return probe
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                val detail = "等待 $description 超时（${timeoutMs}ms）：需要图片向量 >= $minCount，实际 $probe"
                diagnostics.append("$description=TIMEOUT $detail\n")
                throw AssertionError(detail)
            }
            Thread.sleep(250)
        }
    }

    private fun awaitFixtureSourceIds(
        expectedSourceIds: Set<String>,
        timeoutMs: Long,
        description: String,
        diagnostics: StringBuilder,
    ): VectorProbe {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val probe = probePersistedImageVectors()
            val missing = expectedSourceIds - probe.imageSourceIds
            if (missing.isEmpty()) {
                diagnostics.append(
                    "$description=exact_source_ids_ok,expected=${expectedSourceIds.size}," +
                        "persisted_fixture_ids=${expectedSourceIds.intersect(probe.imageSourceIds).size}," +
                        "total_image=${probe.imageCount},distinct=${probe.distinctImageSources}\n",
                )
                return probe
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                val detail = "等待 $description 超时（${timeoutMs}ms）：缺少持久化 source_id=$missing；" +
                    "期望=$expectedSourceIds；实际非空图片 source_id=${probe.imageSourceIds}"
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
        for ((index, value) in sources.withIndex()) {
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

    private fun sendHome(diagnostics: StringBuilder) {
        val output = runShell("input keyevent KEYCODE_HOME")
        Thread.sleep(500)
        val activities = try {
            runShell("dumpsys activity activities")
        } catch (error: Throwable) {
            diagnostics.append("home_dumpsys_error=${error.javaClass.name}: ${error.message}\n")
            ""
        }
        val targetStillResumed = activities.lineSequence().any { line ->
            line.contains("ResumedActivity") && line.contains("$TARGET_PACKAGE/")
        }
        diagnostics.append("home_shell_output=${output.trim().replace("\n", "|")}\n")
        diagnostics.append("home_target_still_resumed=$targetStillResumed\n")
        assertFalse("发送 Home 后目标应用仍处于 ResumedActivity", targetStillResumed)
    }

    private fun appResultPath(name: String) = "files/offline-real-model/$name"

    // 诊断能力：使用真实权重与真实 LiteRT-LM CPU 运行时验证模拟器是否支持图片嵌入。
    fun testCpuModelCapability() {
        assertEmulatorOnly()
        val modelFile = modelFile()
        val diagnostic = StringBuilder()
        diagnostic.append("status=running\n")
        diagnostic.append("model_path=${modelFile.absolutePath}\n")
        diagnostic.append("started_at_ms=${System.currentTimeMillis()}\n")
        writeDiagnostic("cpu-capability.txt", diagnostic.toString())
        var model: EmbeddingModel? = null
        try {
            assertModelReady(modelFile)
            diagnostic.append("model_size_bytes=${modelFile.length()}\n")
            val config = EmbeddingModelConfig(
                modelPath = modelFile.absolutePath,
                dimensions = null,
                threads = 2,
                normalize = true,
            )
            model = EmbeddingModel(config)
            val loadStart = SystemClock.elapsedRealtime()
            val info = model.load()
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            diagnostic.append("model_id=${info.modelId}\n")
            diagnostic.append("model_version=${info.modelVersion}\n")
            diagnostic.append("backend=${info.backend}\n")
            diagnostic.append("modalities=${info.modalities.joinToString(",")}\n")
            diagnostic.append("supported_dimensions=${info.supportedDimensions.joinToString(",")}\n")
            diagnostic.append("file_size=${info.fileSize}\n")
            diagnostic.append("load_ms=$loadMs\n")
            val png = syntheticPng(0)
            val embedStart = SystemClock.elapsedRealtime()
            val result = model.embedImage(ImageInput(png, "image/png", 0))
            val embedWallMs = SystemClock.elapsedRealtime() - embedStart
            val norm = sqrt(result.vector.sumOf { (it * it).toDouble() })
            val finite = result.vector.all { it.isFinite() }
            val nonzero = result.vector.any { it != 0f }
            diagnostic.append("embed_wall_ms=$embedWallMs\n")
            diagnostic.append("embed_model_ms=${result.elapsedMs}\n")
            diagnostic.append("embed_dimensions=${result.dimensions}\n")
            diagnostic.append("embed_vector_size=${result.vector.size}\n")
            diagnostic.append("embed_norm=$norm\n")
            diagnostic.append("normalized=${result.normalized}\n")
            diagnostic.append("finite=$finite\n")
            diagnostic.append("nonzero=$nonzero\n")
            diagnostic.append("space_id=${result.spaceId}\n")
            assertEquals("模型后端必须为 CPU", "CPU", info.backend)
            assertTrue("模型未报告可用维度", info.supportedDimensions.isNotEmpty())
            assertTrue("图片嵌入维度无效：${result.dimensions}", result.dimensions > 0)
            assertEquals("向量长度应与维度一致", result.dimensions, result.vector.size)
            assertTrue("图片嵌入返回非有限值", finite)
            assertTrue("图片嵌入返回全零向量", nonzero)
            assertTrue("图片嵌入归一化标记应为 true", result.normalized)
            assertTrue("归一化向量范数偏离 1：$norm", abs(norm - 1.0) < 0.05)
            diagnostic.append("status=ok\n")
            Log.i(TAG, "CPU embedding capability ok loadMs=$loadMs embedMs=$embedWallMs dims=${result.dimensions}")
        } catch (error: Throwable) {
            diagnostic.append("status=failed\n")
            diagnostic.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostic.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
            throw AssertionError("CPU_MODEL_UNSUPPORTED: 真实权重无法在模拟器 CPU 运行：${error.message}", error)
        } finally {
            try {
                model?.unload()
                diagnostic.append("unloaded=true\n")
            } catch (error: Throwable) {
                diagnostic.append("unload_error=${error.javaClass.name}: ${error.message}\n")
            }
            writeDiagnostic("cpu-capability.txt", diagnostic.toString())
        }
    }

    // 关键黑盒：真实模型 + 6 张真实 MediaStore 合成图片 + 单 instrumentation 内 Home + 持久化向量探针。
    fun testRealModelHomeIndexPauseResumeIncremental() {
        assertEmulatorOnly()
        val modelFile = modelFile()
        val prefix = "offline-real-model-$runToken-"
        val fixtures = ArrayList<Uri>()
        val expectedInitialSourceIds = ArrayList<String>(6)
        var manager: Any? = null
        val diagnostics = StringBuilder()
        diagnostics.append("status=running\n")
        diagnostics.append("token=$runToken\n")
        diagnostics.append("prefix=$prefix\n")
        diagnostics.append("database_path=${targetContext.getDatabasePath("phone-vectors.db").absolutePath}\n")
        var failure: Throwable? = null
        try {
            assertModelReady(modelFile)
            assertEquals(
                "READ_MEDIA_IMAGES 运行时权限必须由测试脚本预先授予",
                PackageManager.PERMISSION_GRANTED,
                targetContext.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES),
            )
            manager = newManager()
            callStatus(manager, "index.clear")
            val baseline = probePersistedImageVectors()
            diagnostics.append("baseline_image_vectors=${baseline.imageCount}\n")
            diagnostics.append("baseline_distinct_sources=${baseline.distinctImageSources}\n")
            assertEquals("index.clear 后独立探针应看到 0 条图片向量", 0L, baseline.imageCount)

            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to false,
                    "batch_size" to 1,
                ),
            )
            for (index in 0 until 6) {
                val name = "$prefix$index.png"
                val uri = insertSyntheticImage(name, syntheticPng(index))
                fixtures.add(uri)
                expectedInitialSourceIds.add(resolveFixtureSourceId(uri, name))
            }
            awaitMediaFixtures(prefix, 6, 15_000)
            diagnostics.append("fixtures_inserted=6\n")
            diagnostics.append("fixtures_visible=${mediaFixtureCount(prefix)}\n")
            diagnostics.append("expected_initial_source_ids=${expectedInitialSourceIds.joinToString(",")}\n")

            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 1))
            sendHome(diagnostics)
            val afterHome = probePersistedImageVectors()
            diagnostics.append("after_home_image_vectors=${afterHome.imageCount}\n")
            val firstGrowth = awaitPersistedImageVectors(
                baseline.imageCount + 1L,
                180_000,
                "after_home_first_growth",
                diagnostics,
            )
            assertTrue("Home 后持久化图片向量未增长", firstGrowth.imageCount > baseline.imageCount)
            val firstFixtureMatches = expectedInitialSourceIds.toSet().intersect(firstGrowth.imageSourceIds)
            diagnostics.append("after_home_first_fixture_matches=${firstFixtureMatches.joinToString(",")}\n")
            assertTrue(
                "Home 后首条增长必须来自本次 6 张合成图片的 source_id（实际增长来源=" +
                    "${(firstGrowth.imageSourceIds - baseline.imageSourceIds)}，期望 fixture=${expectedInitialSourceIds}）",
                firstFixtureMatches.isNotEmpty(),
            )

            val paused = callStatus(manager, "index.pause")
            assertTrue("index.pause 后 paused 应为 true", requireBool(paused, "paused", "index.pause"))
            Thread.sleep(500)
            val pausedProbe = probePersistedImageVectors()
            diagnostics.append("paused_image_vectors=${pausedProbe.imageCount}\n")
            Thread.sleep(1500)
            val pausedLater = probePersistedImageVectors()
            diagnostics.append("paused_after_wait_image_vectors=${pausedLater.imageCount}\n")
            assertEquals("暂停期间持久化图片向量不应继续增长", pausedProbe.imageCount, pausedLater.imageCount)
            assertEquals(
                "暂停期间持久化图片来源不应变化",
                pausedProbe.imageSourceIds,
                pausedLater.imageSourceIds,
            )

            val resumed = callStatus(manager, "index.resume")
            assertFalse("index.resume 后 paused 应为 false", requireBool(resumed, "paused", "index.resume"))
            callStatus(manager, "index.sync", mapOf("sources" to listOf("image"), "limit" to 16))
            val allSix = awaitPersistedImageVectors(
                baseline.imageCount + 6L,
                300_000,
                "resume_all_six",
                diagnostics,
            )
            assertTrue("恢复后 6 张系统图片向量应全部持久化，实际 $allSix", allSix.imageCount >= baseline.imageCount + 6L)
            assertTrue("恢复后应有至少 6 个独立图片来源，实际 $allSix", allSix.distinctImageSources >= 6L)
            val allSixExact = awaitFixtureSourceIds(
                expectedInitialSourceIds.toSet(),
                120_000,
                "resume_exact_six_fixture_source_ids",
                diagnostics,
            )
            assertTrue(
                "恢复后 6 张 fixture 的 source_id 必须都有持久化向量：缺少=" +
                    "${expectedInitialSourceIds.toSet() - allSixExact.imageSourceIds}",
                allSixExact.imageSourceIds.containsAll(expectedInitialSourceIds),
            )
            diagnostics.append("all_six_verified=true\n")

            callStatus(
                manager,
                "index.configure",
                mapOf(
                    "enabled_sources" to listOf("image"),
                    "auto_incremental" to true,
                    "batch_size" to 1,
                ),
            )
            val incrementalName = "${prefix}incremental.png"
            val incrementalUri = insertSyntheticImage(incrementalName, syntheticPng(6))
            fixtures.add(incrementalUri)
            val incrementalSourceId = resolveFixtureSourceId(incrementalUri, incrementalName)
            diagnostics.append("expected_incremental_source_id=$incrementalSourceId\n")
            awaitMediaFixtures(prefix, 7, 15_000)
            val seven = awaitPersistedImageVectors(
                baseline.imageCount + 7L,
                180_000,
                "auto_incremental_seventh",
                diagnostics,
            )
            assertTrue("自动增量未产生第 7 条图片向量，实际 $seven", seven.imageCount >= baseline.imageCount + 7L)
            val expectedAllSourceIds = expectedInitialSourceIds + incrementalSourceId
            val sevenExact = awaitFixtureSourceIds(
                expectedAllSourceIds.toSet(),
                120_000,
                "incremental_exact_seven_fixture_source_ids",
                diagnostics,
            )
            assertTrue(
                "自动增量第 7 张 fixture 的 source_id 必须有持久化向量：期望=$incrementalSourceId，实际=${sevenExact.imageSourceIds}",
                sevenExact.imageSourceIds.contains(incrementalSourceId),
            )
            val finalProbe = probePersistedImageVectors()
            val persistedFixtureIds = expectedAllSourceIds.filter { it in finalProbe.imageSourceIds }
            diagnostics.append("final_image_vectors=${finalProbe.imageCount}\n")
            diagnostics.append("final_distinct_sources=${finalProbe.distinctImageSources}\n")
            diagnostics.append("final_fixture_source_ids_persisted=${persistedFixtureIds.joinToString(",")}\n")
            diagnostics.append("final_fixture_source_ids_missing=${(expectedAllSourceIds.toSet() - finalProbe.imageSourceIds).joinToString(",")}\n")
            diagnostics.append("final_database_bytes=${finalProbe.databaseBytes}\n")
            assertTrue("持久化数据库文件应非空", finalProbe.databaseBytes > 0L)
            diagnostics.append("status=ok\n")
            Log.i(TAG, "Real model blackbox ok: $finalProbe")
        } catch (error: Throwable) {
            failure = error
            diagnostics.append("status=failed\n")
            diagnostics.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostics.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
        } finally {
            for (uri in fixtures) deleteUri(uri)
            val activeManager = manager
            if (activeManager != null) {
                runCatching { call(activeManager, "index.pause") }
                runCatching { call(activeManager, "index.clear") }
            }
            diagnostics.append("cleanup_fixtures_remaining=${mediaFixtureCount(prefix)}\n")
            writeDiagnostic("blackbox-result.txt", diagnostics.toString())
        }
        if (failure != null) {
            throw AssertionError("真实模型索引黑盒失败：${failure.message}", failure)
        }
    }

    companion object {
        private const val TAG = "OfflineRealModel"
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
