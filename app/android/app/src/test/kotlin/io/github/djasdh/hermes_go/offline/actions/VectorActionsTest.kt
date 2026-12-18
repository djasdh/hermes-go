package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.audio.AudioChunk
import io.github.djasdh.hermes_go.offline.audio.AudioTrackInfo
import io.github.djasdh.hermes_go.offline.audio.VideoAudioRequest
import io.github.djasdh.hermes_go.offline.frames.ExtractRequest
import io.github.djasdh.hermes_go.offline.frames.FrameOptions
import io.github.djasdh.hermes_go.offline.frames.VideoFrame
import io.github.djasdh.hermes_go.offline.frames.VideoInfo
import io.github.djasdh.hermes_go.offline.media.Album
import io.github.djasdh.hermes_go.offline.media.MediaAccessStatus
import io.github.djasdh.hermes_go.offline.media.MediaItem
import io.github.djasdh.hermes_go.offline.media.MediaPage
import io.github.djasdh.hermes_go.offline.media.MediaQuery
import io.github.djasdh.hermes_go.offline.media.MediaThumbnail
import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.EmbeddingModel
import io.github.djasdh.hermes_go.offline.models.EmbeddingModelConfig
import io.github.djasdh.hermes_go.offline.models.EmbeddingModelInfo
import io.github.djasdh.hermes_go.offline.models.EmbeddingResult
import io.github.djasdh.hermes_go.offline.models.EmbeddingRuntime
import io.github.djasdh.hermes_go.offline.models.EmbeddingRuntimeFactory
import io.github.djasdh.hermes_go.offline.models.EmbeddingRuntimeMetadata
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.ImageTransformer
import io.github.djasdh.hermes_go.offline.models.OfflineModelErrorCode
import io.github.djasdh.hermes_go.offline.vectors.DimensionConflictException
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorFilterMatcher
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorRules
import io.github.djasdh.hermes_go.offline.vectors.VectorStats
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import io.github.djasdh.hermes_go.offline.vectors.VectorSearchEngine
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorActionsTest {
    private val tempDirs = mutableListOf<java.nio.file.Path>()

    @After
    fun cleanup() {
        for (dir in tempDirs) dir.toFile().deleteRecursively()
    }

    private fun tempDir(prefix: String): java.nio.file.Path {
        val base = File("build/tmp/vector-action-tests").apply { mkdirs() }
        return Files.createTempDirectory(base.toPath(), prefix).also { tempDirs.add(it) }
    }

    private fun expectError(code: String, block: () -> Unit): VectorActionException {
        try {
            block()
        } catch (error: VectorActionException) {
            assertEquals("错误码不符：${error.message}", code, error.code)
            return error
        } catch (error: Throwable) {
            throw AssertionError("期望 VectorActionException($code)，实际为 $error", error)
        }
        throw AssertionError("期望抛出 VectorActionException($code)")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class FakeEngine : EmbeddingEngine {
        val vectors = mutableMapOf(
            "你好" to floatArrayOf(0.6f, 0.8f),
            "query" to floatArrayOf(1f, 0f),
            "a" to floatArrayOf(1f, 0f),
            "b" to floatArrayOf(0f, 1f),
            "dim3" to floatArrayOf(1f, 0f, 0f),
            "spaceB" to floatArrayOf(1f, 0f),
            "custom text" to floatArrayOf(0.6f, 0.8f),
            "v2 text" to floatArrayOf(1f, 0f),
            "alpha" to floatArrayOf(0.6f, 0.8f),
            "图片" to floatArrayOf(0f, 1f),
        )
        val spaces = mutableMapOf(
            "spaceB" to "space-v2",
            "v2 text" to "space-v3",
        )
        var infoCalls = 0
        var textCalls = 0
        var imageCalls = 0
        var audioCalls = 0
        var lastText: String? = null
        var lastImage: ImageInput? = null
        var lastAudio: AudioInput? = null

        override fun info(): EmbeddingEngineInfo {
            infoCalls++
            return EmbeddingEngineInfo(
                info = EmbeddingModelInfo(
                    modelId = "test-model",
                    modelVersion = "v1",
                    modalities = listOf("text", "image", "audio"),
                    supportedDimensions = listOf(2),
                    maxTextTokens = 128,
                    maxAudioDurationMs = 30_000L,
                    backend = "CPU",
                    fileSize = 1234L,
                ),
                spaceId = "space-v1",
                dimensions = 2,
                normalized = true,
                modelPath = "fixed-model",
            )
        }

        private fun result(vector: FloatArray, space: String): EmbeddingResult =
            EmbeddingResult(vector.copyOf(), vector.size, "test-model", "v1", space, true, 5L)

        override fun embedText(text: String): EmbeddingResult {
            if (text.isBlank()) {
                throw io.github.djasdh.hermes_go.offline.models.OfflineModelException(
                    OfflineModelErrorCode.INVALID_ARGUMENT,
                    "text 不能为空白",
                )
            }
            textCalls++
            lastText = text
            val vector = vectors[text] ?: floatArrayOf(0.6f, 0.8f)
            return result(vector, spaces[text] ?: "space-v1")
        }

        override fun embedImage(input: ImageInput): EmbeddingResult {
            imageCalls++
            lastImage = input
            return result(floatArrayOf(1f, 0f), "space-v1")
        }

        override fun embedAudio(input: AudioInput): EmbeddingResult {
            audioCalls++
            lastAudio = input
            return result(floatArrayOf(0f, 1f), "space-v1")
        }

        override fun close() = Unit
    }

    private class FakeMedia : MediaInputSource {
        val images = mutableListOf<Any?>()
        val audios = mutableListOf<Any?>()

        override fun image(resource: Any?): ImageInput {
            images += resource
            return ImageInput(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), "image/png")
        }

        override fun audio(resource: Any?): AudioInput {
            audios += resource
            return AudioInput(byteArrayOf(1, 0, 2, 0), 16_000, 1, "PCM_S16LE")
        }
    }

    private class FakeCatalog : EmbeddingCatalog {
        val records = LinkedHashMap<String, EmbeddingObjectRecord>()
        var deleteExpiredCalls = 0

        override fun save(record: EmbeddingObjectRecord) {
            records[record.ref] = record.copy(vector = record.vector.copyOf())
        }

        override fun get(ref: String): EmbeddingObjectRecord? = records[ref]

        override fun delete(ref: String): Boolean = records.remove(ref) != null

        override fun deleteExpired(now: Long): Int {
            deleteExpiredCalls++
            val expired = records.values.filter { it.expiresAt <= now }.map { it.ref }
            expired.forEach(records::remove)
            return expired.size
        }
    }

    private class FakeRepository : VectorRepository {
        val records = LinkedHashMap<String, VectorRecord>()
        var searchCalls = 0
        var lastSearch: VectorQuery? = null

        override fun upsert(record: VectorRecord) = upsertBatch(listOf(record))

        override fun upsertBatch(records: List<VectorRecord>) {
            records.forEach(VectorRules::validateRecord)
            if (records.isEmpty()) return
            val snapshot = LinkedHashMap(this.records)
            try {
                for (record in records) {
                    val conflicting = this.records.values.firstOrNull {
                        it.spaceId == record.spaceId && it.vector.size != record.vector.size
                    }
                    if (conflicting != null) {
                        throw DimensionConflictException(
                            "向量空间 ${record.spaceId} 已存在维度 ${conflicting.vector.size}，与 ${record.vector.size} 不一致",
                        )
                    }
                    this.records[record.id] = record.copy(vector = record.vector.copyOf())
                }
            } catch (error: Throwable) {
                this.records.clear()
                this.records.putAll(snapshot)
                throw error
            }
        }

        override fun get(id: String): VectorRecord? = records[id]

        override fun search(query: VectorQuery): List<VectorHit> {
            searchCalls++
            lastSearch = query
            return VectorSearchEngine.search(records.values.toList(), query)
        }

        override fun delete(id: String): Boolean = records.remove(id) != null

        override fun deleteByFilter(filter: VectorFilter): Long {
            VectorRules.validateFilter(filter)
            val ids = records.values.filter { VectorFilterMatcher.matches(it, filter) }.map { it.id }
            ids.forEach(records::remove)
            return ids.size.toLong()
        }

        override fun count(filter: VectorFilter?): Long {
            if (filter == null) return records.size.toLong()
            VectorRules.validateFilter(filter)
            return records.values.count { VectorFilterMatcher.matches(it, filter) }.toLong()
        }

        override fun getStats(): VectorStats {
            val spaces = records.values.map { it.spaceId }.distinct().sorted()
            val sources = records.values.map { it.sourceType to it.sourceId }.distinct().size.toLong()
            return VectorStats(records.size.toLong(), sources, records.size * 100L, spaces)
        }

        override fun clear() = records.clear()
    }

    private class Harness {
        val engine = FakeEngine()
        val media = FakeMedia()
        val catalog = FakeCatalog()
        val repository = FakeRepository()
        var now = 1_000L
        var refCounter = 0
        val core = VectorActionCore(
            repository = repository,
            catalog = catalog,
            media = media,
            engine = engine,
            clock = { now },
            newRef = { "ref-${++refCounter}" },
        )
    }

    private fun record(
        id: String,
        spaceId: String = "space-v1",
        sourceType: String = "image",
        sourceId: String = id,
        modality: String = "image",
        vector: FloatArray,
        startMs: Long? = null,
        endMs: Long? = null,
        sourceTime: Long? = 1_000L,
        sourceVersion: String? = "v1",
    ) = VectorRecord(
        id = id,
        spaceId = spaceId,
        sourceType = sourceType,
        sourceId = sourceId,
        modality = modality,
        vector = vector,
        startMs = startMs,
        endMs = endMs,
        sourceTime = sourceTime,
        sourceVersion = sourceVersion,
        createdAt = 100L,
        updatedAt = 100L,
    )

    @Test
    fun embeddingTextStoresReferenceAndReturnsSnakeCaseObject() {
        val h = Harness()
        val objectMap = h.core.call("embedding.text", mapOf("text" to "你好"))

        assertEquals(setOf("kind", "ref", "version", "space_id", "dimensions"), objectMap.keys)
        assertEquals("embedding", objectMap["kind"])
        assertEquals("ref-1", objectMap["ref"])
        assertEquals("space-v1", objectMap["space_id"])
        assertEquals(2, objectMap["dimensions"])
        val version = objectMap["version"] as String
        assertTrue(version.isNotBlank())
        assertEquals("你好", h.engine.lastText)
        assertEquals(1, h.engine.textCalls)
        val stored = h.catalog.get("ref-1")
        assertNotNull(stored)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), stored!!.vector, 0f)
        assertEquals("text", stored.modality)
        assertEquals("v1", stored.modelVersion)

        val info = h.core.call("embedding.info", emptyMap())
        assertEquals("test-model", info["model_id"])
        assertEquals("v1", info["model_version"])
        assertEquals(listOf("text", "image", "audio"), info["modalities"])
        assertEquals(listOf(2), info["supported_dimensions"])
        assertEquals("CPU", info["backend"])
        assertEquals("space-v1", info["space_id"])
        assertEquals(2, info["dimensions"])
        assertEquals("fixed-model", info["model_path"])
        assertEquals(true, info["normalized"])
        assertTrue(info.containsKey("max_text_tokens"))
        assertTrue(info.containsKey("max_audio_duration_ms"))
        assertTrue(info.containsKey("file_size"))

        expectError("INVALID_ARGUMENT") { h.core.call("embedding.text", mapOf("text" to "  ")) }
        expectError("INVALID_ARGUMENT") { h.core.call("embedding.text", mapOf("text" to 3)) }
        expectError("INVALID_ARGUMENT") { h.core.call("embedding.text", mapOf("text" to "x", "extra" to 1)) }
    }

    @Test
    fun embeddingImageAndAudioUseSamePackageMediaInputsAndRejectPaths() {
        val h = Harness()
        val image = h.core.call("embedding.image", mapOf("resource" to "image:1"))
        assertEquals("embedding", image["kind"])
        assertEquals(listOf<Any?>("image:1"), h.media.images)
        assertEquals(1, h.engine.imageCalls)
        assertNotNull(h.engine.lastImage)

        val resource = linkedMapOf<String, Any?>(
            "kind" to "image",
            "ref" to "image:2",
            "version" to "v2",
            "uri" to "content://should/not/reach/media",
        )
        val image2 = h.core.call("embedding.image", mapOf("resource" to resource))
        assertEquals("embedding", image2["kind"])
        @Suppress("UNCHECKED_CAST")
        val forwarded = h.media.images.last() as Map<String, Any?>
        assertEquals(setOf("kind", "ref", "version"), forwarded.keys)
        assertEquals("image:2", forwarded["ref"])
        assertEquals("v2", forwarded["version"])

        val record = h.core.embed(resource)
        assertEquals("image", record.sourceType)
        assertEquals("image:2", record.sourceId)
        assertEquals("v2", record.sourceVersion)
        assertEquals("image", record.modality)
        assertArrayEquals(floatArrayOf(1f, 0f), record.vector, 0f)

        val before = h.media.images.size
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.image", mapOf("resource" to "file:///data/secret"))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.image", mapOf("resource" to mapOf("kind" to "image", "ref" to "/data/secret")))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.image", mapOf("resource" to mapOf("kind" to "image", "ref" to "image:3", "version" to 7)))
        }
        assertEquals(before, h.media.images.size)

        val audio = h.core.call(
            "embedding.audio",
            mapOf("resource" to mapOf("kind" to "audio", "ref" to "audio:1", "version" to "")),
        )
        assertEquals("embedding", audio["kind"])
        assertEquals(1, h.engine.audioCalls)
        @Suppress("UNCHECKED_CAST")
        val audioForwarded = h.media.audios.single() as Map<String, Any?>
        assertEquals("audio:1", audioForwarded["ref"])
        assertEquals("audio", h.core.embed(mapOf("kind" to "audio", "ref" to "audio:1", "version" to "")).modality)
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.image", mapOf("resource" to mapOf("kind" to "audio", "ref" to "audio:2")))
        }
    }

    @Test
    fun embedSupportsTextMediaAndVectorReferencesWithoutCatalogBypass() {
        val h = Harness()
        val text = h.core.embed("你好")
        assertEquals("text", text.sourceType)
        assertEquals("text", text.modality)
        assertEquals("space-v1", text.spaceId)
        assertEquals(2, text.vector.size)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), text.vector, 0f)
        assertEquals(0, h.catalog.records.size)

        val media = h.core.embed(mapOf("kind" to "image", "ref" to "image:5", "version" to "v5"))
        assertEquals("image", media.sourceType)
        assertEquals("image:5", media.sourceId)
        assertEquals("v5", media.sourceVersion)
        assertEquals("image", media.modality)

        val objectMap = h.core.call("embedding.text", mapOf("text" to "a"))
        val callsBefore = h.engine.textCalls
        val fromRef = h.core.embed(
            mapOf(
                "kind" to "embedding",
                "ref" to objectMap["ref"],
                "version" to objectMap["version"],
            ),
        )
        assertEquals("space-v1", fromRef.spaceId)
        assertArrayEquals(floatArrayOf(1f, 0f), fromRef.vector, 0f)
        assertEquals(callsBefore, h.engine.textCalls)
        assertEquals(1, h.media.images.size)

        expectError("NOT_FOUND") {
            h.core.embed(mapOf("kind" to "embedding", "ref" to "missing", "version" to "v1"))
        }
        expectError("VERSION_MISMATCH") {
            h.core.embed(mapOf("kind" to "embedding", "ref" to objectMap["ref"], "version" to "wrong"))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.embed(mapOf("kind" to "embedding", "ref" to objectMap["ref"]))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.embed(mapOf("kind" to "image", "ref" to "../secret"))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.embed(mapOf("kind" to "video", "ref" to "video:1"))
        }
        expectError("INVALID_ARGUMENT") { h.core.embed(42) }

        h.now += 10L * 365L * 24L * 60L * 60L * 1000L
        expectError("NOT_FOUND") {
            h.core.embed(mapOf("kind" to "embedding", "ref" to objectMap["ref"], "version" to objectMap["version"]))
        }
    }

    @Test
    fun similarityUsesReferencesAndRejectsSpaceAndDimensionMixing() {
        val h = Harness()
        val a = h.core.call("embedding.text", mapOf("text" to "a"))
        val b = h.core.call("embedding.text", mapOf("text" to "b"))
        val same = h.core.call("embedding.similarity", mapOf("left" to a, "right" to a))
        assertEquals(setOf("value"), same.keys)
        assertEquals(1.0, (same["value"] as Number).toDouble(), 1e-6)

        val orthogonal = h.core.call("embedding.similarity", mapOf("left" to a, "right" to b))
        assertEquals(0.0, (orthogonal["value"] as Number).toDouble(), 1e-6)

        val raw = h.core.call("embedding.similarity", mapOf("left" to listOf(3, 4), "right" to listOf(6, 8)))
        assertEquals(1.0, (raw["value"] as Number).toDouble(), 1e-6)

        val spaceB = h.core.call("embedding.text", mapOf("text" to "spaceB"))
        expectError("SPACE_MISMATCH") {
            h.core.call("embedding.similarity", mapOf("left" to a, "right" to spaceB))
        }
        val dim3 = h.core.call("embedding.text", mapOf("text" to "dim3"))
        expectError("DIMENSION_MISMATCH") {
            h.core.call("embedding.similarity", mapOf("left" to a, "right" to dim3))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.similarity", mapOf("left" to a, "right" to listOf(1f, "x")))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.similarity", mapOf("left" to a))
        }
        val expired = h.core.call("embedding.text", mapOf("text" to "a"))
        h.now += 10L * 365L * 24L * 60L * 60L * 1000L
        expectError("NOT_FOUND") {
            h.core.call("embedding.similarity", mapOf("left" to expired, "right" to expired))
        }
    }

    @Test
    fun groupedCallsConsumeActionExactlyOnce() {
        val h = Harness()
        val ref = h.core.call("embedding", mapOf("action" to "text", "text" to "query"))
        val result = h.core.call("vectors", mapOf("action" to "get", "resource" to ref))
        assertEquals(ref, result)
        expectError("INVALID_ARGUMENT") { h.core.call("vectors", mapOf("action" to "text", "text" to "query")) }
    }

    @Test
    fun vectorSearchReturnsPageAndIsolatesSystemCustomAndModelSpaces() {
        val h = Harness()
        h.repository.upsertBatch(
            listOf(
                record(
                    id = "sys-image",
                    sourceType = "image",
                    sourceId = "image:1",
                    modality = "image",
                    vector = floatArrayOf(1f, 0f),
                    sourceTime = 1_234L,
                ),
                record(
                    id = "sys-audio",
                    sourceType = "audio",
                    sourceId = "audio:1",
                    modality = "audio",
                    vector = floatArrayOf(0.8f, 0.6f),
                    startMs = 0L,
                    endMs = 1_000L,
                    sourceTime = 2_000L,
                ),
                record(
                    id = "old-model",
                    spaceId = "space-v2",
                    sourceId = "image:9",
                    vector = floatArrayOf(1f, 0f),
                ),
            ),
        )
        val query = h.core.call("embedding.text", mapOf("text" to "query"))
        val page = h.core.call("vectors.search", mapOf("vector" to query, "limit" to 2))
        assertEquals(setOf("items", "next_cursor"), page.keys)
        assertNull(page["next_cursor"])
        @Suppress("UNCHECKED_CAST")
        val items = page["items"] as List<Map<String, Any?>>
        assertEquals(2, items.size)
        assertEquals("image:1", items[0]["ref"])
        assertEquals("image", items[0]["kind"])
        assertEquals("image", items[0]["source_type"])
        assertEquals("image", items[0]["modality"])
        assertEquals(1.0, (items[0]["score"] as Number).toDouble(), 1e-5)
        assertEquals(1_234L, items[0]["source_time"])
        assertTrue(items[0].containsKey("start_ms"))
        assertEquals("audio:1", items[1]["ref"])
        assertEquals(0.8, (items[1]["score"] as Number).toDouble(), 1e-5)
        assertEquals(0L, items[1]["start_ms"])
        assertEquals(1_000L, items[1]["end_ms"])
        assertEquals("space-v1", h.repository.lastSearch!!.spaceId)

        val otherModelPage = h.core.call(
            "vectors.search",
            mapOf("vector" to listOf(1f, 0f), "collection" to "system", "space_id" to "space-v2"),
        )
        @Suppress("UNCHECKED_CAST")
        val otherItems = otherModelPage["items"] as List<Map<String, Any?>>
        assertEquals(listOf("image:9"), otherItems.map { it["ref"] })
        assertEquals("space-v2", h.repository.lastSearch!!.spaceId)

        val upsert = h.core.call(
            "vectors.upsert",
            mapOf(
                "collection" to "favorites",
                "input" to "custom text",
                "source_type" to "note",
                "source_id" to "note:1",
            ),
        )
        assertEquals("favorites", upsert["collection"])
        val customSpace = upsert["space_id"] as String
        assertTrue(customSpace.startsWith("custom|"))
        assertNotEquals("space-v1", customSpace)
        assertEquals(1, h.repository.count(VectorFilter(spaceId = customSpace)))

        val systemCount = h.core.call("vectors.count", emptyMap())
        assertEquals(2L, systemCount["value"])
        assertEquals(2L, h.core.call("vectors.count", mapOf("collection" to "system"))["value"])

        assertEquals(1L, h.core.call("vectors.count", mapOf("collection" to "favorites"))["value"])
        assertEquals(0L, h.core.call("vectors.count", mapOf("collection" to "others"))["value"])

        val customPage = h.core.call(
            "vectors.search",
            mapOf("vector" to query, "collection" to "favorites", "limit" to 10),
        )
        @Suppress("UNCHECKED_CAST")
        val customItems = customPage["items"] as List<Map<String, Any?>>
        assertEquals(listOf("note:1"), customItems.map { it["ref"] })
        assertTrue(h.repository.lastSearch!!.spaceId.startsWith("custom|"))
        val systemPage = h.core.call("vectors.search", mapOf("vector" to query, "limit" to 10))
        @Suppress("UNCHECKED_CAST")
        val systemItems = systemPage["items"] as List<Map<String, Any?>>
        assertEquals(listOf("image:1", "audio:1"), systemItems.map { it["ref"] })

        // 同名自定义集合也必须按模型空间隔离。
        h.repository.upsert(
            record(
                id = "manual-v3",
                spaceId = "custom|${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("favorites".toByteArray())}|space-v3",
                sourceId = "note:new",
                vector = floatArrayOf(1f, 0f),
            ),
        )
        val v2Query = h.core.call("embedding.text", mapOf("text" to "v2 text"))
        val v2Page = h.core.call("vectors.search", mapOf("vector" to v2Query, "collection" to "favorites", "limit" to 10))
        @Suppress("UNCHECKED_CAST")
        val v2Items = v2Page["items"] as List<Map<String, Any?>>
        assertEquals(listOf("note:new"), v2Items.map { it["ref"] })
        @Suppress("UNCHECKED_CAST")
        val v1Items = h.core.call("vectors.search", mapOf("vector" to query, "collection" to "favorites", "limit" to 10))["items"] as List<Map<String, Any?>>
        assertEquals(listOf("note:1"), v1Items.map { it["ref"] })

        expectError("PERMISSION_DENIED") {
            h.core.call("vectors.upsert", mapOf("collection" to "system", "input" to "x"))
        }
        expectError("INVALID_ARGUMENT") {
            h.core.call("vectors.upsert", mapOf("input" to "x"))
        }
    }

    @Test
    fun vectorsGetCountStatsAndArgumentValidation() {
        val h = Harness()
        val objectMap = h.core.call("embedding.text", mapOf("text" to "a"))
        val got = h.core.call("vectors.get", mapOf("vector" to objectMap))
        assertEquals(setOf("kind", "ref", "version", "space_id", "dimensions"), got.keys)
        assertEquals("embedding", got["kind"])
        assertEquals(objectMap["ref"], got["ref"])
        assertFalse(got.containsKey("values"))

        val withValues = h.core.call(
            "vectors.get",
            mapOf("ref" to objectMap["ref"], "include_values" to true),
        )
        assertEquals(setOf("kind", "ref", "version", "space_id", "dimensions", "values"), withValues.keys)
        @Suppress("UNCHECKED_CAST")
        val values = withValues["values"] as List<Number>
        assertEquals(2, values.size)
        assertEquals(1.0, values[0].toDouble(), 1e-6)
        assertEquals(0.0, values[1].toDouble(), 1e-6)

        expectError("NOT_FOUND") { h.core.call("vectors.get", mapOf("ref" to "missing")) }
        expectError("NOT_FOUND") {
            h.core.call("vectors.get", mapOf("vector" to mapOf("kind" to "embedding", "ref" to "missing", "version" to "v")))
        }
        expectError("VERSION_MISMATCH") {
            h.core.call("vectors.get", mapOf("vector" to mapOf("kind" to "embedding", "ref" to objectMap["ref"], "version" to "bad")))
        }

        h.repository.upsertBatch(
            listOf(
                record(id = "a", sourceId = "image:1", vector = floatArrayOf(1f, 0f), sourceTime = 100L),
                record(id = "b", sourceId = "image:1", vector = floatArrayOf(0f, 1f), modality = "audio", sourceTime = 200L),
            ),
        )
        assertEquals(2L, h.core.call("vectors.count", emptyMap())["value"])
        assertEquals(1L, h.core.call("vectors.count", mapOf("modalities" to listOf("audio")))["value"])
        val stats = h.core.call("vectors.stats", emptyMap())
        assertEquals(2L, stats["record_count"])
        assertEquals(1L, stats["source_count"]) // 仅用于证明这里按 M03 统计口径透传，稍后修正为 None
        assertEquals(200L, stats["storage_bytes"])
        assertEquals(listOf("space-v1"), stats["space_ids"])

        expectError("INVALID_ARGUMENT") { h.core.call("vectors.search", mapOf("vector" to listOf(1f, 0f), "limit" to 0)) }
        expectError("DIMENSION_MISMATCH") { h.core.call("vectors.search", mapOf("vector" to listOf(1f, 0f, 0f))) }
        expectError("SPACE_MISMATCH") {
            h.core.call("vectors.search", mapOf("vector" to objectMap, "space_id" to "space-v2"))
        }
        expectError("INVALID_ARGUMENT") { h.core.call("vectors.search", mapOf("vector" to "not-an-array")) }
        expectError("INVALID_ARGUMENT") { h.core.call("vectors.search", emptyMap()) }
        expectError("INVALID_ARGUMENT") { h.core.call("embedding.unknown", emptyMap()) }
        expectError("INVALID_ARGUMENT") { h.core.call("unknown.text", emptyMap()) }
    }

    @Test
    fun embeddingBatchReturnsOrderedPageAndIsolatesPerItemErrors() {
        val h = Harness()
        val imageResource = mapOf("kind" to "image", "ref" to "image:1", "version" to "v1")
        val page = h.core.call(
            "embedding.batch",
            mapOf(
                "inputs" to listOf(
                    "alpha",
                    imageResource,
                    mapOf("kind" to "embedding", "ref" to "missing", "version" to "v1"),
                    "  ",
                    "alpha",
                ),
            ),
        )
        assertEquals(setOf("items", "next_cursor"), page.keys)
        assertNull(page["next_cursor"])
        @Suppress("UNCHECKED_CAST")
        val items = page["items"] as List<Map<String, Any?>>
        assertEquals(5, items.size)
        assertEquals("embedding", items[0]["kind"])
        assertEquals("embedding", items[1]["kind"])
        assertEquals("error", items[2]["kind"])
        assertEquals("NOT_FOUND", items[2]["code"])
        assertEquals("error", items[3]["kind"])
        assertEquals("INVALID_ARGUMENT", items[3]["code"])
        assertEquals("embedding", items[4]["kind"])
        assertNotEquals(items[0]["ref"], items[4]["ref"])
        assertTrue(h.repository.records.isEmpty())
        assertEquals(1, h.media.images.size)
        val empty = h.core.call("embedding.batch", mapOf("inputs" to emptyList<Any?>()))
        assertEquals(emptyList<Any?>(), empty["items"])
        assertNull(empty["next_cursor"])
        expectError("INVALID_ARGUMENT") { h.core.call("embedding.batch", mapOf("inputs" to "not-list")) }
        expectError("INVALID_ARGUMENT") {
            h.core.call("embedding.batch", mapOf("inputs" to List(129) { "x" }))
        }
    }

    @Test
    fun vectorSearchAppliesFiltersExclusionsAndMinScore() {
        val h = Harness()
        h.repository.upsertBatch(
            listOf(
                record(id = "sys-image", sourceId = "image:1", vector = floatArrayOf(1f, 0f), sourceTime = 100L),
                record(id = "sys-audio", sourceType = "audio", sourceId = "audio:1", modality = "audio", vector = floatArrayOf(0.8f, 0.6f), sourceTime = 200L),
            ),
        )
        val query = h.core.call("embedding.text", mapOf("text" to "query"))
        @Suppress("UNCHECKED_CAST")
        fun refs(args: Map<String, Any?>): List<Any?> {
            val result = h.core.call("vectors.search", args + ("vector" to query))
            return (result["items"] as List<Map<String, Any?>>).map { it["ref"] }
        }
        assertEquals(listOf("audio:1"), refs(mapOf("limit" to 10, "modalities" to listOf("audio"))))
        assertEquals(listOf("image:1"), refs(mapOf("limit" to 10, "source_types" to listOf("image"))))
        assertEquals(listOf("image:1"), refs(mapOf("limit" to 10, "min_score" to 0.9)))
        assertEquals(listOf("audio:1"), refs(mapOf("limit" to 10, "exclude_ids" to listOf("sys-image"))))
        assertEquals(listOf("image:1"), refs(mapOf("limit" to 10, "from_time" to 0L, "to_time" to 200L)))
        assertEquals(emptyList<Any?>(), refs(mapOf("limit" to 10, "sources" to emptyList<String>())))
    }

    @Test
    fun modelEngineLoadsFixedPrivatePathWithoutDownloading() {
        val dir = tempDir("vector-model")
        val fixed = fixedModelFile(dir.toFile())
        assertEquals(File(File(dir.toFile(), "models"), "embeddinggemma-2-740m-litert-lm.litertlm"), fixed)
        assertTrue(fixed.canonicalPath.startsWith(dir.toFile().canonicalPath))
        assertFalse(fixed.exists())

        val missing = ModelEmbeddingEngine(fixed.path)
        expectError("MODEL_UNAVAILABLE") { missing.info() }
        assertFalse(fixed.exists())
        assertFalse(fixed.parentFile!!.exists())

        fixed.parentFile!!.mkdirs()
        fixed.writeBytes("model-v1".toByteArray())
        val metadata = EmbeddingRuntimeMetadata(
            modalities = listOf("text", "image", "audio"),
            defaultDimension = 2,
            supportedDimensions = listOf(2),
            maxTextTokens = 128,
            maxAudioDurationMs = 30_000L,
            supportsDimensionTruncation = true,
        )
        class Runtime : EmbeddingRuntime {
            var initializeCalls = 0
            var closeCalls = 0
            override fun initialize() { initializeCalls++ }
            override fun metadata(): EmbeddingRuntimeMetadata = metadata
            override fun embedText(text: String): FloatArray = floatArrayOf(3f, 4f)
            override fun embedImage(imageBytes: ByteArray): FloatArray = floatArrayOf(1f, 0f)
            override fun embedAudio(wavBytes: ByteArray): FloatArray = floatArrayOf(0f, 1f)
            override fun close() { closeCalls++ }
        }
        class Factory : EmbeddingRuntimeFactory {
            val runtime = Runtime()
            var config: EmbeddingModelConfig? = null
            override fun create(config: EmbeddingModelConfig): EmbeddingRuntime {
                this.config = config
                return runtime
            }
        }
        val factory = Factory()
        val transformer = object : ImageTransformer {
            override fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray = encoded
        }
        var capturedConfig: EmbeddingModelConfig? = null
        val engine = ModelEmbeddingEngine(fixed.path) { config ->
            capturedConfig = config
            EmbeddingModel(config, factory, transformer)
        }
        val info = engine.info()
        val config = capturedConfig!!
        assertEquals(config.modelPath, fixed.path)
        assertNull(config.dimensions)
        assertNull(config.threads)
        assertEquals(true, config.normalize)
        assertEquals("embeddinggemma-2-740m-litert-lm", info.info.modelId)
        assertEquals(sha256("model-v1".toByteArray()), info.info.modelVersion)
        assertEquals(2, info.dimensions)
        assertEquals(listOf(2), info.info.supportedDimensions)
        assertEquals("CPU", info.info.backend)
        assertEquals(fixed.path, info.modelPath)
        assertTrue(info.spaceId.contains("dim=2|normalize=true"))
        assertEquals(1, factory.runtime.initializeCalls)

        val result = engine.embedText("hello")
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), result.vector, 1e-6f)
        assertEquals(1, factory.runtime.initializeCalls)
        engine.close()
        engine.close()
        assertEquals(1, factory.runtime.closeCalls)
    }

    @Test
    fun directMediaInputSourceCallsMediaActionsWithoutReflection() {
        val source = DirectMediaInputSource(MediaActions(DirectMediaBackend()))
        val input = source.image("image:external_primary:1")
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), input.data)
        assertEquals("image/jpeg", input.mimeType)
        // MediaActions 直接抛出的参数错误不应被反射桥接包装成 MEDIA_UNAVAILABLE。
        assertThrows(IllegalArgumentException::class.java) {
            source.audio("image:external_primary:1")
        }
    }

    @Test
    fun modelEnginePoolReusesByPathAndReleasesAfterLastClose() {
        val dir = tempDir("vector-pool")
        val fixed = fixedModelFile(dir.toFile())
        fixed.parentFile!!.mkdirs()
        fixed.writeBytes("model-v1".toByteArray())
        val metadata = EmbeddingRuntimeMetadata(
            modalities = listOf("text", "image", "audio"),
            defaultDimension = 2,
            supportedDimensions = listOf(2),
            maxTextTokens = 128,
            maxAudioDurationMs = 30_000L,
            supportsDimensionTruncation = true,
        )
        var runtimeCreated = 0
        var runtimeInitialized = 0
        var runtimeClosed = 0
        val runtimeFactory = object : EmbeddingRuntimeFactory {
            override fun create(config: EmbeddingModelConfig): EmbeddingRuntime {
                runtimeCreated++
                return object : EmbeddingRuntime {
                    private var initialized = false
                    override fun initialize() {
                        initialized = true
                        runtimeInitialized++
                    }
                    override fun metadata(): EmbeddingRuntimeMetadata = metadata
                    override fun embedText(text: String): FloatArray = floatArrayOf(3f, 4f)
                    override fun embedImage(imageBytes: ByteArray): FloatArray = floatArrayOf(1f, 0f)
                    override fun embedAudio(wavBytes: ByteArray): FloatArray = floatArrayOf(0f, 1f)
                    override fun close() {
                        if (initialized) runtimeClosed++
                    }
                }
            }
        }
        val transformer = object : ImageTransformer {
            override fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray = encoded
        }
        var engineCreated = 0
        val pool = ModelEnginePool { path ->
            engineCreated++
            ModelEmbeddingEngine(path) { config ->
                EmbeddingModel(config, runtimeFactory, transformer)
            }
        }

        val lease1 = pool.acquire(fixed.path)
        val lease2 = pool.acquire(fixed.path)
        assertSame(lease1.engine, lease2.engine)
        assertEquals(1, engineCreated)
        assertEquals(1, pool.size())
        val info = lease2.engine.info()
        assertTrue(info.spaceId.contains("dim=2|normalize=true"))
        assertEquals(1, runtimeCreated)
        assertEquals(1, runtimeInitialized)

        val lease3 = pool.acquire(fixed.path)
        assertSame(lease1.engine, lease3.engine)
        lease1.close()
        lease1.close()
        assertEquals(0, runtimeClosed)
        assertEquals(1, pool.size())

        lease2.close()
        assertEquals(0, runtimeClosed)
        val lease4 = pool.acquire(fixed.path)
        assertSame(lease3.engine, lease4.engine)
        lease3.close()
        lease4.close()
        assertEquals(1, runtimeClosed)
        assertEquals(0, pool.size())

        val lease5 = pool.acquire(fixed.path)
        assertNotSame(lease1.engine, lease5.engine)
        assertEquals(2, engineCreated)
        lease5.engine.info()
        assertEquals(2, runtimeCreated)
        assertEquals(2, runtimeInitialized)
        lease5.close()
        assertEquals(2, runtimeClosed)
        assertEquals(0, pool.size())

        val other = tempDir("vector-pool-other")
        val otherFile = File(other.toFile(), "other.litertlm").apply { writeBytes("other".toByteArray()) }
        val otherLease = pool.acquire(otherFile.path)
        assertNotSame(lease5.engine, otherLease.engine)
        assertEquals(1, pool.size())
        otherLease.close()
        assertEquals(0, pool.size())
    }

    @Test
    fun vectorActionSessionCloseReleasesAndAllowsRecreate() {
        val h = Harness()
        var created = 0
        var released = 0
        val session = VectorActionSession {
            created++
            val core = VectorActionCore(
                repository = h.repository,
                catalog = h.catalog,
                media = h.media,
                engine = h.engine,
                clock = { h.now },
                newRef = { "ref-${++h.refCounter}" },
            )
            VectorActionRuntime(core) { released++ }
        }
        val first = session.current()
        assertSame(first, session.current())
        assertEquals(1, created)
        session.close()
        assertTrue(first.isClosed)
        assertEquals(1, released)
        session.close()
        assertEquals(1, released)

        val second = session.current()
        assertNotSame(first, second)
        assertFalse(second.isClosed)
        assertEquals(2, created)
        session.close()
        assertEquals(2, released)
    }

    @Test
    fun customCollectionSingleUpsertDeleteAndIdConflictPreserveSystemRecords() {
        val h = Harness()
        h.repository.upsert(
            record(id = "shared", sourceType = "image", sourceId = "image:shared", vector = floatArrayOf(1f, 0f)),
        )
        val upsert = h.core.call(
            "vectors.upsert",
            mapOf(
                "collection" to "fav",
                "id" to "shared",
                "input" to "alpha",
                "source_type" to "note",
                "source_id" to "note:1",
            ),
        )
        assertEquals("shared", upsert["id"])
        val recordId = upsert["record_id"] as String
        assertNotEquals("shared", recordId)
        assertTrue(recordId.startsWith("custom|"))
        val customSpace = upsert["space_id"] as String
        assertTrue(customSpace.startsWith("custom|"))
        assertEquals("image:shared", h.repository.get("shared")!!.sourceId)
        assertEquals("space-v1", h.repository.get("shared")!!.spaceId)
        assertEquals(recordId, h.repository.get(recordId)!!.id)

        val deleted = h.core.call("vectors.delete", mapOf("collection" to "fav", "id" to "shared"))
        assertEquals(1L, deleted["value"])
        assertNull(h.repository.get(recordId))
        assertNotNull(h.repository.get("shared"))
        assertEquals(0L, h.core.call("vectors.delete", mapOf("collection" to "fav", "id" to "shared"))["value"])

        val encFav = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("fav".toByteArray())
        val encSpace = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("space-v1".toByteArray())
        val collidingId = "custom|$encFav|$encSpace|collide"
        h.repository.upsert(
            record(id = collidingId, sourceType = "image", sourceId = "image:collision", vector = floatArrayOf(1f, 0f)),
        )
        expectError("ID_CONFLICT") {
            h.core.call("vectors.upsert", mapOf("collection" to "fav", "id" to "collide", "input" to "alpha"))
        }
        assertEquals("image:collision", h.repository.get(collidingId)!!.sourceId)
        assertEquals(0L, h.core.call("vectors.delete", mapOf("collection" to "fav", "id" to "collide"))["value"])
        assertNotNull(h.repository.get(collidingId))
        assertEquals(0L, h.core.call("vectors.delete", mapOf("collection" to "fav", "record_id" to "shared"))["value"])
        assertNotNull(h.repository.get("shared"))

        expectError("PERMISSION_DENIED") {
            h.core.call("vectors.delete", mapOf("collection" to "system", "id" to "shared"))
        }
        expectError("INVALID_ARGUMENT") { h.core.call("vectors.delete", mapOf("collection" to "fav")) }
        val upsert2 = h.core.call("vectors.upsert", mapOf("collection" to "fav", "id" to "two", "input" to "alpha"))
        val recordId2 = upsert2["record_id"] as String
        assertEquals(1L, h.core.call("vectors.delete", mapOf("collection" to "fav", "record_id" to recordId2))["value"])
        assertNull(h.repository.get(recordId2))
    }

    @Test
    fun customCollectionBatchUpsertAndDeleteIsolateErrorsAndPreserveOrder() {
        val h = Harness()
        h.repository.upsert(record(id = "sys", sourceId = "image:sys", vector = floatArrayOf(1f, 0f)))
        val encFav = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("fav".toByteArray())
        val encSpace = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("space-v1".toByteArray())
        val blockedId = "custom|$encFav|$encSpace|blocked"
        h.repository.upsert(record(id = blockedId, sourceId = "image:blocked", vector = floatArrayOf(0f, 1f)))

        val page = h.core.call(
            "vectors.upsert_batch",
            mapOf(
                "collection" to "fav",
                "items" to listOf(
                    mapOf("id" to "one", "input" to "alpha", "source_type" to "note", "source_id" to "note:1"),
                    mapOf(
                        "id" to "two",
                        "vector" to listOf(0f, 1f),
                        "space_id" to "space-v1",
                        "source_type" to "custom",
                        "source_id" to "custom:2",
                        "modality" to "image",
                    ),
                    mapOf("id" to "blocked", "input" to "alpha"),
                    mapOf("id" to "bad"),
                ),
            ),
        )
        assertEquals(setOf("items", "next_cursor"), page.keys)
        assertNull(page["next_cursor"])
        @Suppress("UNCHECKED_CAST")
        val batchItems = page["items"] as List<Map<String, Any?>>
        assertEquals(4, batchItems.size)
        assertEquals("one", batchItems[0]["id"])
        assertEquals("fav", batchItems[0]["collection"])
        assertTrue((batchItems[0]["record_id"] as String).startsWith("custom|"))
        assertEquals(2, batchItems[0]["dimensions"])
        assertEquals("two", batchItems[1]["id"])
        assertEquals("error", batchItems[2]["kind"])
        assertEquals("ID_CONFLICT", batchItems[2]["code"])
        assertEquals("error", batchItems[3]["kind"])
        assertEquals("INVALID_ARGUMENT", batchItems[3]["code"])
        assertNotNull(h.repository.get("sys"))
        assertEquals("image:blocked", h.repository.get(blockedId)!!.sourceId)
        assertEquals(2L, h.core.call("vectors.count", mapOf("collection" to "fav"))["value"])

        val deletePage = h.core.call(
            "vectors.delete_batch",
            mapOf(
                "collection" to "fav",
                "items" to listOf(
                    mapOf("id" to "one"),
                    mapOf("record_id" to batchItems[1]["record_id"]),
                    mapOf("id" to "missing"),
                    mapOf("record_id" to "sys"),
                    mapOf("id" to "x", "record_id" to "y"),
                ),
            ),
        )
        assertEquals(setOf("items", "next_cursor"), deletePage.keys)
        @Suppress("UNCHECKED_CAST")
        val deletedItems = deletePage["items"] as List<Map<String, Any?>>
        assertEquals(5, deletedItems.size)
        assertEquals(1L, deletedItems[0]["value"])
        assertEquals("one", deletedItems[0]["id"])
        assertEquals(1L, deletedItems[1]["value"])
        assertEquals(batchItems[1]["record_id"], deletedItems[1]["record_id"])
        assertEquals(0L, deletedItems[2]["value"])
        assertEquals(0L, deletedItems[3]["value"])
        assertEquals("error", deletedItems[4]["kind"])
        assertEquals("INVALID_ARGUMENT", deletedItems[4]["code"])
        assertNotNull(h.repository.get("sys"))
        assertNotNull(h.repository.get(blockedId))
        assertEquals(0L, h.core.call("vectors.count", mapOf("collection" to "fav"))["value"])

        expectError("PERMISSION_DENIED") {
            h.core.call("vectors.upsert_batch", mapOf("collection" to "system", "items" to emptyList<Any?>()))
        }
        expectError("PERMISSION_DENIED") {
            h.core.call("vectors.delete_batch", mapOf("collection" to "system", "items" to emptyList<Any?>()))
        }
    }

    private class DirectMediaBackend : MediaActionsBackend {
        override val deviceToken: ByteArray = ByteArray(32) { (it + 1).toByte() }

        override fun accessStatus(): MediaAccessStatus = MediaAccessStatus("full", "full")
        override fun listAlbums(): List<Album> = emptyList()
        override fun queryMedia(query: MediaQuery): MediaPage = MediaPage(emptyList(), null, false)
        override fun getMedia(id: String): MediaItem = MediaItem(
            id = id,
            uri = "content://media/external_primary/images/media/1",
            type = "image",
            displayName = "one.jpg",
            mimeType = "image/jpeg",
            albumId = null,
            albumName = null,
            version = "v1",
            width = 10,
            height = 10,
            rotationDegrees = 0,
            sizeBytes = 3,
            durationMs = null,
            takenAt = null,
            addedAt = null,
            modifiedAt = null,
        )
        override fun readMedia(item: MediaItem, maxBytes: Int): ByteArray =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        override fun thumbnail(itemId: String, width: Int, height: Int, mimeType: String): MediaThumbnail =
            throw UnsupportedOperationException()
        override fun videoInfo(uri: String): VideoInfo = throw UnsupportedOperationException()
        override fun videoFrame(uri: String, positionMs: Long, options: FrameOptions): VideoFrame =
            throw UnsupportedOperationException()
        override fun videoFrames(uri: String, request: ExtractRequest, options: FrameOptions): List<VideoFrame> =
            throw UnsupportedOperationException()
        override fun audioTracks(uri: String): List<AudioTrackInfo> = emptyList()
        override fun audioChunks(request: VideoAudioRequest): List<AudioChunk> = emptyList()
        override fun normalizeImage(data: ByteArray, mimeType: String?): NormalizedImage =
            NormalizedImage(data, mimeType ?: "image/jpeg")
    }
}
