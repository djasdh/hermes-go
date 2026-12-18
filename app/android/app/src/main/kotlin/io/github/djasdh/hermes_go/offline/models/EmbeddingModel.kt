package io.github.djasdh.hermes_go.offline.models

import kotlin.math.sqrt

/**
 * M01 全模态向量模型配置。
 *
 * [dimensions] 为 null 时使用模型默认输出维度；指定时通过 LiteRT-LM 的 output_size 截断，
 * 不能大于模型默认维度。[threads] 为 null 时使用运行时默认 CPU 线程数。
 * [normalize] 控制输出是否做 L2 归一化，并参与 [EmbeddingResult.spaceId] 的计算。
 */
data class EmbeddingModelConfig(
    val modelPath: String,
    val dimensions: Int? = null,
    val threads: Int? = null,
    val normalize: Boolean = true,
)

/** M01 模型信息。backend 固定为本地 CPU。 */
data class EmbeddingModelInfo(
    val modelId: String,
    val modelVersion: String,
    val modalities: List<String>,
    val supportedDimensions: List<Int>,
    val maxTextTokens: Int?,
    val maxAudioDurationMs: Long?,
    val backend: String,
    val fileSize: Long,
)

/** M01 单条输入的向量结果；[dimensions] 等于 [vector] 的长度。 */
data class EmbeddingResult(
    val vector: FloatArray,
    val dimensions: Int,
    val modelId: String,
    val modelVersion: String,
    val spaceId: String,
    val normalized: Boolean,
    val elapsedMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddingResult) return false
        return vector.contentEquals(other.vector) &&
            dimensions == other.dimensions &&
            modelId == other.modelId &&
            modelVersion == other.modelVersion &&
            spaceId == other.spaceId &&
            normalized == other.normalized &&
            elapsedMs == other.elapsedMs
    }

    override fun hashCode(): Int {
        var result = vector.contentHashCode()
        result = 31 * result + dimensions
        result = 31 * result + modelId.hashCode()
        result = 31 * result + modelVersion.hashCode()
        result = 31 * result + spaceId.hashCode()
        result = 31 * result + normalized.hashCode()
        result = 31 * result + elapsedMs.hashCode()
        return result
    }
}

/** 模型运行时返回、不受配置影响的元数据。 */
internal data class EmbeddingRuntimeMetadata(
    val modalities: List<String>,
    val defaultDimension: Int?,
    val supportedDimensions: List<Int>,
    val maxTextTokens: Int?,
    val maxAudioDurationMs: Long?,
    val supportsDimensionTruncation: Boolean = false,
)

/** 隔离 LiteRT-LM SDK 的嵌入运行时接口，真实实现见 [LiteRtEmbeddingRuntime]。 */
internal interface EmbeddingRuntime : AutoCloseable {
    fun initialize()
    fun metadata(): EmbeddingRuntimeMetadata

    /** 返回原始向量；归一化与维度校验由 [EmbeddingModel] 统一完成。 */
    fun embedText(text: String): FloatArray
    fun embedImage(imageBytes: ByteArray): FloatArray
    fun embedAudio(wavBytes: ByteArray): FloatArray
}

internal fun interface EmbeddingRuntimeFactory {
    fun create(config: EmbeddingModelConfig): EmbeddingRuntime
}

/**
 * M01 全模态向量能力。实例持有已加载的模型，不提供任何全局单例或隐式缓存。
 *
 * 典型用法：先调用 [load]，推理结束后显式调用 [unload] 释放本地 CPU 资源。
 * 推理方法为同步阻塞调用，调用方应放在后台线程。
 */
class EmbeddingModel internal constructor(
    val config: EmbeddingModelConfig,
    private val runtimeFactory: EmbeddingRuntimeFactory,
    private val imageTransformer: ImageTransformer,
) {
    /** 生产环境使用真实 LiteRT-LM CPU 运行时和 Android 图片旋转实现。 */
    constructor(config: EmbeddingModelConfig) : this(
        config = config,
        runtimeFactory = LiteRtEmbeddingRuntimeFactory(),
        imageTransformer = AndroidImageTransformer(),
    )

    private val lock = Any()
    private var runtime: EmbeddingRuntime? = null
    private var info: EmbeddingModelInfo? = null
    private var currentSpaceId: String? = null

    /** 同步加载模型并初始化本地 CPU 运行时；重复调用显式失败。 */
    fun load(): EmbeddingModelInfo = synchronized(lock) {
        if (runtime != null) {
            throw OfflineModelException(OfflineModelErrorCode.ALREADY_LOADED, "模型已经加载")
        }
        validateConfig()
        val file = ModelFileInspector.inspect(config.modelPath)
        val created = try {
            runtimeFactory.create(config)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法创建嵌入运行时",
                error,
            )
        }
        var loaded = false
        try {
            try {
                created.initialize()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型初始化失败：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            val metadata = try {
                created.metadata()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "读取模型信息失败：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            val resolvedDimension = resolveDimension(config.dimensions, metadata)
            val supportedDimensions = metadata.supportedDimensions.ifEmpty {
                resolvedDimension?.let { listOf(it) } ?: emptyList()
            }
            val modelInfo = EmbeddingModelInfo(
                modelId = file.modelId,
                modelVersion = file.version,
                modalities = metadata.modalities.toList(),
                supportedDimensions = supportedDimensions.toList(),
                maxTextTokens = metadata.maxTextTokens,
                maxAudioDurationMs = metadata.maxAudioDurationMs,
                backend = "CPU",
                fileSize = file.fileSize,
            )
            runtime = created
            info = modelInfo
            currentSpaceId = embeddingSpaceId(
                modelId = file.modelId,
                modelVersion = file.version,
                dimensions = resolvedDimension,
                normalize = config.normalize,
            )
            loaded = true
            modelInfo
        } finally {
            if (!loaded) closeQuietly(created)
        }
    }

    /** 释放已加载的模型；重复调用无副作用。 */
    fun unload() {
        synchronized(lock) {
            val active = runtime ?: return
            runtime = null
            info = null
            currentSpaceId = null
            try {
                active.close()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INFERENCE_FAILED,
                    "释放嵌入模型失败",
                    error,
                )
            }
        }
    }

    fun isLoaded(): Boolean = synchronized(lock) { runtime != null }

    fun getModelInfo(): EmbeddingModelInfo = synchronized(lock) {
        info ?: throw OfflineModelException(OfflineModelErrorCode.NOT_LOADED, "模型尚未加载")
    }

    /** 文本向量；空文本或超过 4 MiB UTF-8 字节上限时拒绝。 */
    fun embedText(text: String): EmbeddingResult = synchronized(lock) {
        val active = requireRuntime()
        val modelInfo = requireInfo()
        val spaceId = currentSpaceId!!
        if (text.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "text 不能为空白")
        }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "text 超过大小上限")
        }
        val start = System.nanoTime()
        val vector = invokeRuntime { active.embedText(text) }
        buildResult(vector, modelInfo, spaceId, start)
    }

    /** 图片向量；支持 PNG/JPEG 与 0/90/180/270 度旋转，非零旋转会重新编码。 */
    fun embedImage(input: ImageInput): EmbeddingResult = synchronized(lock) {
        val active = requireRuntime()
        val modelInfo = requireInfo()
        val spaceId = currentSpaceId!!
        val prepared = ImageInputValidator.prepare(input, imageTransformer)
        val start = System.nanoTime()
        val vector = invokeRuntime { active.embedImage(prepared.bytes) }
        buildResult(vector, modelInfo, spaceId, start)
    }

    /** 音频向量；把 PCM_S16LE / PCM_FLOAT32LE 原始字节封装为 WAV 后送入模型。 */
    fun embedAudio(input: AudioInput): EmbeddingResult = synchronized(lock) {
        val active = requireRuntime()
        val modelInfo = requireInfo()
        val spaceId = currentSpaceId!!
        val wavBytes = PcmWav.encode(input)
        val start = System.nanoTime()
        val vector = invokeRuntime { active.embedAudio(wavBytes) }
        buildResult(vector, modelInfo, spaceId, start)
    }

    private fun validateConfig() {
        if (config.modelPath.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "modelPath 不能为空白")
        }
        config.dimensions?.let { dimensions ->
            if (dimensions !in 1..MAX_DIMENSIONS) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INVALID_ARGUMENT,
                    "dimensions 必须在 1..$MAX_DIMENSIONS 范围内",
                )
            }
        }
        config.threads?.let { threads ->
            if (threads !in 1..MAX_THREADS) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INVALID_ARGUMENT,
                    "threads 必须在 1..$MAX_THREADS 范围内",
                )
            }
        }
    }

    private fun resolveDimension(configured: Int?, metadata: EmbeddingRuntimeMetadata): Int? {
        if (configured == null) return metadata.defaultDimension
        if (configured in metadata.supportedDimensions) return configured
        val defaultDimension = metadata.defaultDimension
        if (metadata.supportsDimensionTruncation && defaultDimension != null && configured <= defaultDimension) {
            return configured
        }
        if (metadata.supportedDimensions.isEmpty() && defaultDimension == null) {
            // 运行时未提供维度元数据时交由 native 的 output_size 校验；结果维度仍会核对。
            return configured
        }
        throw OfflineModelException(
            OfflineModelErrorCode.INVALID_ARGUMENT,
            "不支持的向量维度 $configured；模型默认维度=$defaultDimension，支持=${
                metadata.supportedDimensions.joinToString(",")
            }",
        )
    }

    private fun requireRuntime(): EmbeddingRuntime =
        runtime ?: throw OfflineModelException(OfflineModelErrorCode.NOT_LOADED, "模型尚未加载")

    private fun requireInfo(): EmbeddingModelInfo =
        info ?: throw OfflineModelException(OfflineModelErrorCode.NOT_LOADED, "模型尚未加载")

    private fun invokeRuntime(block: () -> FloatArray): FloatArray = try {
        block()
    } catch (error: OfflineModelException) {
        throw error
    } catch (error: Throwable) {
        throw OfflineModelException(
            OfflineModelErrorCode.INFERENCE_FAILED,
            "嵌入推理失败：${error.message ?: error.javaClass.simpleName}",
            error,
        )
    }

    private fun buildResult(
        vector: FloatArray,
        modelInfo: EmbeddingModelInfo,
        spaceId: String,
        startNanos: Long,
    ): EmbeddingResult {
        if (vector.isEmpty()) {
            throw OfflineModelException(OfflineModelErrorCode.INFERENCE_FAILED, "模型返回空向量")
        }
        config.dimensions?.let { expected ->
            if (vector.size != expected) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INFERENCE_FAILED,
                    "模型输出维度 ${vector.size} 与配置维度 $expected 不符",
                )
            }
        }
        var sumSquares = 0.0
        for ((index, value) in vector.withIndex()) {
            if (!value.isFinite()) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INFERENCE_FAILED,
                    "模型输出向量第 $index 个分量不是有限值",
                )
            }
            sumSquares += value.toDouble() * value.toDouble()
        }
        val norm = sqrt(sumSquares)
        if (!norm.isFinite() || norm <= 0.0) {
            throw OfflineModelException(OfflineModelErrorCode.INFERENCE_FAILED, "模型返回零向量或无效范数")
        }
        val output = if (config.normalize) {
            FloatArray(vector.size) { index -> (vector[index].toDouble() / norm).toFloat() }
        } else {
            vector.copyOf()
        }
        for (value in output) {
            if (!value.isFinite()) {
                throw OfflineModelException(OfflineModelErrorCode.INFERENCE_FAILED, "归一化后向量含非有限值")
            }
        }
        val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
        return EmbeddingResult(
            vector = output,
            dimensions = output.size,
            modelId = modelInfo.modelId,
            modelVersion = modelInfo.modelVersion,
            spaceId = spaceId,
            normalized = config.normalize,
            elapsedMs = elapsedMs,
        )
    }

    private fun closeQuietly(target: EmbeddingRuntime) {
        try {
            target.close()
        } catch (_: Throwable) {
            // 加载失败清理时保留原始失败原因。
        }
    }

    internal companion object {
        const val MAX_TEXT_BYTES = 4 * 1024 * 1024
        const val MAX_DIMENSIONS = 65_536
        const val MAX_THREADS = 128

        fun embeddingSpaceId(
            modelId: String,
            modelVersion: String,
            dimensions: Int?,
            normalize: Boolean,
        ): String = "embedding|$modelId|$modelVersion|dim=${dimensions ?: "default"}|normalize=$normalize"
    }
}
