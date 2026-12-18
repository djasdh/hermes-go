package io.github.djasdh.hermes_go.offline.models

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/** 模型文件的只读校验与内容指纹；不下载、不修改模型文件。 */
internal data class ModelFileInfo(
    val path: String,
    val modelId: String,
    val version: String,
    val fileSize: Long,
)

internal object ModelFileInspector {
    fun inspect(path: String): ModelFileInfo {
        if (path.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "modelPath 不能为空白")
        }
        val file = File(path)
        val exists = try {
            file.exists()
        } catch (error: SecurityException) {
            throw OfflineModelException(
                OfflineModelErrorCode.PERMISSION_DENIED,
                "无权访问模型路径",
                error,
            )
        }
        if (!exists) {
            throw OfflineModelException(OfflineModelErrorCode.MODEL_UNAVAILABLE, "模型文件不存在")
        }
        if (!file.isFile) {
            throw OfflineModelException(OfflineModelErrorCode.MODEL_UNAVAILABLE, "模型路径不是普通文件")
        }
        if (!file.canRead()) {
            throw OfflineModelException(OfflineModelErrorCode.PERMISSION_DENIED, "无权读取模型文件")
        }
        val size = try {
            file.length()
        } catch (error: SecurityException) {
            throw OfflineModelException(
                OfflineModelErrorCode.PERMISSION_DENIED,
                "无权读取模型文件",
                error,
            )
        }
        if (size <= 0L) {
            throw OfflineModelException(OfflineModelErrorCode.MODEL_UNAVAILABLE, "模型文件为空")
        }
        val digest = try {
            MessageDigest.getInstance("SHA-256")
        } catch (error: NoSuchAlgorithmException) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "运行环境缺少 SHA-256",
                error,
            )
        }
        try {
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
        } catch (error: SecurityException) {
            throw OfflineModelException(
                OfflineModelErrorCode.PERMISSION_DENIED,
                "无权读取模型文件",
                error,
            )
        } catch (error: IOException) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "读取模型文件失败",
                error,
            )
        }
        val name = file.name
        val modelId = if (name.contains('.')) name.substringBeforeLast('.').ifBlank { name } else name
        val version = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return ModelFileInfo(path = path, modelId = modelId, version = version, fileSize = size)
    }
}
