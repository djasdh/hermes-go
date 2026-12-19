package io.github.djasdh.hermes_go.offline.management

import java.io.File

/** 离线模型管理统一错误码。 */
enum class ModelManagementErrorCode {
    INVALID_ARGUMENT,
    NOT_FOUND,
    CHECKSUM_MISMATCH,
    SIZE_MISMATCH,
    DOWNLOAD_FAILED,
    NO_SOURCE_AVAILABLE,
    IO_ERROR,
}

/** 离线模型仓库、下载与导入对外抛出的统一异常。 */
class ModelManagementException(
    val code: ModelManagementErrorCode,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 单个模型下载源；domestic 表示国内源，测速时优先选择。 */
data class ModelSource(
    val url: String,
    val domestic: Boolean = false,
)

/** 模型描述符：固定身份、版本、文件名、大小、摘要与候选下载源。 */
data class ModelDescriptor(
    val id: String,
    val version: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val sources: List<ModelSource> = emptyList(),
)

/** 已安装且通过大小/摘要校验的模型文件。 */
data class InstalledModel(
    val id: String,
    val version: String,
    val file: File,
    val sizeBytes: Long,
    val sha256: String,
)
