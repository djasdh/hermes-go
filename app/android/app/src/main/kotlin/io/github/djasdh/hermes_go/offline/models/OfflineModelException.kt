package io.github.djasdh.hermes_go.offline.models

/** M01/M02 可区分、可分支处理的失败原因。 */
enum class OfflineModelErrorCode {
    /** 参数或配置不合法（空白路径、非法线程数、不支持的 MIME/编码、非法旋转角度等）。 */
    INVALID_ARGUMENT,

    /** 模型文件或输入路径没有访问权限。 */
    PERMISSION_DENIED,

    /** 模型文件缺失、损坏、类型不符，或推理运行时无法初始化。 */
    MODEL_UNAVAILABLE,

    /** 尚未调用 [EmbeddingModel.load] / [MemeRecognizer.load] 就进行推理或读取模型信息。 */
    NOT_LOADED,

    /** 当前实例已经加载模型，不能重复加载。 */
    ALREADY_LOADED,

    /** 图片或音频数据无法解码、格式损坏或字节数不完整。 */
    DECODE_FAILED,

    /** 模型推理失败，包括运行时报错、输出向量无效或模型输出无法解析。 */
    INFERENCE_FAILED,
}

/** 离线模型模块的公开异常，[code] 与 [message] 共同说明失败原因。 */
class OfflineModelException(
    val code: OfflineModelErrorCode,
    detail: String,
    cause: Throwable? = null,
) : Exception(detail, cause) {
    override fun toString(): String = "OfflineModelException($code): ${message.orEmpty()}"
}
