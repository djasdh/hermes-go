package io.github.djasdh.hermes_go.offline

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import android.util.Log
import io.github.djasdh.hermes_go.offline.actions.PhoneActions
import io.github.djasdh.hermes_go.offline.actions.SearchActions
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 独立真实模型验收：向 MediaStore.Audio 插入一段合成 5 秒 WAV，通过生产
 * SearchActions 的 `vectors.sync` 同步 audio 来源，直接只读检查
 * `phone-vectors.db` 中存在该录音的非空持久化向量，并通过生产资源回查验证
 * 向量引用可解析回该录音。
 *
 * 仅允许在隔离模拟器运行；需要真实权重已位于应用私有模型路径；不修改生产代码。
 */
@Suppress("DEPRECATION")
class OfflineAudioWavSearchDeviceTest : InstrumentationTestCase() {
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
            "仅允许在隔离模拟器运行动作音频验收，拒绝真机：fingerprint=$fingerprint hardware=$hardware product=$product model=$model",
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
        assertTrue("缺少真实模型权重：${file.absolutePath}（需提前推入模拟器）", file.isFile)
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

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    /** 合成 5 秒、16 kHz、单声道、PCM 16-bit 的 WAV（正弦扫频+幅度调制，确定性）。 */
    private fun syntheticWavFiveSeconds(): ByteArray {
        val sampleRate = 16_000
        val seconds = 5
        val samples = sampleRate * seconds
        val pcm = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val time = index.toDouble() / sampleRate
            val frequency = 220.0 + 80.0 * sin(2.0 * PI * 0.4 * time)
            val envelope = 0.35 + 0.25 * sin(2.0 * PI * 1.5 * time)
            val raw = (sin(2.0 * PI * frequency * time) * envelope * Short.MAX_VALUE).toInt()
            val sample = raw.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pcm[index * 2] = (sample.toInt() and 0xff).toByte()
            pcm[index * 2 + 1] = ((sample.toInt() shr 8) and 0xff).toByte()
        }
        val output = ByteArrayOutputStream(44 + pcm.size)
        fun ascii(text: String) = output.write(text.toByteArray(Charsets.US_ASCII))
        fun intLe(value: Int) {
            output.write(value and 0xff)
            output.write((value ushr 8) and 0xff)
            output.write((value ushr 16) and 0xff)
            output.write((value ushr 24) and 0xff)
        }
        fun shortLe(value: Int) {
            output.write(value and 0xff)
            output.write((value ushr 8) and 0xff)
        }
        val byteRate = sampleRate * 1 * 2
        ascii("RIFF")
        intLe(36 + pcm.size)
        ascii("WAVE")
        ascii("fmt ")
        intLe(16)
        shortLe(1)
        shortLe(1)
        intLe(sampleRate)
        intLe(byteRate)
        shortLe(2)
        shortLe(16)
        ascii("data")
        intLe(pcm.size)
        output.write(pcm)
        return output.toByteArray()
    }

    private fun insertWav(name: String, wav: ByteArray): Uri {
        assertTrue("MediaStore.Audio 夹具需要 API 29+", Build.VERSION.SDK_INT >= 29)
        val resolver = targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.TITLE, name)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)) {
            "无法向 MediaStore.Audio 插入合成 WAV：$name"
        }
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output -> output.write(wav) }
            val updated = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                null,
                null,
            )
            check(updated == 1) { "发布合成 WAV 失败 updated=$updated" }
            return uri
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    /** Android MediaProvider 会把插入时的 audio/wav 规范化成 audio/x-wav 等标准 WAV MIME。 */
    private fun isWavMime(mime: String?): Boolean =
        mime?.trim()?.lowercase(Locale.ROOT) in setOf(
            "audio/wav",
            "audio/x-wav",
            "audio/wave",
            "audio/vnd.wave",
        )

    private fun awaitAudioVisible(uri: Uri, displayName: String, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastSeen: String? = null
        while (true) {
            val visible = targetContext.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.MIME_TYPE,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DURATION,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val id = cursor.getLong(0)
                val name = cursor.getString(1)
                val mime = cursor.getString(2)
                val size = if (cursor.isNull(3)) null else cursor.getLong(3)
                val duration = if (cursor.isNull(4)) null else cursor.getLong(4)
                lastSeen = "id=$id,name=$name,mime=$mime,size=$size,duration=$duration"
                id > 0L && name == displayName && isWavMime(mime)
            } ?: false
            if (visible) return
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError(
                    "等待 MediaStore.Audio 行可见超时：$displayName uri=$uri lastSeen=$lastSeen",
                )
            }
            Thread.sleep(200)
        }
    }

    /**
     * MediaStoreAudioSourceAdapter 使用的实际独立音频引用格式：
     * `audio:<volume>:<MediaStore _id>`。按真实外部卷查询，避免硬编码卷名。
     */
    private fun resolveAudioRef(uri: Uri, displayName: String): String {
        val numericId = ContentUris.parseId(uri)
        val volumes = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.getExternalVolumeNames(targetContext).ifEmpty { setOf("external_primary") }.sorted()
        } else {
            listOf("external")
        }
        for (volume in volumes) {
            val collection = MediaStore.Audio.Media.getContentUri(volume)
            val id = targetContext.contentResolver.query(
                collection,
                arrayOf(MediaStore.Audio.Media._ID),
                "${MediaStore.Audio.Media._ID} = ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
                arrayOf(numericId.toString(), displayName),
                null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            if (id == numericId) {
                val ref = "audio:$volume:$id"
                assertTrue(
                    "独立音频 ref 格式必须为 audio:<volume>:<id>，实际 $ref",
                    Regex("^audio:[^:]+:\\d+$").matches(ref),
                )
                return ref
            }
        }
        throw AssertionError(
            "无法在 MediaStore.Audio 外部卷中定位合成录音：name=$displayName id=$numericId volumes=$volumes",
        )
    }

    /**
     * 实际向量 source_id 在当前 SearchActions 音频链路中是 `aseg:v1:<base64 payload>.<sig>`，
     * payload 第一个字段是录音 ref（`audio:<volume>:<id>`）。兼容直接 source_id 等于录音 ref。
     */
    private fun vectorSourceMatchesRecording(sourceId: String, expectedAudioRef: String): Boolean {
        if (sourceId == expectedAudioRef) return true
        val parts = sourceId.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "aseg") return false
        val encoded = parts[2].substringBeforeLast('.', missingDelimiterValue = "")
        if (encoded.isEmpty()) return false
        val payload = try {
            String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        return payload.split('\u001f').firstOrNull() == expectedAudioRef
    }

    private data class PersistedAudioVector(
        val vectorId: String,
        val spaceId: String,
        val sourceType: String,
        val sourceId: String,
        val modality: String,
        val dimensions: Long,
        val vectorBlobBytes: Int,
        val startMs: Long?,
        val endMs: Long?,
        val sourceVersion: String?,
        val sourceTime: Long?,
    )

    private fun nullableLong(cursor: android.database.Cursor, index: Int): Long? =
        if (cursor.isNull(index)) null else cursor.getLong(index)

    private fun queryPersistedAudioVectors(expectedAudioRef: String): List<PersistedAudioVector> {
        val databaseFile = targetContext.getDatabasePath("phone-vectors.db")
        if (!databaseFile.isFile || databaseFile.length() <= 0L) return emptyList()
        val database = try {
            SQLiteDatabase.openDatabase(
                databaseFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        } catch (error: Throwable) {
            throw AssertionError("无法只读打开向量库 ${databaseFile.absolutePath}：${error.message}", error)
        }
        database.use { db ->
            val hasTable = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='vectors' LIMIT 1",
                null,
            ).use { it.moveToFirst() }
            if (!hasTable) return emptyList()
            val result = ArrayList<PersistedAudioVector>()
            db.rawQuery(
                "SELECT id, space_id, source_type, source_id, modality, vector, dimensions, " +
                    "start_ms, end_ms, source_version, source_time FROM vectors " +
                    "WHERE source_type = ? AND dimensions > 0 AND length(vector) > 0 ORDER BY id",
                arrayOf("audio"),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val sourceId = cursor.getString(3)
                    if (!vectorSourceMatchesRecording(sourceId, expectedAudioRef)) continue
                    result.add(
                        PersistedAudioVector(
                            vectorId = cursor.getString(0),
                            spaceId = cursor.getString(1),
                            sourceType = cursor.getString(2),
                            sourceId = sourceId,
                            modality = cursor.getString(4),
                            dimensions = cursor.getLong(6),
                            vectorBlobBytes = cursor.getBlob(5).size,
                            startMs = nullableLong(cursor, 7),
                            endMs = nullableLong(cursor, 8),
                            sourceVersion = if (cursor.isNull(9)) null else cursor.getString(9),
                            sourceTime = nullableLong(cursor, 10),
                        ),
                    )
                }
            }
            return result
        }
    }

    private fun readVectorBlob(vectorId: String): ByteArray? {
        val databaseFile = targetContext.getDatabasePath("phone-vectors.db")
        if (!databaseFile.isFile) return null
        SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { db ->
            return db.rawQuery("SELECT vector FROM vectors WHERE id = ?", arrayOf(vectorId)).use { cursor ->
                if (!cursor.moveToFirst()) null else cursor.getBlob(0)
            }
        }
    }

    private fun deleteRecordingVectors(expectedAudioRef: String): Int {
        val databaseFile = targetContext.getDatabasePath("phone-vectors.db")
        if (!databaseFile.isFile) return 0
        var deleted = 0
        SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { db ->
            val ids = ArrayList<String>()
            db.rawQuery(
                "SELECT id, source_id FROM vectors WHERE source_type = ?",
                arrayOf("audio"),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if (vectorSourceMatchesRecording(cursor.getString(1), expectedAudioRef)) {
                        ids.add(cursor.getString(0))
                    }
                }
            }
            for (id in ids) {
                deleted += db.delete("vectors", "id = ?", arrayOf(id))
            }
        }
        return deleted
    }

    private fun stateFile(): File {
        val databaseFile = targetContext.getDatabasePath("phone-vectors.db")
        return File(databaseFile.absoluteFile.parentFile ?: File("."), "phone-search-index.json")
    }

    /**
     * 真实隔离模拟器上的完整黑盒：
     * 1) 插入合成 5 秒 WAV 到 MediaStore.Audio；
     * 2) 用生产 SearchActions `vectors.sync sources=["audio"]` 建索引；
     * 3) 只读检查 phone-vectors.db 中匹配该录音的非空向量；
     * 4) 通过生产 PhoneActions/resources 回查向量来源与原始录音；
     * 5) finally 删除 MediaStore 素材、只删除该录音的测试向量并恢复索引状态文件。
     */
    fun testRealModelSyncAudioFromSyntheticWavAndLookup() {
        assertEmulatorOnly()
        val modelFile = modelFile()
        assertModelReady(modelFile)
        val permission = requiredAudioPermission()
        assertEquals(
            "需要运行时权限 $permission 才能读取 MediaStore.Audio",
            PackageManager.PERMISSION_GRANTED,
            targetContext.checkSelfPermission(permission),
        )
        val prefix = "offline-audio-wav-$runToken"
        val displayName = "$prefix.wav"
        val stateFile = stateFile()
        val hadStateFile = stateFile.isFile
        val originalStateBytes = if (hadStateFile) stateFile.readBytes() else null
        var audioUri: Uri? = null
        var expectedAudioRef: String? = null
        var failure: Throwable? = null
        val diagnostics = StringBuilder()
        diagnostics.append("token=$runToken\n")
        diagnostics.append("display_name=$displayName\n")
        diagnostics.append("required_permission=$permission\n")
        try {
            val wav = syntheticWavFiveSeconds()
            assertEquals("合成 WAV 应为 5 秒 16kHz PCM16 单声道", 44 + 5 * 16_000 * 2, wav.size)
            val uri = insertWav(displayName, wav)
            audioUri = uri
            awaitAudioVisible(uri, displayName, 15_000)
            val audioRef = resolveAudioRef(uri, displayName)
            expectedAudioRef = audioRef
            diagnostics.append("audio_uri=$uri\n")
            diagnostics.append("expected_audio_ref=$audioRef\n")
            diagnostics.append("wav_bytes=${wav.size}\n")

            val searchActions = SearchActions(targetContext)
            val deadline = SystemClock.elapsedRealtime() + 180_000
            var lastSync: Map<String, Any?>? = null
            var matches: List<PersistedAudioVector> = emptyList()
            while (SystemClock.elapsedRealtime() < deadline) {
                lastSync = searchActions.call(
                    "vectors",
                    mapOf(
                        "action" to "sync",
                        "sources" to listOf("audio"),
                        "batch_size" to 200,
                        "duration_ms" to 30_000,
                        "segments_limit" to 4,
                    ),
                )
                matches = queryPersistedAudioVectors(audioRef)
                if (matches.isNotEmpty()) break
                Thread.sleep(500)
            }
            if (matches.isEmpty()) {
                throw AssertionError(
                    "生产 SearchActions 同步 audio 来源后，phone-vectors.db 中未找到录音 " +
                        "$audioRef 的持久化非空音频向量；最后一次 sync=$lastSync",
                )
            }
            diagnostics.append("matched_vector_count=${matches.size}\n")
            for (match in matches) {
                diagnostics.append("vector=${match.vectorId},source_id=${match.sourceId}," +
                    "modality=${match.modality},dimensions=${match.dimensions}," +
                    "blob_bytes=${match.vectorBlobBytes},space=${match.spaceId}," +
                    "start=${match.startMs},end=${match.endMs},version=${match.sourceVersion}\n")
                assertEquals("持久化向量来源类型应为 audio", "audio", match.sourceType)
                assertEquals("持久化向量模态应为 audio", "audio", match.modality)
                assertTrue("持久化向量维度必须为正：${match.dimensions}", match.dimensions > 0L)
                assertEquals(
                    "Float32 向量字节数应与维度一致",
                    match.dimensions * 4L,
                    match.vectorBlobBytes.toLong(),
                )
                val blob = readVectorBlob(match.vectorId)
                    ?: throw AssertionError("无法读取向量 BLOB：${match.vectorId}")
                assertEquals("读取到的向量 BLOB 长度不符", match.vectorBlobBytes, blob.size)
                val floats = ByteBuffer.wrap(blob)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer()
                var normSquared = 0.0
                var nonZero = false
                while (floats.hasRemaining()) {
                    val value = floats.get()
                    assertTrue("持久化向量包含非有限值：$value", value.isFinite())
                    if (value != 0f) nonZero = true
                    normSquared += value.toDouble() * value.toDouble()
                }
                assertTrue("持久化向量不得全零", nonZero)
                assertTrue("持久化向量范数应大于 0.1，实际 ${sqrt(normSquared)}", sqrt(normSquared) > 0.1)
                match.startMs?.let { assertTrue("向量开始时间不能为负：$it", it >= 0L) }
                match.endMs?.let { assertTrue("向量结束时间应大于开始时间：$it", it > (match.startMs ?: 0L)) }
            }

            val chosen = matches.first()
            val segmentResource = linkedMapOf<String, Any?>(
                "kind" to "audio",
                "ref" to chosen.sourceId,
            )
            chosen.sourceVersion?.let { segmentResource["version"] = it }
            val resolvedSegment = PhoneActions.call(
                targetContext,
                "resources",
                mapOf("action" to "resolve", "resource" to segmentResource),
            )
            assertEquals("回查音频片段 kind 不符", "audio", resolvedSegment["kind"])
            assertEquals("回查音频片段 ref 不符", chosen.sourceId, resolvedSegment["ref"])
            assertEquals(
                "回查音频片段必须指向原录音 ref",
                audioRef,
                resolvedSegment["source_ref"],
            )
            val segmentDuration = (resolvedSegment["duration_ms"] as? Number)?.toLong()
            assertNotNull("回查音频片段应提供 duration_ms", segmentDuration)
            assertTrue(
                "回查音频片段时长应约为 5 秒，实际 $segmentDuration",
                segmentDuration!! in 4_000L..6_000L,
            )
            assertTrue(
                "回查音频片段应包含非零 PCM 字节",
                ((resolvedSegment["byte_length"] as? Number)?.toLong() ?: 0L) > 0L,
            )

            val recording = PhoneActions.call(
                targetContext,
                "resources",
                mapOf(
                    "action" to "resolve",
                    "resource" to mapOf("kind" to "audio", "ref" to audioRef),
                ),
            )
            assertEquals("回查录音 kind 不符", "audio", recording["kind"])
            assertEquals("回查录音 ref 不符", audioRef, recording["ref"])
            assertEquals("回查录音 display_name 不符", displayName, recording["display_name"])
            assertTrue(
                "回查录音 mime_type 应为等价的 WAV MIME，实际 ${recording["mime_type"]}",
                isWavMime(recording["mime_type"] as? String),
            )
            val recordingDuration = (recording["duration_ms"] as? Number)?.toLong()
            if (recordingDuration != null && recordingDuration > 0L) {
                assertTrue(
                    "回查录音时长应约为 5 秒，实际 $recordingDuration",
                    recordingDuration in 4_000L..6_000L,
                )
            } else {
                Log.i(TAG, "MediaStore 录音 duration_ms 未提供，已由片段回查时长验证 5 秒 WAV")
            }
            diagnostics.append("lookup_segment_ok=true\n")
            diagnostics.append("lookup_recording_ok=true\n")
            diagnostics.append("status=ok\n")
            Log.i(TAG, "Audio WAV SearchActions blackbox ok: $audioRef vectors=${matches.size}")
        } catch (error: Throwable) {
            failure = error
            diagnostics.append("status=failed\n")
            diagnostics.append("error=${error.javaClass.name}: ${error.message}\n")
            diagnostics.append("stack=${error.stackTraceToString().replace("\n", " | ")}\n")
        } finally {
            audioUri?.let { uri ->
                val deleted = runCatching { targetContext.contentResolver.delete(uri, null, null) }
                    .getOrDefault(-1)
                diagnostics.append("audio_deleted_rows=$deleted\n")
                val remaining = runCatching {
                    targetContext.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.Audio.Media._ID),
                        null,
                        null,
                        null,
                    )?.use { it.count } ?: 0
                }.getOrDefault(-1)
                diagnostics.append("audio_remaining_rows=$remaining\n")
            }
            val state = stateFile
            val deletedVectors = expectedAudioRef?.let { ref ->
                runCatching { deleteRecordingVectors(ref) }.getOrDefault(-1)
            } ?: 0
            diagnostics.append("deleted_test_vectors=$deletedVectors\n")
            if (hadStateFile && originalStateBytes != null) {
                runCatching { state.writeBytes(originalStateBytes) }
            } else {
                runCatching { state.delete() }
            }
            val dir = File(targetContext.filesDir, "offline-real-model").apply { mkdirs() }
            runCatching { File(dir, "audio-wav-result.txt").writeText(diagnostics.toString()) }
            Log.i(TAG, "Audio WAV test cleanup:\n$diagnostics")
        }
        if (failure != null) {
            throw AssertionError("WAV 音频索引黑盒失败：${failure.message}", failure)
        }
    }

    companion object {
        private const val TAG = "OfflineAudioWav"
        private const val EMBEDDING_MODEL_FILE = "embeddinggemma-2-740m-litert-lm.litertlm"
        private const val MODEL_BYTES = 484622336L
    }
}
