package io.github.djasdh.hermes_go.offline.models

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MemeRecognizerTest {
    private val tempDirs = mutableListOf<java.nio.file.Path>()

    @After
    fun cleanup() {
        for (dir in tempDirs) dir.toFile().deleteRecursively()
    }

    private fun tempDir(prefix: String): java.nio.file.Path {
        val base = File("build/tmp/offline-model-tests").apply { mkdirs() }
        return Files.createTempDirectory(base.toPath(), prefix)
    }

    private fun modelFile(name: String = "meme-model.litertlm", content: ByteArray = "meme-v1".toByteArray()): File {
        val dir = tempDir("hermes-meme-test")
        tempDirs.add(dir)
        return File(dir.toFile(), name).apply { writeBytes(content) }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun pngBytes(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 7, 8, 9,
    )

    private fun jpegBytes(): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1)

    private fun expectModelError(code: OfflineModelErrorCode, block: () -> Unit): OfflineModelException {
        try {
            block()
        } catch (error: OfflineModelException) {
            assertEquals("错误码不符：${error.message}", code, error.code)
            return error
        } catch (error: Throwable) {
            throw AssertionError("期望 OfflineModelException($code)，实际为 $error", error)
        }
        throw AssertionError("期望抛出 OfflineModelException($code)")
    }

    private class RecordingRecognitionRuntime(
        val config: MemeRecognitionConfig,
        val factory: RecordingRecognitionFactory,
    ) : RecognitionRuntime {
        var initializeCalls = 0
        var closeCalls = 0
        var lastImage: ByteArray? = null
        var lastSystemPrompt: String? = null
        var lastPrompt: String? = null

        override fun initialize() {
            initializeCalls++
            factory.initializeError?.let { throw it }
        }

        override fun metadata(): RecognitionRuntimeMetadata = factory.metadata

        override fun generate(
            imageBytes: ByteArray,
            systemPrompt: String,
            prompt: String,
        ): String {
            lastImage = imageBytes
            lastSystemPrompt = systemPrompt
            lastPrompt = prompt
            factory.generateError?.let { throw it }
            return factory.rawOutput
        }

        override fun close() {
            closeCalls++
        }
    }

    private class RecordingRecognitionFactory(
        var metadata: RecognitionRuntimeMetadata = RecognitionRuntimeMetadata(
            capabilities = listOf("text", "image", "text_generation"),
        ),
        var initializeError: Throwable? = null,
        var generateError: Throwable? = null,
        var rawOutput: String = """{"isMeme":true}""",
    ) : RecognitionRuntimeFactory {
        var createdConfig: MemeRecognitionConfig? = null
        lateinit var runtime: RecordingRecognitionRuntime

        override fun create(config: MemeRecognitionConfig): RecognitionRuntime {
            createdConfig = config
            runtime = RecordingRecognitionRuntime(config, this)
            return runtime
        }
    }

    private class RecordingImageTransformer(
        var failure: Throwable? = null,
    ) : ImageTransformer {
        var calls = 0

        override fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray {
            calls++
            failure?.let { throw it }
            return encoded + byteArrayOf(11)
        }
    }

    private fun sampleResult(): MemeRecognitionResult = MemeRecognitionResult(
        id = "meme-1",
        sourceRef = "media://1",
        isMeme = true,
        visibleText = "没事",
        description = "猫猫流泪",
        tone = "搞笑",
        meaning = "自嘲",
        subjects = listOf("猫"),
        actions = listOf("流泪"),
        emotions = listOf("好笑"),
        tags = listOf("猫", "自嘲"),
        usage = listOf("聊天"),
        aliases = listOf("我没事"),
        uncertain = false,
        elapsedMs = 42,
        revision = 1,
        modifiedBy = "model",
        modifiedAt = 100,
        corrected = false,
        reason = null,
    )

    private fun offlineRecognizer(
        factory: RecordingRecognitionFactory = RecordingRecognitionFactory(),
        transformer: RecordingImageTransformer = RecordingImageTransformer(),
        clock: () -> Long = { 1_000L },
        ids: () -> String = { "generated-id" },
    ): MemeRecognizer = MemeRecognizer(
        config = MemeRecognitionConfig("unused.litertlm"),
        runtimeFactory = factory,
        imageTransformer = transformer,
        clock = clock,
        idGenerator = ids,
    )

    @Test
    fun loadsOnCpuRecognizesImageAndRespectsOptions() {
        val file = modelFile()
        val factory = RecordingRecognitionFactory(
            rawOutput = """
                ```json
                {"isMeme":true,"visibleText":" 没事 ","description":"笑着流泪的猫","tone":"强装镇定",
                 "meaning":"反讽","subjects":[" 猫 ","人","猫"],"actions":["流泪"],
                 "emotions":["悲伤","好笑"],"tags":["猫","反讽"],"usage":["聊天"],
                 "aliases":["我没事"],"uncertain":false,"reason":"画面清晰"}
                ```
            """.trimIndent(),
        )
        val transformer = RecordingImageTransformer()
        var now = 1_700_000_000_000L
        var nextId = 0
        val config = MemeRecognitionConfig(file.path, threads = 4, maxOutputTokens = 256)
        val recognizer = MemeRecognizer(
            config = config,
            runtimeFactory = factory,
            imageTransformer = transformer,
            clock = { now },
            idGenerator = { "meme-${++nextId}" },
        )

        assertFalse(recognizer.isLoaded())
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { recognizer.getModelInfo() }
        val info = recognizer.load()
        assertTrue(recognizer.isLoaded())
        assertEquals(config, factory.createdConfig)
        assertEquals(1, factory.runtime.initializeCalls)
        assertEquals("meme-model", info.modelId)
        assertEquals(sha256("meme-v1".toByteArray()), info.version)
        assertEquals("CPU", info.backend)
        assertEquals(file.length(), info.fileSize)
        assertEquals(listOf("text", "image", "text_generation"), info.capabilities)
        assertEquals(info, recognizer.getModelInfo())

        val png = pngBytes()
        val result = recognizer.recognize(
            ImageInput(png, "image/png", rotationDegrees = 90),
            MemeRecognitionOptions(language = "zh-CN"),
        )
        assertEquals(1, transformer.calls)
        assertArrayEquals(png + byteArrayOf(11), factory.runtime.lastImage)
        assertTrue(factory.runtime.lastPrompt!!.contains("zh-CN"))
        assertTrue(factory.runtime.lastPrompt!!.contains("extractText=true"))
        assertTrue(factory.runtime.lastPrompt!!.contains("generateTags=true"))
        assertTrue(factory.runtime.lastSystemPrompt!!.isNotBlank())
        assertEquals("meme-1", result.id)
        assertNull(result.sourceRef)
        assertEquals(true, result.isMeme)
        assertEquals("没事", result.visibleText)
        assertEquals("笑着流泪的猫", result.description)
        assertEquals("强装镇定", result.tone)
        assertEquals("反讽", result.meaning)
        assertEquals(listOf("猫", "人"), result.subjects)
        assertEquals(listOf("流泪"), result.actions)
        assertEquals(listOf("悲伤", "好笑"), result.emotions)
        assertEquals(listOf("猫", "反讽"), result.tags)
        assertEquals(listOf("聊天"), result.usage)
        assertEquals(listOf("我没事"), result.aliases)
        assertFalse(result.uncertain)
        assertEquals("画面清晰", result.reason)
        assertTrue(result.elapsedMs >= 0L)
        assertEquals(MemeRecognizer.INITIAL_REVISION, result.revision)
        assertEquals(MemeRecognizer.MODEL_ACTOR, result.modifiedBy)
        assertEquals(1_700_000_000_000L, result.modifiedAt)
        assertFalse(result.corrected)

        now = 1_700_000_001_000L
        factory.rawOutput = """{"isMeme":false,"visibleText":"不该出现","description":"不该出现","tone":"不该出现","meaning":"不该出现","subjects":["不该出现"],"actions":["不该出现"],"emotions":["不该出现"],"tags":["不该出现"],"usage":["不该出现"],"aliases":["不该出现"],"uncertain":true,"reason":"看不清"}"""
        val masked = recognizer.recognize(
            ImageInput(png, "image/png"),
            MemeRecognitionOptions(
                language = "en",
                extractText = false,
                describeImage = false,
                analyzeEmotion = false,
                analyzeMeaning = false,
                generateTags = false,
            ),
        )
        assertEquals("meme-2", masked.id)
        assertEquals(false, masked.isMeme)
        assertNull(masked.visibleText)
        assertNull(masked.description)
        assertNull(masked.tone)
        assertNull(masked.meaning)
        assertTrue(masked.subjects.isEmpty())
        assertTrue(masked.actions.isEmpty())
        assertTrue(masked.emotions.isEmpty())
        assertTrue(masked.tags.isEmpty())
        assertTrue(masked.usage.isEmpty())
        assertTrue(masked.aliases.isEmpty())
        assertTrue(masked.uncertain)
        assertEquals("看不清", masked.reason)
        assertTrue(factory.runtime.lastPrompt!!.contains("extractText=false"))
        assertTrue(factory.runtime.lastPrompt!!.contains("en"))
        assertNotEquals(result.id, masked.id)

        recognizer.unload()
        assertFalse(recognizer.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { recognizer.getModelInfo() }
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { recognizer.recognize(ImageInput(png, "image/png")) }
        recognizer.unload()
        assertEquals(1, factory.runtime.closeCalls)
    }

    @Test
    fun loadAndRecognitionFailuresAreDistinguishable() {
        val factory = RecordingRecognitionFactory()
        val transformer = RecordingImageTransformer()

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            MemeRecognizer(MemeRecognitionConfig(" "), factory, transformer, { 0L }, { "id" }).load()
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            MemeRecognizer(MemeRecognitionConfig(modelFile().path, threads = 0), factory, transformer, { 0L }, { "id" }).load()
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            MemeRecognizer(MemeRecognitionConfig(modelFile().path, maxOutputTokens = 0), factory, transformer, { 0L }, { "id" }).load()
        }
        val missingDir = tempDir("hermes-meme-missing")
        tempDirs.add(missingDir)
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) {
            MemeRecognizer(
                MemeRecognitionConfig(File(missingDir.toFile(), "missing.litertlm").path),
                factory,
                transformer,
                { 0L },
                { "id" },
            ).load()
        }

        val file = modelFile()
        factory.initializeError = IllegalStateException("native init failed")
        val initFail = MemeRecognizer(MemeRecognitionConfig(file.path), factory, transformer, { 0L }, { "id" })
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) { initFail.load() }
        assertFalse(initFail.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)

        factory.initializeError = null
        factory.metadata = RecognitionRuntimeMetadata(capabilities = listOf("text", "text_generation"))
        val noVision = MemeRecognizer(MemeRecognitionConfig(file.path), factory, transformer, { 0L }, { "id" })
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) { noVision.load() }
        assertFalse(noVision.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)

        factory.metadata = RecognitionRuntimeMetadata(capabilities = listOf("text", "image"))
        factory.rawOutput = """{"isMeme":true,"visibleText":null,"uncertain":true}"""
        val recognizer = MemeRecognizer(MemeRecognitionConfig(file.path), factory, transformer, { 0L }, { "id" })
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { recognizer.getModelInfo() }
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { recognizer.recognize(ImageInput(pngBytes(), "image/png")) }
        recognizer.load()
        expectModelError(OfflineModelErrorCode.ALREADY_LOADED) { recognizer.load() }

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.recognize(ImageInput(pngBytes(), "image/png"), MemeRecognitionOptions(language = " "))
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.recognize(
                ImageInput(pngBytes(), "image/png"),
                MemeRecognitionOptions(language = "x".repeat(65)),
            )
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.recognize(ImageInput(pngBytes(), "image/webp"))
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.recognize(ImageInput(pngBytes(), "image/png", rotationDegrees = 45))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            recognizer.recognize(ImageInput("bad".toByteArray(), "image/png"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            recognizer.recognize(ImageInput(jpegBytes(), "image/png"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            recognizer.recognize(ImageInput(ByteArray(0), "image/png"))
        }
        transformer.failure = IllegalStateException("decode failed")
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            recognizer.recognize(ImageInput(pngBytes(), "image/png", rotationDegrees = 180))
        }
        transformer.failure = null

        factory.generateError = IllegalStateException("native generate failed")
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) {
            recognizer.recognize(ImageInput(pngBytes(), "image/png"))
        }
        factory.generateError = null
        for (bad in listOf("", "not json", "{\"isMeme\":}", "解释文字 {\"isMeme\":true")) {
            factory.rawOutput = bad
            expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) {
                recognizer.recognize(ImageInput(pngBytes(), "image/png"))
            }
        }
        recognizer.unload()
        assertFalse(recognizer.isLoaded())
    }

    @Test
    fun updateResultAppliesPatchClearsFieldsAndIncrementsRevision() {
        val recognizer = offlineRecognizer()
        val current = sampleResult()
        val patch = MemeResultPatch(
            isMeme = FieldUpdate.Set(false),
            visibleText = FieldUpdate.Clear,
            description = FieldUpdate.Set("狗狗大笑"),
            tone = FieldUpdate.Clear,
            subjects = FieldUpdate.Set(listOf("狗", "人")),
            emotions = FieldUpdate.Set(listOf("开心")),
            tags = FieldUpdate.Set(listOf("狗")),
            usage = FieldUpdate.Clear,
            aliases = FieldUpdate.Set(listOf("新别名")),
            reason = FieldUpdate.Set("人工修正"),
        )
        val updated = recognizer.updateResult(current, patch, "agent", 500)
        assertEquals("meme-1", updated.id)
        assertEquals("media://1", updated.sourceRef)
        assertEquals(42, updated.elapsedMs)
        assertEquals(false, updated.isMeme)
        assertNull(updated.visibleText)
        assertEquals("狗狗大笑", updated.description)
        assertNull(updated.tone)
        assertEquals("自嘲", updated.meaning)
        assertEquals(listOf("狗", "人"), updated.subjects)
        assertEquals(listOf("流泪"), updated.actions)
        assertEquals(listOf("开心"), updated.emotions)
        assertEquals(listOf("狗"), updated.tags)
        assertTrue(updated.usage.isEmpty())
        assertEquals(listOf("新别名"), updated.aliases)
        assertEquals("人工修正", updated.reason)
        assertEquals(2L, updated.revision)
        assertEquals("agent", updated.modifiedBy)
        assertEquals(500L, updated.modifiedAt)
        assertTrue(updated.corrected)

        // 原值保持不变。
        assertEquals(true, current.isMeme)
        assertEquals("没事", current.visibleText)
        assertEquals(1L, current.revision)
        assertFalse(current.corrected)

        val noChange = recognizer.updateResult(updated, MemeResultPatch(), "user", 600)
        assertSame(updated, noChange)

        val cleared = recognizer.updateResult(
            updated,
            MemeResultPatch(
                isMeme = FieldUpdate.Clear,
                description = FieldUpdate.Clear,
                meaning = FieldUpdate.Clear,
                reason = FieldUpdate.Clear,
            ),
            "user",
            700,
        )
        assertNull(cleared.isMeme)
        assertNull(cleared.description)
        assertNull(cleared.meaning)
        assertNull(cleared.reason)
        assertEquals("狗狗大笑", updated.description)
        assertEquals(3L, cleared.revision)
        assertTrue(cleared.corrected)
        assertEquals("user", cleared.modifiedBy)
        assertEquals(700L, cleared.modifiedAt)
    }

    @Test
    fun addAndRemoveTagsDeduplicateAndOnlyBumpWhenChanged() {
        val recognizer = offlineRecognizer()
        val current = sampleResult()

        val added = recognizer.addTags(current, listOf(" 新标签 ", "猫", "", " 新标签 "), "user", 200)
        assertEquals(listOf("猫", "自嘲", "新标签"), added.tags)
        assertEquals(2L, added.revision)
        assertTrue(added.corrected)
        assertEquals("user", added.modifiedBy)
        assertEquals(200L, added.modifiedAt)
        assertEquals(listOf("猫", "自嘲"), current.tags)

        val noDuplicate = recognizer.addTags(added, listOf("猫", "新标签"), "user", 300)
        assertSame(added, noDuplicate)
        val blank = recognizer.addTags(added, listOf(" ", ""), "user", 300)
        assertSame(added, blank)

        val removed = recognizer.removeTags(added, listOf(" 猫 ", "不存在"), "user", 400)
        assertEquals(listOf("自嘲", "新标签"), removed.tags)
        assertEquals(3L, removed.revision)
        assertTrue(removed.corrected)
        assertEquals("user", removed.modifiedBy)
        assertEquals(400L, removed.modifiedAt)
        assertEquals(listOf("猫", "自嘲", "新标签"), added.tags)

        assertSame(removed, recognizer.removeTags(removed, listOf("不存在"), "user", 500))
        assertSame(removed, recognizer.removeTags(removed, emptyList(), "user", 500))
    }

    @Test
    fun resetRestoresSameIdOriginalWithHigherRevision() {
        val recognizer = offlineRecognizer()
        val original = sampleResult()
        val edited = recognizer.updateResult(
            original,
            MemeResultPatch(
                isMeme = FieldUpdate.Set(false),
                visibleText = FieldUpdate.Clear,
                tags = FieldUpdate.Set(listOf("被改过")),
                reason = FieldUpdate.Set("改过"),
            ),
            "agent",
            200,
        )
        assertEquals(2L, edited.revision)

        val restored = recognizer.resetResult(edited, original, "user", 300)
        assertFalse(restored === original)
        assertEquals(original.id, restored.id)
        assertEquals(original.sourceRef, restored.sourceRef)
        assertEquals(original.isMeme, restored.isMeme)
        assertEquals(original.visibleText, restored.visibleText)
        assertEquals(original.description, restored.description)
        assertEquals(original.tone, restored.tone)
        assertEquals(original.meaning, restored.meaning)
        assertEquals(original.subjects, restored.subjects)
        assertEquals(original.actions, restored.actions)
        assertEquals(original.emotions, restored.emotions)
        assertEquals(original.tags, restored.tags)
        assertEquals(original.usage, restored.usage)
        assertEquals(original.aliases, restored.aliases)
        assertEquals(original.uncertain, restored.uncertain)
        assertEquals(original.elapsedMs, restored.elapsedMs)
        assertEquals(original.reason, restored.reason)
        assertEquals(original.corrected, restored.corrected)
        assertTrue(restored.isMeme!!)
        assertEquals("没事", restored.visibleText)
        assertEquals(3L, restored.revision)
        assertEquals("user", restored.modifiedBy)
        assertEquals(300L, restored.modifiedAt)
        assertFalse(restored.corrected)
        // 原值和当前值都不被修改。
        assertEquals(1L, original.revision)
        assertEquals(2L, edited.revision)
        assertEquals(false, edited.isMeme)

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.resetResult(edited, original.copy(id = "other-id"), "user", 400)
        }
    }

    @Test
    fun correctionAuditArgumentsAreValidated() {
        val recognizer = offlineRecognizer()
        val current = sampleResult()
        val patch = MemeResultPatch(isMeme = FieldUpdate.Set(false))

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.updateResult(current, patch, " ", 10)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.updateResult(current, patch, "user", -1)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.updateResult(current.copy(id = " "), patch, "user", 10)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.addTags(current, listOf("x"), "", 10)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.removeTags(current, listOf("x"), "user", -1)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.resetResult(current, sampleResult().copy(id = " "), "user", 10)
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            recognizer.resetResult(current, sampleResult(), "user", -5)
        }
    }
}
