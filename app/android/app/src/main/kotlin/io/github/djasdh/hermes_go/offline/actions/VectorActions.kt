package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.EmbeddingModel
import io.github.djasdh.hermes_go.offline.models.EmbeddingModelConfig
import io.github.djasdh.hermes_go.offline.models.EmbeddingResult
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.OfflineModelErrorCode
import io.github.djasdh.hermes_go.offline.models.OfflineModelException
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import java.io.File

/**
 * 向量与嵌入动作入口：组名 `embedding` / `vectors`。
 *
 * 数据库固定在应用私有路径 `context.getDatabasePath("phone-vectors.db")`；
 * M01 权重只从固定的应用私有路径读取，不下载、不创建权重文件。
 */
class VectorActions(private val context: Context) : AutoCloseable {
    private val session = VectorActionSession {
        AndroidVectorActionRuntime.create(context.applicationContext ?: context)
    }

    /** 调用 `embedding.*` 或 `vectors.*` 动作；也接受不带组名的唯一动作名。 */
    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = session.current().core.call(name, args)

    /**
     * 供检索编排（H 组）使用：字符串按文本嵌入；Map 按资源对象（图片/音频）嵌入，
     * 或按 `{kind:"embedding",ref,version}` 解析已存向量引用。越权/伪造/过期引用会抛出结构化错误。
     */
    fun embed(input: Any?): VectorRecord = session.current().core.embed(input)

    /** 显式关闭当前动作会话；模型缓存由进程级 OfflineRuntimes 管理，不随会话立即卸载。 */
    override fun close() {
        session.close()
    }

    companion object {
        const val DATABASE_NAME = "phone-vectors.db"
        const val MODEL_DIRECTORY = "models"
        const val EMBEDDING_MODEL_FILE = "embeddinggemma-2-740m-litert-lm.litertlm"

        /** 数据库文件固定在应用私有数据库目录，不接受调用方路径。 */
        fun databaseFile(context: Context): File = context.getDatabasePath(DATABASE_NAME)

        /** M01 权重的固定应用私有路径；仅检查/读取，不下载。 */
        fun modelFile(context: Context): File = fixedModelFile(context.filesDir)
    }
}

internal fun fixedModelFile(filesDir: File): File =
    File(File(filesDir, VectorActions.MODEL_DIRECTORY), VectorActions.EMBEDDING_MODEL_FILE)

/** 真实 M01 装载：固定配置 CPU、默认维度、归一化，首次使用时才 load，close 时 unload。 */
internal class ModelEmbeddingEngine(
    private val modelPath: String,
    private val modelProvider: (EmbeddingModelConfig) -> EmbeddingModel = { EmbeddingModel(it) },
) : EmbeddingEngine, LoadAwareRuntime {
    private val lock = Any()
    private var model: EmbeddingModel? = null

    override fun isRuntimeLoaded(): Boolean = synchronized(lock) {
        model?.isLoaded() == true
    }

    private fun loaded(): EmbeddingModel = synchronized(lock) {
        val existing = model
        if (existing != null && existing.isLoaded()) return existing
        val config = EmbeddingModelConfig(
            modelPath = modelPath,
            dimensions = null,
            threads = null,
            normalize = true,
        )
        val created = try {
            modelProvider(config)
        } catch (error: VectorActionException) {
            throw error
        } catch (error: Throwable) {
            throw VectorActionException(
                VectorActionError.MODEL_UNAVAILABLE,
                "无法创建嵌入模型：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        try {
            created.load()
        } catch (error: OfflineModelException) {
            throw mapModelError(error)
        } catch (error: VectorActionException) {
            throw error
        } catch (error: Throwable) {
            throw VectorActionException(
                VectorActionError.MODEL_UNAVAILABLE,
                "模型加载失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        model = created
        created
    }

    override fun info(): EmbeddingEngineInfo {
        val active = loaded()
        val info = try {
            active.getModelInfo()
        } catch (error: OfflineModelException) {
            throw mapModelError(error)
        }
        val dimensions = info.supportedDimensions.firstOrNull()
            ?: throw VectorActionException(VectorActionError.MODEL_UNAVAILABLE, "模型未报告默认输出维度")
        val spaceId = EmbeddingModel.embeddingSpaceId(
            modelId = info.modelId,
            modelVersion = info.modelVersion,
            dimensions = dimensions,
            normalize = true,
        )
        return EmbeddingEngineInfo(
            info = info,
            spaceId = spaceId,
            dimensions = dimensions,
            normalized = true,
            modelPath = modelPath,
        )
    }

    override fun embedText(text: String): EmbeddingResult = guarded {
        loaded().embedText(text)
    }

    override fun embedImage(input: ImageInput): EmbeddingResult = guarded {
        loaded().embedImage(input)
    }

    override fun embedAudio(input: AudioInput): EmbeddingResult = guarded {
        loaded().embedAudio(input)
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (error: OfflineModelException) {
        throw mapModelError(error)
    } catch (error: VectorActionException) {
        throw error
    } catch (error: Throwable) {
        throw VectorActionException(
            VectorActionError.INFERENCE_FAILED,
            "嵌入推理失败：${error.message ?: error.javaClass.simpleName}",
            error,
        )
    }

    override fun close() {
        synchronized(lock) {
            val active = model ?: return
            model = null
            try {
                active.unload()
            } catch (_: Throwable) {
                // 卸载失败不覆盖调用方主流程。
            }
        }
    }
}
