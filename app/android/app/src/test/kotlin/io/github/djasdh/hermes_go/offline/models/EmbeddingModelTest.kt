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
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddingModelTest {
    private val tempDirs = mutableListOf<java.nio.file.Path>()

    @After
    fun cleanup() {
        for (dir in tempDirs) {
            dir.toFile().deleteRecursively()
        }
    }

    private fun tempDir(prefix: String): java.nio.file.Path {
        val base = File("build/tmp/offline-model-tests").apply { mkdirs() }
        return Files.createTempDirectory(base.toPath(), prefix)
    }

    private fun modelFile(name: String = "embedding-model.litertlm", content: ByteArray = "model-v1".toByteArray()): File {
        val dir = tempDir("hermes-embedding-test")
        tempDirs.add(dir)
        return File(dir.toFile(), name).apply { writeBytes(content) }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun pngBytes(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3,
    )

    private fun jpegBytes(): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)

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

    private val defaultMetadata = EmbeddingRuntimeMetadata(
        modalities = listOf("text", "image", "audio"),
        defaultDimension = 2,
        supportedDimensions = listOf(2),
        maxTextTokens = 128,
        maxAudioDurationMs = null,
        supportsDimensionTruncation = true,
    )

    private class RecordingEmbeddingRuntime(
        val config: EmbeddingModelConfig,
        val factory: RecordingEmbeddingFactory,
    ) : EmbeddingRuntime {
        var initializeCalls = 0
        var closeCalls = 0
        var lastText: String? = null
        var lastImage: ByteArray? = null
        var lastWav: ByteArray? = null

        override fun initialize() {
            initializeCalls++
            factory.initializeError?.let { throw it }
        }

        override fun metadata(): EmbeddingRuntimeMetadata = factory.metadata

        override fun embedText(text: String): FloatArray {
            lastText = text
            factory.embedError?.let { throw it }
            return factory.vector("text", text.toByteArray())
        }

        override fun embedImage(imageBytes: ByteArray): FloatArray {
            lastImage = imageBytes
            factory.embedError?.let { throw it }
            return factory.vector("image", imageBytes)
        }

        override fun embedAudio(wavBytes: ByteArray): FloatArray {
            lastWav = wavBytes
            factory.embedError?.let { throw it }
            return factory.vector("audio", wavBytes)
        }

        override fun close() {
            closeCalls++
        }
    }

    private class RecordingEmbeddingFactory(
        var metadata: EmbeddingRuntimeMetadata,
        var initializeError: Throwable? = null,
        var embedError: Throwable? = null,
        var resultProvider: (String, ByteArray) -> FloatArray = { _, _ -> floatArrayOf(3f, 4f) },
    ) : EmbeddingRuntimeFactory {
        var createdConfig: EmbeddingModelConfig? = null
        lateinit var runtime: RecordingEmbeddingRuntime

        fun vector(kind: String, bytes: ByteArray): FloatArray = resultProvider(kind, bytes)

        override fun create(config: EmbeddingModelConfig): EmbeddingRuntime {
            createdConfig = config
            runtime = RecordingEmbeddingRuntime(config, this)
            return runtime
        }
    }

    private class RecordingImageTransformer(
        var failure: Throwable? = null,
    ) : ImageTransformer {
        var calls = 0
        var lastDegrees: Int? = null
        var lastMimeType: String? = null

        override fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray {
            calls++
            lastDegrees = degrees
            lastMimeType = mimeType
            failure?.let { throw it }
            return encoded + byteArrayOf(9)
        }
    }

    @Test
    fun loadsOnCpuAndEmbedsTextImageAndAudioInOneSpace() {
        val file = modelFile(content = "model-v1".toByteArray())
        val factory = RecordingEmbeddingFactory(defaultMetadata)
        val transformer = RecordingImageTransformer()
        val config = EmbeddingModelConfig(
            modelPath = file.path,
            dimensions = 2,
            threads = 2,
            normalize = true,
        )
        val model = EmbeddingModel(config, factory, transformer)

        assertFalse(model.isLoaded())
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { model.getModelInfo() }

        val info = model.load()
        assertTrue(model.isLoaded())
        assertEquals(config, factory.createdConfig)
        assertEquals(1, factory.runtime.initializeCalls)
        assertEquals("embedding-model", info.modelId)
        assertEquals(sha256("model-v1".toByteArray()), info.modelVersion)
        assertEquals(listOf("text", "image", "audio"), info.modalities)
        assertEquals(listOf(2), info.supportedDimensions)
        assertEquals(128, info.maxTextTokens)
        assertNull(info.maxAudioDurationMs)
        assertEquals("CPU", info.backend)
        assertEquals(file.length(), info.fileSize)
        assertEquals(info, model.getModelInfo())

        val textResult = model.embedText("你好")
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), textResult.vector, 1e-6f)
        assertEquals(2, textResult.dimensions)
        assertEquals(info.modelId, textResult.modelId)
        assertEquals(info.modelVersion, textResult.modelVersion)
        assertEquals(true, textResult.normalized)
        assertTrue(textResult.elapsedMs >= 0L)
        assertTrue(textResult.spaceId.contains("|${info.modelVersion}|dim=2|normalize=true"))
        assertEquals("你好", factory.runtime.lastText)

        val png = pngBytes()
        val imageResult = model.embedImage(ImageInput(png, "image/png", rotationDegrees = 90))
        assertEquals(1, transformer.calls)
        assertEquals(90, transformer.lastDegrees)
        assertEquals("image/png", transformer.lastMimeType)
        assertArrayEquals(png + byteArrayOf(9), factory.runtime.lastImage)
        assertEquals(2, imageResult.dimensions)
        assertEquals(textResult.spaceId, imageResult.spaceId)

        val pcm = byteArrayOf(1, 0, 2, 0)
        val audioResult = model.embedAudio(AudioInput(pcm, sampleRate = 16_000, channels = 1, encoding = "PCM_S16LE"))
        assertEquals(2, audioResult.dimensions)
        val wav = factory.runtime.lastWav!!
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(1, readShortLe(wav, 20))
        assertEquals(1, readShortLe(wav, 22))
        assertEquals(16_000, readIntLe(wav, 24))
        assertEquals(32_000, readIntLe(wav, 28))
        assertEquals(2, readShortLe(wav, 32))
        assertEquals(16, readShortLe(wav, 34))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(4, readIntLe(wav, 40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))

        // Float32 PCM 生成 IEEE float WAV（formatTag=3, bits=32）。
        val floatPcm = ByteArray(8) { if (it == 3) 0x3F else 0 }
        model.embedAudio(AudioInput(floatPcm, sampleRate = 8_000, channels = 2, encoding = "PCM_FLOAT32LE"))
        val floatWav = factory.runtime.lastWav!!
        assertEquals(3, readShortLe(floatWav, 20))
        assertEquals(2, readShortLe(floatWav, 22))
        assertEquals(8_000, readIntLe(floatWav, 24))
        assertEquals(64_000, readIntLe(floatWav, 28))
        assertEquals(8, readShortLe(floatWav, 32))
        assertEquals(32, readShortLe(floatWav, 34))
        assertEquals(8, readIntLe(floatWav, 40))

        model.unload()
        assertFalse(model.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { model.getModelInfo() }
        expectModelError(OfflineModelErrorCode.NOT_LOADED) { model.embedText("x") }
        model.unload()
        assertEquals(1, factory.runtime.closeCalls)
    }

    @Test
    fun normalizationAndModelVersionChangeTheVectorSpace() {
        val file = modelFile(content = "model-v1".toByteArray())
        val factory = RecordingEmbeddingFactory(defaultMetadata)
        val transformer = RecordingImageTransformer()
        val unnormalized = EmbeddingModel(
            EmbeddingModelConfig(file.path, normalize = false),
            factory,
            transformer,
        )
        unnormalized.load()
        val first = unnormalized.embedText("hello")
        assertArrayEquals(floatArrayOf(3f, 4f), first.vector, 1e-6f)
        assertFalse(first.normalized)
        assertEquals(2, first.dimensions)
        assertTrue(first.spaceId.contains("dim=2|normalize=false"))
        unnormalized.unload()

        file.writeBytes("model-v2".toByteArray())
        val normalized = EmbeddingModel(
            EmbeddingModelConfig(file.path, normalize = true),
            factory,
            transformer,
        )
        normalized.load()
        val second = normalized.embedText("hello")
        assertTrue(second.normalized)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), second.vector, 1e-6f)
        assertNotEquals(first.modelVersion, second.modelVersion)
        assertNotEquals(first.spaceId, second.spaceId)
        assertTrue(second.spaceId.contains("normalize=true"))
        normalized.unload()
    }

    @Test
    fun dimensionsTruncationAndUnsupportedConfigFailExplicitly() {
        val file = modelFile()
        val factory = RecordingEmbeddingFactory(defaultMetadata)
        val transformer = RecordingImageTransformer()
        factory.resultProvider = { _, _ -> floatArrayOf(5f) }
        val model = EmbeddingModel(
            EmbeddingModelConfig(file.path, dimensions = 1),
            factory,
            transformer,
        )
        val info = model.load()
        assertEquals(listOf(2), info.supportedDimensions)
        assertEquals(1, factory.createdConfig?.dimensions)
        val result = model.embedText("x")
        assertEquals(1, result.dimensions)
        assertArrayEquals(floatArrayOf(1f), result.vector, 1e-6f)
        model.unload()

        val tooLarge = EmbeddingModel(
            EmbeddingModelConfig(file.path, dimensions = 3),
            factory,
            transformer,
        )
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) { tooLarge.load() }
        assertFalse(tooLarge.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            EmbeddingModel(EmbeddingModelConfig(file.path, dimensions = 0), factory, transformer).load()
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            EmbeddingModel(EmbeddingModelConfig(file.path, threads = 0), factory, transformer).load()
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            EmbeddingModel(EmbeddingModelConfig(file.path, threads = 129), factory, transformer).load()
        }
    }

    @Test
    fun loadFailuresAreDistinguishableAndReleaseResources() {
        val factory = RecordingEmbeddingFactory(defaultMetadata)
        val transformer = RecordingImageTransformer()

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            EmbeddingModel(EmbeddingModelConfig("   "), factory, transformer).load()
        }
        val missingDir = tempDir("hermes-missing")
        tempDirs.add(missingDir)
        val missing = File(missingDir.toFile(), "missing.litertlm")
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) {
            EmbeddingModel(EmbeddingModelConfig(missing.path), factory, transformer).load()
        }
        val dir = tempDir("hermes-model-dir")
        tempDirs.add(dir)
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) {
            EmbeddingModel(EmbeddingModelConfig(dir.toString()), factory, transformer).load()
        }

        val file = modelFile()
        factory.initializeError = IllegalStateException("native init failed")
        val initFail = EmbeddingModel(EmbeddingModelConfig(file.path), factory, transformer)
        expectModelError(OfflineModelErrorCode.MODEL_UNAVAILABLE) { initFail.load() }
        assertFalse(initFail.isLoaded())
        assertEquals(1, factory.runtime.closeCalls)

        factory.initializeError = null
        val loaded = EmbeddingModel(EmbeddingModelConfig(file.path), factory, transformer)
        loaded.load()
        expectModelError(OfflineModelErrorCode.ALREADY_LOADED) { loaded.load() }
        loaded.unload()
    }

    @Test
    fun inputAndInferenceValidationFailsWithExplicitCodes() {
        val file = modelFile()
        val factory = RecordingEmbeddingFactory(defaultMetadata)
        val transformer = RecordingImageTransformer()
        val model = EmbeddingModel(EmbeddingModelConfig(file.path), factory, transformer)
        model.load()

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) { model.embedText("") }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) { model.embedText("  \n ") }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            model.embedImage(ImageInput(pngBytes(), "image/gif"))
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            model.embedImage(ImageInput(pngBytes(), "image/png", rotationDegrees = 45))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedImage(ImageInput("not png".toByteArray(), "image/png"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedImage(ImageInput(jpegBytes(), "image/png"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedImage(ImageInput(ByteArray(0), "image/png"))
        }
        transformer.failure = IllegalStateException("bitmap decode failed")
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedImage(ImageInput(pngBytes(), "image/png", rotationDegrees = 180))
        }
        transformer.failure = null

        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            model.embedAudio(AudioInput(byteArrayOf(1, 0), 16_000, 1, "MP3"))
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            model.embedAudio(AudioInput(byteArrayOf(1, 0), 0, 1, "PCM_S16LE"))
        }
        expectModelError(OfflineModelErrorCode.INVALID_ARGUMENT) {
            model.embedAudio(AudioInput(byteArrayOf(1, 0), 16_000, 0, "PCM_S16LE"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedAudio(AudioInput(byteArrayOf(1), 16_000, 1, "PCM_S16LE"))
        }
        expectModelError(OfflineModelErrorCode.DECODE_FAILED) {
            model.embedAudio(AudioInput(ByteArray(0), 16_000, 1, "PCM_S16LE"))
        }

        factory.resultProvider = { _, _ -> floatArrayOf(0f, 0f) }
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) { model.embedText("zero") }
        factory.resultProvider = { _, _ -> floatArrayOf(1f, Float.NaN) }
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) { model.embedText("nan") }
        factory.resultProvider = { _, _ -> FloatArray(0) }
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) { model.embedText("empty") }
        factory.resultProvider = { _, _ -> floatArrayOf(1f, 2f, 3f) }
        val wrongDimensions = EmbeddingModel(
            EmbeddingModelConfig(file.path, dimensions = 2),
            factory,
            transformer,
        )
        wrongDimensions.load()
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) {
            wrongDimensions.embedText("wrong dims")
        }
        wrongDimensions.unload()
        factory.embedError = IllegalStateException("native failed")
        expectModelError(OfflineModelErrorCode.INFERENCE_FAILED) { model.embedText("boom") }
        factory.embedError = null
        model.unload()
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun readShortLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
}
