package io.github.djasdh.hermes_go.offline.management

/**
 * 应用离线模型目录：固定版本、大小、SHA-256 与下载源顺序。
 *
 * 下载源按“国内源优先、HF 镜像次之、HF 固定提交官方兜底”排列；
 * 视觉模型不使用魔乐源，因其文件版本与官方固定提交不一致。
 */
object ModelCatalog {
    private const val EMBEDDING_VERSION = "8e39b14c4679"
    private const val VISION_VERSION = "c6a1202a829d"

    val embedding: ModelDescriptor = ModelDescriptor(
        id = "embedding",
        version = EMBEDDING_VERSION,
        fileName = "embeddinggemma-2-740m-litert-lm.litertlm",
        sizeBytes = 484_622_336L,
        sha256 = "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c",
        sources = listOf(
            ModelSource(
                url = "https://modelscope.cn/models/litert-community/embeddinggemma-2-740m-litert-lm/resolve/master/embeddinggemma-2-740m.litertlm",
                domestic = true,
            ),
            ModelSource(
                url = "https://modelers.cn/coderepo/web/v1/file/litert-community/embeddinggemma-2-740m-litert-lm/main/media/embeddinggemma-2-740m.litertlm",
                domestic = true,
            ),
            ModelSource(
                url = "https://hf-mirror.com/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm",
                domestic = false,
            ),
            ModelSource(
                url = "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/8e39b14c46793eb93dbcda2aa21c6c7bf9779689/embeddinggemma-2-740m.litertlm",
                domestic = false,
            ),
        ),
    )

    val vision: ModelDescriptor = ModelDescriptor(
        id = "vision",
        version = VISION_VERSION,
        fileName = "gemma-4-E2B-it.litertlm",
        sizeBytes = 2_481_831_936L,
        sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        sources = listOf(
            ModelSource(
                url = "https://modelscope.cn/models/litert-community/gemma-4-E2B-it-litert-lm/resolve/master/gemma-4-E2B-it.litertlm",
                domestic = true,
            ),
            ModelSource(
                url = "https://hf-mirror.com/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
                domestic = false,
            ),
            ModelSource(
                url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm",
                domestic = false,
            ),
        ),
    )

    val all: List<ModelDescriptor> = listOf(embedding, vision)

    fun get(id: String): ModelDescriptor =
        all.firstOrNull { it.id == id }
            ?: throw ModelManagementException(
                ModelManagementErrorCode.NOT_FOUND,
                "未知模型：$id",
            )
}
