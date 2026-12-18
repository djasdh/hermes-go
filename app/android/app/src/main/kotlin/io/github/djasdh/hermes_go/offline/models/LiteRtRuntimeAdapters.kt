package io.github.djasdh.hermes_go.offline.models

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SupportedModalities

/** LiteRT-LM 0.21.0 的嵌入引擎适配；只配置 CPU 后端，不使用 GPU/NPU。 */
internal class LiteRtEmbeddingRuntimeFactory : EmbeddingRuntimeFactory {
    override fun create(config: EmbeddingModelConfig): EmbeddingRuntime =
        LiteRtEmbeddingRuntime(config)
}

internal class LiteRtEmbeddingRuntime(
    private val config: EmbeddingModelConfig,
) : EmbeddingRuntime {
    private var engine: EmbeddingEngine? = null
    private var metadata: EmbeddingRuntimeMetadata? = null

    override fun initialize() {
        val sdkInfo = try {
            ModelInfo.from(config.modelPath)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法读取模型信息：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        val modelMetadata = try {
            if (sdkInfo !is ModelInfo.Embedding) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型不是 LiteRT-LM 嵌入模型",
                )
            }
            val modalities = modalityNames(sdkInfo.inputModalities())
            val dimension = sdkInfo.dimension()
            val signatures = sdkInfo.signatureSelection()
            val maxTokens = signatures?.maxOrNull() ?: sdkInfo.maxContextTokens().takeIf { it > 0 }
            EmbeddingRuntimeMetadata(
                modalities = modalities,
                defaultDimension = dimension,
                supportedDimensions = dimension?.let { listOf(it) } ?: emptyList(),
                maxTextTokens = maxTokens,
                maxAudioDurationMs = null,
                // LiteRT-LM 的 ValidateOutputSize 允许 <= 默认输出维度的任意正整数截断。
                supportsDimensionTruncation = dimension != null,
            )
        } finally {
            try {
                sdkInfo.close()
            } catch (_: Throwable) {
                // 元数据读取完成后关闭临时 ModelInfo；关闭失败不覆盖主流程结果。
            }
        }
        val cpu = Backend.CPU(threadCount = config.threads)
        val sdkConfig = EmbeddingEngineConfig(
            modelPath = config.modelPath,
            backend = cpu,
            visionBackend = if ("image" in modelMetadata.modalities) {
                Backend.CPU(threadCount = config.threads)
            } else {
                null
            },
            audioBackend = if ("audio" in modelMetadata.modalities) {
                Backend.CPU(threadCount = config.threads)
            } else {
                null
            },
        )
        val created = try {
            EmbeddingEngine(sdkConfig)
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法创建嵌入引擎：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        try {
            created.initialize()
        } catch (error: Throwable) {
            if (created.isInitialized()) {
                try {
                    created.close()
                } catch (_: Throwable) {
                }
            }
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "嵌入引擎初始化失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        engine = created
        metadata = modelMetadata
    }

    override fun metadata(): EmbeddingRuntimeMetadata =
        metadata ?: throw OfflineModelException(
            OfflineModelErrorCode.MODEL_UNAVAILABLE,
            "嵌入运行时尚未初始化",
        )

    override fun embedText(text: String): FloatArray =
        compute(listOf(InputData.Text(text)))

    override fun embedImage(imageBytes: ByteArray): FloatArray =
        compute(listOf(InputData.Image(imageBytes)))

    override fun embedAudio(wavBytes: ByteArray): FloatArray =
        compute(listOf(InputData.Audio(wavBytes)))

    private fun compute(inputs: List<InputData>): FloatArray {
        val active = engine ?: throw OfflineModelException(
            OfflineModelErrorCode.MODEL_UNAVAILABLE,
            "嵌入引擎尚未初始化",
        )
        val options = EmbeddingOptions(
            normalize = false,
            outputSize = config.dimensions,
        )
        return active.computeEmbedding(inputs, options).embedding
    }

    override fun close() {
        val active = engine
        engine = null
        metadata = null
        if (active != null && active.isInitialized()) {
            active.close()
        }
    }
}

/** LiteRT-LM 0.21.0 的对话引擎适配，用于 M02 单图识别。 */
internal class LiteRtRecognitionRuntimeFactory : RecognitionRuntimeFactory {
    override fun create(config: MemeRecognitionConfig): RecognitionRuntime =
        LiteRtRecognitionRuntime(config)
}

internal class LiteRtRecognitionRuntime(
    private val config: MemeRecognitionConfig,
) : RecognitionRuntime {
    private var engine: Engine? = null
    private var metadata: RecognitionRuntimeMetadata? = null

    override fun initialize() {
        val sdkInfo = try {
            ModelInfo.from(config.modelPath)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法读取模型信息：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        val modelMetadata = try {
            if (sdkInfo !is ModelInfo.Llm) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型不是 LiteRT-LM 对话模型",
                )
            }
            val modalities = modalityNames(sdkInfo.inputModalities())
            if ("image" !in modalities) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型不支持图片输入",
                )
            }
            RecognitionRuntimeMetadata(
                capabilities = (modalities + "text_generation").distinct(),
            )
        } finally {
            try {
                sdkInfo.close()
            } catch (_: Throwable) {
            }
        }
        val sdkConfig = EngineConfig(
            modelPath = config.modelPath,
            backend = Backend.CPU(threadCount = config.threads),
            visionBackend = Backend.CPU(threadCount = config.threads),
        )
        val created = try {
            Engine(sdkConfig)
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法创建对话引擎：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        try {
            created.initialize()
        } catch (error: Throwable) {
            if (created.isInitialized()) {
                try {
                    created.close()
                } catch (_: Throwable) {
                }
            }
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "对话引擎初始化失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        engine = created
        metadata = modelMetadata
    }

    override fun metadata(): RecognitionRuntimeMetadata =
        metadata ?: throw OfflineModelException(
            OfflineModelErrorCode.MODEL_UNAVAILABLE,
            "识别运行时尚未初始化",
        )

    override fun generate(
        imageBytes: ByteArray,
        systemPrompt: String,
        prompt: String,
    ): String {
        val active = engine ?: throw OfflineModelException(
            OfflineModelErrorCode.MODEL_UNAVAILABLE,
            "对话引擎尚未初始化",
        )
        val conversationConfig = ConversationConfig(
            systemInstruction = Contents.of(systemPrompt),
            maxOutputToken = config.maxOutputTokens,
        )
        val conversation = try {
            active.createConversation(conversationConfig)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.INFERENCE_FAILED,
                "创建识别对话失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        try {
            val message = conversation.sendMessage(
                Contents.of(
                    Content.ImageBytes(imageBytes),
                    Content.Text(prompt),
                ),
            )
            return message.toString().trim()
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.INFERENCE_FAILED,
                "图片识别推理失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        } finally {
            try {
                conversation.close()
            } catch (_: Throwable) {
                // 对话关闭失败不覆盖推理结果或异常；引擎卸载时由 SDK 统一释放。
            }
        }
    }

    override fun close() {
        val active = engine
        engine = null
        metadata = null
        if (active != null && active.isInitialized()) {
            active.close()
        }
    }
}

/** 把 LiteRT-LM 模态标志转为对调用方稳定的字符串集合。 */
internal fun modalityNames(modalities: SupportedModalities): List<String> = buildList {
    if (modalities.text) add("text")
    if (modalities.vision) add("image")
    if (modalities.audio) add("audio")
    if (modalities.video) add("video")
}
