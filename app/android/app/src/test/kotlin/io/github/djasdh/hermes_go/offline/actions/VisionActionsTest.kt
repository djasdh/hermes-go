package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.MemeModelInfo
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionOptions
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionResult
import io.github.djasdh.hermes_go.offline.models.OfflineModelErrorCode
import io.github.djasdh.hermes_go.offline.models.OfflineModelException
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorRules
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionActionsTest {
    @Test fun embeddingWeightsCannotBeSelectedAsVisionModel() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            File(dir, VectorActions.EMBEDDING_MODEL_FILE).writeText("embedding")
            val resolver = LocalModelPathResolver(listOf(dir), dir)
            expectActionError("MODEL_UNAVAILABLE") { resolver.resolve(null) }
            val vision = File(dir, "vision.litertlm").apply { writeText("vision") }
            assertEquals(vision.canonicalPath, resolver.resolve(null))
        } finally {
            dir.deleteRecursively()
        }
    }
    private val tempDirs = mutableListOf<java.nio.file.Path>()

    @After
    fun cleanup() {
        tempDirs.forEach { it.toFile().deleteRecursively() }
    }

    private fun tempDir(prefix: String): File {
        val base = File("build/tmp/offline-vision-tests").apply { mkdirs() }
        val dir = Files.createTempDirectory(base.toPath(), prefix)
        tempDirs.add(dir)
        return dir.toFile().absoluteFile
    }

    private fun snapshot(
        kind: String = "image",
        ref: String = "image:1",
        version: String = "v1",
    ): Map<String, Any?> = linkedMapOf("kind" to kind, "ref" to ref, "version" to version)

    private class FakeResources(var version: String = "v1") {
        val resolved = mutableListOf<Any?>()
        fun resolve(resource: Any?): ResolvedResource {
            resolved += resource
            val kind: String
            val ref: String
            when (resource) {
                is String -> {
                    val parts = resource.split(':', limit = 2)
                    kind = if (parts.size == 2) parts[0] else "image"
                    ref = resource
                }
                is Map<*, *> -> {
                    kind = (resource["kind"] as? String) ?: "image"
                    ref = (resource["ref"] as? String)
                        ?: throw VisionActionException("INVALID_ARGUMENT", "缺少 ref")
                }
                else -> throw VisionActionException("INVALID_ARGUMENT", "resource 无效")
            }
            if (ref == "image:deleted") {
                throw VisionActionException("NOT_FOUND", "资源不存在：$ref")
            }
            return ResolvedResource(kind = kind, ref = ref, version = version)
        }
    }

    private class FakeModelSession(
        override val info: MemeModelInfo,
        var resultProvider: (ImageInput, MemeRecognitionOptions) -> MemeRecognitionResult,
        var error: Throwable? = null,
    ) : VisionModelSession {
        var closed = false
        var lastOptions: MemeRecognitionOptions? = null
        var lastImage: ImageInput? = null

        override fun recognize(input: ImageInput, options: MemeRecognitionOptions): MemeRecognitionResult {
            lastImage = input
            lastOptions = options
            error?.let { throw it }
            return resultProvider(input, options)
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeModelOpener(
        var info: MemeModelInfo = MemeModelInfo(
            modelId = "fake-meme",
            version = "1.0",
            backend = "CPU",
            fileSize = 1234,
            capabilities = listOf("text", "image", "text_generation"),
        ),
        var resultProvider: (ImageInput, MemeRecognitionOptions) -> MemeRecognitionResult = { _, options ->
            defaultResult(
                visibleText = if (options.extractText) "没事" else null,
                description = if (options.describeImage) "一只橘猫趴在窗台上" else null,
                tone = if (options.analyzeEmotion) "轻松" else null,
                meaning = if (options.analyzeMeaning) "分享日常" else null,
                subjects = if (options.describeImage) listOf("猫") else emptyList(),
                actions = if (options.describeImage) listOf("趴着") else emptyList(),
                emotions = if (options.analyzeEmotion) listOf("平静") else emptyList(),
                tags = if (options.generateTags) listOf("猫", "日常") else emptyList(),
                usage = if (options.analyzeMeaning) listOf("聊天") else emptyList(),
                aliases = if (options.analyzeMeaning) listOf("橘猫") else emptyList(),
            )
        },
    ) {
        val opened = mutableListOf<Triple<String, Int?, Int?>>()
        var lastSession: FakeModelSession? = null
        var openError: Throwable? = null

        fun open(path: String, threads: Int?, maxOutputTokens: Int?): VisionModelSession {
            opened += Triple(path, threads, maxOutputTokens)
            openError?.let { throw it }
            val session = FakeModelSession(info, resultProvider)
            lastSession = session
            return session
        }
    }

    private class FakeImageLoader {
        val loaded = mutableListOf<Any?>()
        var error: Throwable? = null
        var bytes: ByteArray = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 7, 8, 9,
        )

        fun load(resource: Any?): ImageInput {
            loaded += resource
            error?.let { throw it }
            return ImageInput(data = bytes, mimeType = "image/png")
        }
    }

    private class FakeEmbedder(
        var available: Boolean = true,
        var errorCode: OfflineModelErrorCode = OfflineModelErrorCode.NOT_LOADED,
    ) {
        val inputs = mutableListOf<String>()
        var lastRecord: VectorRecord? = null

        fun embed(text: String): VectorRecord {
            inputs += text
            if (!available) {
                throw OfflineModelException(errorCode, "嵌入模型不可用")
            }
            val vector = when {
                "测试别名" in text -> floatArrayOf(0f, 1f, 0f)
                "猫" in text -> floatArrayOf(1f, 0f, 0f)
                else -> floatArrayOf(0.5f, 0.5f, 0f)
            }
            return VectorRecord(
                id = "embed-derived-id",
                spaceId = "embedding|fake-embed|1|dim=3|normalize=true",
                sourceType = "text",
                sourceId = "query",
                modality = "text",
                vector = vector,
                createdAt = 50L,
                updatedAt = 50L,
            ).also { lastRecord = it }
        }
    }

    private class FakeVectorIndex : VisionVectorIndex {
        val records = LinkedHashMap<String, VectorRecord>()
        val deleted = mutableListOf<String>()
        var failDelete = false
        var failReplace = false

        override fun find(sourceId: String): VectorRecord? = records[sourceId]

        override fun replace(record: VectorRecord) {
            if (failReplace) throw IllegalStateException("写入向量失败")
            VectorRules.validateRecord(record)
            records[record.sourceId] = record
        }

        override fun delete(sourceId: String): Boolean {
            if (failDelete) throw IllegalStateException("删除向量失败")
            deleted += sourceId
            return records.remove(sourceId) != null
        }
    }

    private class Harness(
        val dir: File = File("build/tmp/unused"),
        val resources: FakeResources = FakeResources(),
        val opener: FakeModelOpener = FakeModelOpener(),
        val images: FakeImageLoader = FakeImageLoader(),
        val embedder: FakeEmbedder = FakeEmbedder(),
        val vectorIndex: FakeVectorIndex = FakeVectorIndex(),
    ) {
        var now = 10_000L
        var modelPath: (String?) -> String = { requested ->
            requested?.takeIf { it.isNotBlank() } ?: "/private/models/meme.litertlm"
        }
        val storeFile = File(dir, "annotations.json")

        fun deps(): VisionDependencies = VisionDependencies(
            resolveResource = resources::resolve,
            loadImage = images::load,
            embedText = embedder::embed,
            vectorIndex = vectorIndex,
            resolveModelPath = { modelPath(it) },
            openModel = opener::open,
            annotationStore = AnnotationStore(storeFile),
            clock = { now },
        )

        fun actions(): VisionActions = VisionActions(deps())
    }

    private fun newHarness(): Harness = Harness(dir = tempDir("vision-"))

    private fun expectActionError(code: String, block: () -> Unit): VisionActionException {
        val error = assertThrows(VisionActionException::class.java) { block() }
        assertEquals(error.message, code, error.code)
        return error
    }

    @Test
    fun visionDescribeLoadsLocalImageRecognizesAndPersistsIndexedBaseline() {
        val h = newHarness()
        val actions = h.actions()
        val out = actions.call(
            "vision",
            mapOf("action" to "describe", "resource" to "image:1", "model_path" to "/private/models/meme.litertlm"),
        )
        assertEquals("一只橘猫趴在窗台上", out["description"])
        assertEquals("image:1", out["ref"])
        assertEquals("image", out["kind"])
        assertEquals("v1", out["resource_version"])
        assertEquals("fake-meme", out["model_id"])
        assertEquals("indexed", out["index_status"])
        assertEquals(true, out["indexed"])
        assertEquals(0L, out["annotation_revision"])
        assertEquals(listOf("image:1"), h.resources.resolved)
        assertEquals(listOf("image:1"), h.images.loaded)
        assertEquals(listOf(Triple("/private/models/meme.litertlm", null, null)), h.opener.opened)
        assertTrue(h.opener.lastSession!!.closed)
        val options = h.opener.lastSession!!.lastOptions!!
        assertTrue(options.describeImage)
        assertFalse(options.extractText)
        assertTrue(h.embedder.inputs.last().contains("一只橘猫趴在窗台上"))
        val vector = h.vectorIndex.records.getValue("image:1")
        assertEquals("annotation", vector.sourceType)
        assertEquals("image:1", vector.sourceId)
        assertEquals("text", vector.modality)
        assertEquals("annotation:image:1", vector.id)
        assertEquals(1f, vector.vector[0], 0f)
        assertEquals(0f, vector.vector[1], 0f)

        val got = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(true, got["exists"])
        assertEquals(0L, got["revision"])
        assertEquals("一只橘猫趴在窗台上", got["description"])
        assertEquals(false, got["corrected"])
        assertEquals("indexed", got["index_status"])
        assertEquals(mapOf("kind" to "image", "ref" to "image:1", "version" to "v1"), got["resource"])
    }

    @Test
    fun visionExtractTextAndAnalyzeOnlyRequestSupportedOptions() {
        val h = newHarness()
        val actions = h.actions()
        val text = actions.call("vision", mapOf("action" to "extract_text", "resource" to "image:1"))
        assertEquals("没事", text["text"])
        assertEquals("没事", text["visible_text"])
        assertNull(text["description"])
        val textOptions = h.opener.lastSession!!.lastOptions!!
        assertTrue(textOptions.extractText)
        assertFalse(textOptions.describeImage)
        assertFalse(textOptions.analyzeEmotion)
        assertFalse(textOptions.analyzeMeaning)
        assertFalse(textOptions.generateTags)

        val analyzed = actions.call(
            "vision",
            mapOf("action" to "analyze", "resource" to "image:1", "language" to "en", "generate_tags" to false),
        )
        assertEquals("一只橘猫趴在窗台上", analyzed["description"])
        assertEquals("没事", analyzed["visible_text"])
        assertEquals(true, analyzed["is_meme"])
        assertEquals("分享日常", analyzed["meaning"])
        assertTrue((analyzed["tags"] as List<*>).isEmpty())
        val analyzeOptions = h.opener.lastSession!!.lastOptions!!
        assertEquals("en", analyzeOptions.language)
        assertTrue(analyzeOptions.extractText)
        assertTrue(analyzeOptions.describeImage)
        assertTrue(analyzeOptions.analyzeEmotion)
        assertTrue(analyzeOptions.analyzeMeaning)
        assertFalse(analyzeOptions.generateTags)

        val meme = actions.call("vision", mapOf("action" to "recognize_meme", "resource" to "image:1"))
        assertEquals(true, meme["is_meme"])
        assertEquals("没事", meme["visible_text"])
        assertEquals(listOf("猫", "日常"), meme["tags"])
    }

    @Test
    fun visionRecognizeFailureClosesSessionAndRejectsWrongKindsAndCapabilities() {
        val h = newHarness()
        h.opener.resultProvider = { _, _ ->
            throw OfflineModelException(OfflineModelErrorCode.INFERENCE_FAILED, "推理失败")
        }
        expectActionError("INFERENCE_FAILED") {
            h.actions().call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        }
        assertTrue(h.opener.lastSession!!.closed)

        val wrongKind = newHarness()
        expectActionError("INVALID_ARGUMENT") {
            wrongKind.actions().call(
                "vision",
                mapOf("action" to "describe", "resource" to mapOf("kind" to "video", "ref" to "video:1")),
            )
        }
        assertTrue(wrongKind.opener.opened.isEmpty())
        assertTrue(wrongKind.images.loaded.isEmpty())

        val textOnly = newHarness()
        textOnly.opener.info = textOnly.opener.info.copy(capabilities = listOf("text", "text_generation"))
        expectActionError("MODEL_UNAVAILABLE") {
            textOnly.actions().call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        }
        assertTrue(textOnly.opener.lastSession!!.closed)

        expectActionError("MODEL_UNAVAILABLE") {
            val missing = newHarness()
            missing.modelPath = { throw VisionActionException("MODEL_UNAVAILABLE", "未找到本地模型") }
            missing.actions().call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        }
    }

    @Test
    fun annotationUpdateCreatesRevisionConflictsOnStaleWritesAndResetsToBaseline() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        val changed = actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("测试别名")),
            ),
        )
        assertEquals(1L, changed["revision"])
        assertEquals(listOf("测试别名"), changed["tags"])
        assertEquals(true, changed["corrected"])
        assertEquals("indexed", changed["index_status"])
        assertEquals(1f, h.vectorIndex.records.getValue("image:1").vector[1], 0f)
        assertTrue(h.embedder.inputs.last().contains("测试别名"))
        assertFalse(h.embedder.inputs.last().contains("日常"))

        val conflict = expectActionError("REVISION_CONFLICT") {
            actions.call(
                "annotation",
                mapOf(
                    "action" to "update",
                    "resource" to "image:1",
                    "expected_revision" to 0,
                    "changes" to mapOf("tags" to listOf("过期")),
                ),
            )
        }
        assertEquals(1L, (conflict.details as Map<*, *>)["current_revision"])
        val afterConflict = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(listOf("测试别名"), afterConflict["tags"])
        assertEquals(1L, afterConflict["revision"])

        // 新实例模拟重启：从文件重新读取，版本和显式修改都保留。
        val restarted = VisionActions(
            VisionDependencies(
                resolveResource = h.resources::resolve,
                loadImage = h.images::load,
                embedText = h.embedder::embed,
                vectorIndex = h.vectorIndex,
                resolveModelPath = h.modelPath,
                openModel = h.opener::open,
                annotationStore = AnnotationStore(h.storeFile),
                clock = { h.now },
            ),
        )
        val reloaded = restarted.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(1L, reloaded["revision"])
        assertEquals(listOf("测试别名"), reloaded["tags"])
        assertEquals("一只橘猫趴在窗台上", reloaded["description"])

        val reset = restarted.call(
            "annotation",
            mapOf("action" to "reset", "resource" to "image:1", "expected_revision" to 1),
        )
        assertEquals(2L, reset["revision"])
        assertEquals(false, reset["corrected"])
        assertEquals(true, reset["reset"])
        assertEquals(emptyList<String>(), reset["tags"])
        assertEquals("一只橘猫趴在窗台上", reset["description"])
        assertEquals("indexed", reset["index_status"])
        assertFalse(h.embedder.inputs.last().contains("测试别名"))
        assertTrue(h.embedder.inputs.last().contains("一只橘猫趴在窗台上"))
        assertEquals(1f, h.vectorIndex.records.getValue("image:1").vector[0], 0f)

        expectActionError("REVISION_CONFLICT") {
            restarted.call(
                "annotation",
                mapOf("action" to "reset", "resource" to "image:1", "expected_revision" to 1),
            )
        }
    }

    @Test
    fun annotationDeleteRemovesRecordAndVectorAfterCheckingRevision() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("测试别名")),
            ),
        )
        expectActionError("REVISION_CONFLICT") {
            actions.call(
                "annotation",
                mapOf("action" to "delete", "resource" to "image:1", "expected_revision" to 0),
            )
        }
        assertNotNull(h.vectorIndex.records["image:1"])

        val deleted = actions.call(
            "annotation",
            mapOf("action" to "delete", "resource" to "image:1", "expected_revision" to 1),
        )
        assertEquals(true, deleted["deleted"])
        assertEquals(1L, deleted["revision"])
        assertEquals(true, deleted["vector_deleted"])
        assertNull(h.vectorIndex.records["image:1"])

        val got = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(false, got["exists"])
        assertEquals(0L, got["revision"])
        assertEquals("not_indexed", got["index_status"])

        val again = actions.call("annotation", mapOf("action" to "delete", "resource" to "image:1"))
        assertEquals(false, again["deleted"])
        assertEquals(0L, again["revision"])
    }

    @Test
    fun annotationUpdatePersistsWithoutEmbeddingModelAndReportsPendingIndex() {
        val h = newHarness()
        h.embedder.available = false
        val actions = h.actions()
        val updated = actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("测试别名"), "description" to "用户写下的描述"),
            ),
        )
        assertEquals(1L, updated["revision"])
        assertEquals("pending_model", updated["index_status"])
        assertEquals(false, updated["indexed"])
        assertEquals("NOT_LOADED", updated["index_error_code"])
        assertNull(h.vectorIndex.records["image:1"])

        val reloaded = VisionActions(
            VisionDependencies(
                resolveResource = h.resources::resolve,
                loadImage = h.images::load,
                embedText = h.embedder::embed,
                vectorIndex = h.vectorIndex,
                resolveModelPath = h.modelPath,
                openModel = h.opener::open,
                annotationStore = AnnotationStore(h.storeFile),
                clock = { h.now },
            ),
        ).call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(listOf("测试别名"), reloaded["tags"])
        assertEquals("用户写下的描述", reloaded["description"])
        assertEquals("pending_model", reloaded["index_status"])

        h.embedder.available = true
        val rebuilt = actions.call(
            "annotation",
            mapOf("action" to "rebuild", "resource" to "image:1", "expected_revision" to 1),
        )
        assertEquals(true, rebuilt["rebuilt"])
        assertEquals(1L, rebuilt["revision"])
        assertEquals("indexed", rebuilt["index_status"])
        assertEquals(listOf("测试别名"), rebuilt["tags"])
        assertEquals("用户写下的描述", rebuilt["description"])
        assertNotNull(h.vectorIndex.records["image:1"])
        assertTrue(h.embedder.inputs.last().contains("测试别名"))
        assertTrue(h.embedder.inputs.last().contains("用户写下的描述"))
    }

    @Test
    fun annotationUpdateRemovesStaleVectorWhenReindexFailsAndRebuildIndexesAll() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "describe", "resource" to mapOf("kind" to "image", "ref" to "image:1")))
        assertNotNull(h.vectorIndex.records["image:1"])

        h.embedder.available = false
        val pending = actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("需重建")),
            ),
        )
        assertEquals("pending_model", pending["index_status"])
        assertNull(h.vectorIndex.records["image:1"])

        actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:2",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("第二张")),
            ),
        )
        assertNull(h.vectorIndex.records["image:2"])

        h.embedder.available = true
        val rebuilt = actions.call("annotation", mapOf("action" to "rebuild"))
        assertEquals(2L, rebuilt["total"])
        assertEquals(2L, rebuilt["indexed_count"])
        assertEquals("indexed", rebuilt["index_status"])
        assertNotNull(h.vectorIndex.records["image:1"])
        assertNotNull(h.vectorIndex.records["image:2"])
        assertTrue(h.embedder.inputs.any { "需重建" in it })
        assertTrue(h.embedder.inputs.any { "第二张" in it })
    }

    @Test
    fun reRecognitionPreservesExplicitChangesAndResetRestoresNewBaseline() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "analyze", "resource" to "image:1"))
        actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("用户标签"), "description" to "用户描述"),
            ),
        )

        h.opener.resultProvider = { _, options ->
            defaultResult(
                visibleText = if (options.extractText) "新配文" else null,
                description = if (options.describeImage) "新模型描述" else null,
                tags = if (options.generateTags) listOf("新模型标签") else emptyList(),
            )
        }
        val second = actions.call("vision", mapOf("action" to "analyze", "resource" to "image:1"))
        assertEquals("新模型描述", second["description"])
        assertEquals(2L, second["annotation_revision"])
        val preserved = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(2L, preserved["revision"])
        assertEquals(listOf("用户标签"), preserved["tags"])
        assertEquals("用户描述", preserved["description"])
        assertTrue(h.embedder.inputs.last().contains("用户标签"))
        assertTrue(h.embedder.inputs.last().contains("用户描述"))
        assertFalse(h.embedder.inputs.last().contains("新模型标签"))

        val reset = actions.call(
            "annotation",
            mapOf("action" to "reset", "resource" to "image:1", "expected_revision" to 2),
        )
        assertEquals(3L, reset["revision"])
        assertEquals(listOf("新模型标签"), reset["tags"])
        assertEquals("新模型描述", reset["description"])
        assertTrue(h.embedder.inputs.last().contains("新模型描述"))
    }

    @Test
    fun resourceVersionChangeIsVisibleAndRejectedUntilReRecognitionRebuilds() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("tags" to listOf("显式修改")),
            ),
        )

        h.resources.version = "v2"
        val got = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(true, got["resource_changed"])
        assertEquals("stale", got["index_status"])
        assertEquals("v1", got["resource_version"])
        assertEquals("v2", got["current_resource_version"])

        expectActionError("RESOURCE_CHANGED") {
            actions.call(
                "annotation",
                mapOf(
                    "action" to "update",
                    "resource" to "image:1",
                    "expected_revision" to 1,
                    "changes" to mapOf("tags" to listOf("另一份")),
                ),
            )
        }

        h.opener.resultProvider = { _, options ->
            defaultResult(
                visibleText = if (options.extractText) null else null,
                description = if (options.describeImage) "版本二画面" else null,
            )
        }
        val reRecognized = actions.call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        assertEquals(2L, reRecognized["annotation_revision"])
        assertEquals("v2", reRecognized["resource_version"])
        val after = actions.call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertEquals(false, after["resource_changed"])
        assertEquals("v2", after["resource_version"])
        assertEquals(listOf("显式修改"), after["tags"])
        assertEquals("版本二画面", after["description"])
    }

    @Test
    fun annotationChangesSupportExplicitNullClearingAndRejectInvalidInput() {
        val h = newHarness()
        val actions = h.actions()
        actions.call("vision", mapOf("action" to "describe", "resource" to "image:1"))
        val cleared = actions.call(
            "annotation",
            mapOf(
                "action" to "update",
                "resource" to "image:1",
                "expected_revision" to 0,
                "changes" to mapOf("description" to null, "tags" to emptyList<String>()),
            ),
        )
        assertEquals(true, cleared.containsKey("description"))
        assertNull(cleared["description"])
        assertEquals(emptyList<String>(), cleared["tags"])
        assertTrue((cleared["changes"] as Map<*, *>).containsKey("description"))
        assertNull((cleared["changes"] as Map<*, *>)["description"])

        val reloaded = VisionActions(
            VisionDependencies(
                resolveResource = h.resources::resolve,
                loadImage = h.images::load,
                embedText = h.embedder::embed,
                vectorIndex = h.vectorIndex,
                resolveModelPath = h.modelPath,
                openModel = h.opener::open,
                annotationStore = AnnotationStore(h.storeFile),
                clock = { h.now },
            ),
        ).call("annotation", mapOf("action" to "get", "resource" to "image:1"))
        assertNull(reloaded["description"])
        assertEquals(emptyList<String>(), reloaded["tags"])

        expectActionError("INVALID_ARGUMENT") {
            actions.call(
                "annotation",
                mapOf(
                    "action" to "update",
                    "resource" to "image:1",
                    "expected_revision" to 1,
                    "changes" to mapOf("tags" to "不是列表"),
                ),
            )
        }
        expectActionError("INVALID_ARGUMENT") {
            actions.call(
                "annotation",
                mapOf(
                    "action" to "update",
                    "resource" to "image:1",
                    "expected_revision" to 1,
                    "changes" to mapOf("unknown_field" to "x"),
                ),
            )
        }
        expectActionError("INVALID_ARGUMENT") {
            actions.call("annotation", mapOf("action" to "explode", "resource" to "image:1"))
        }
        expectActionError("INVALID_ARGUMENT") {
            actions.call("annotation", mapOf("action" to "get"))
        }
        expectActionError("INVALID_ARGUMENT") {
            actions.call("vision", mapOf("action" to "describe", "resource" to "image:1", "extra" to true))
        }
    }

    @Test
    fun localModelPathResolverOnlyAcceptsPrivateLocalFilesAndDiscoversDefault() {
        val root = tempDir("private-root-")
        val models = File(root, "models").apply { mkdirs() }
        val accepted = File(models, "vision.litertlm").apply { writeBytes("fake-model".toByteArray()) }
        val outside = File(tempDir("outside-"), "external.litertlm").apply { writeBytes("bad".toByteArray()) }
        val resolver = LocalModelPathResolver(
            privateRoots = listOf(root),
            defaultModelDir = models,
        )
        assertEquals(accepted.canonicalPath, resolver.resolve(null))
        assertEquals(accepted.canonicalPath, resolver.resolve(accepted.path))
        expectActionError("PERMISSION_DENIED") { resolver.resolve(outside.path) }
        expectActionError("PERMISSION_DENIED") { resolver.resolve("https://example.com/model.litertlm") }
        expectActionError("MODEL_UNAVAILABLE") { resolver.resolve(File(root, "missing.litertlm").path) }

        val emptyRoot = tempDir("empty-root-")
        val emptyResolver = LocalModelPathResolver(
            privateRoots = listOf(emptyRoot),
            defaultModelDir = File(emptyRoot, "models"),
        )
        expectActionError("MODEL_UNAVAILABLE") { emptyResolver.resolve(null) }

        // 通过依赖接入真实路径校验：本地私有模型可加载，外部路径拒绝且不触达打开器。
        val h = newHarness()
        val privateRoot = tempDir("app-private-")
        val privateModels = File(privateRoot, "models").apply { mkdirs() }
        val modelFile = File(privateModels, "gemma.litertlm").apply { writeBytes("model".toByteArray()) }
        h.modelPath = LocalModelPathResolver(listOf(privateRoot), privateModels)::resolve
        val out = h.actions().call(
            "vision",
            mapOf("action" to "describe", "resource" to "image:1", "model_path" to modelFile.path, "threads" to 2),
        )
        assertEquals("indexed", out["index_status"])
        assertEquals(Triple(modelFile.canonicalPath, 2, null), h.opener.opened.last())

        val rejected = newHarness()
        rejected.modelPath = LocalModelPathResolver(listOf(privateRoot), privateModels)::resolve
        expectActionError("PERMISSION_DENIED") {
            rejected.actions().call(
                "vision",
                mapOf("action" to "describe", "resource" to "image:1", "model_path" to outside.path),
            )
        }
        assertTrue(rejected.opener.opened.isEmpty())
    }

    @Test
    fun resourceSnapshotParserHandlesDirectNestedAndErrorShapes() {
        val direct = ResourceSnapshotParser.parse(
            mapOf("kind" to "image", "ref" to "image:1", "version" to null),
            "image:1",
        )
        assertEquals(ResolvedResource("image", "image:1", ""), direct)
        val nested = ResourceSnapshotParser.parse(
            mapOf(
                "ok" to true,
                "resource" to mapOf("kind" to "image", "ref" to "image:2", "version" to "v9"),
            ),
            mapOf("kind" to "image", "ref" to "image:2"),
        )
        assertEquals(ResolvedResource("image", "image:2", "v9"), nested)
        val error = expectActionError("NOT_FOUND") {
            ResourceSnapshotParser.parse(
                mapOf("ok" to false, "error" to mapOf("code" to "NOT_FOUND", "message" to "已删除")),
                "image:deleted",
            )
        }
        assertEquals("已删除", error.message)
        expectActionError("NOT_FOUND") {
            ResourceSnapshotParser.parse(
                mapOf("kind" to "image", "ref" to "image:1", "valid" to false, "status" to "DELETED"),
                "image:1",
            )
        }
        expectActionError("PERMISSION_DENIED") {
            ResourceSnapshotParser.parse(
                mapOf("kind" to "image", "ref" to "image:1", "readable" to false, "status" to "PERMISSION_DENIED"),
                "image:1",
            )
        }
    }

    private companion object {
        fun defaultResult(
            visibleText: String? = "没事",
            description: String? = "一只橘猫趴在窗台上",
            tone: String? = "轻松",
            meaning: String? = "分享日常",
            subjects: List<String> = listOf("猫"),
            actions: List<String> = listOf("趴着"),
            emotions: List<String> = listOf("平静"),
            tags: List<String> = listOf("猫", "日常"),
            usage: List<String> = listOf("聊天"),
            aliases: List<String> = listOf("橘猫"),
        ): MemeRecognitionResult = MemeRecognitionResult(
            id = "meme-1",
            sourceRef = null,
            isMeme = true,
            visibleText = visibleText,
            description = description,
            tone = tone,
            meaning = meaning,
            subjects = subjects,
            actions = actions,
            emotions = emotions,
            tags = tags,
            usage = usage,
            aliases = aliases,
            uncertain = false,
            elapsedMs = 12L,
            revision = 1L,
            modifiedBy = "model",
            modifiedAt = 1_000L,
            corrected = false,
            reason = null,
        )
    }
}
