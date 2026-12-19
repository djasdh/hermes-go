package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/**
 * 离线模型仓库。
 *
 * 默认布局为 `rootDir/<id>/<version>/<fileName>`；`forApp` 提供旧版兼容的平铺布局
 * `filesDir/models/<fileName>`，并把下载缓存放到独立目录。
 */
class ModelRepository private constructor(
    val rootDir: File,
    val cacheDir: File,
    private val flatLayout: Boolean,
) {
    constructor(
        rootDir: File,
        cacheDir: File = File(rootDir, ".cache"),
    ) : this(rootDir, cacheDir, false)

    /** 目标模型文件路径：默认嵌套布局；forApp 模式使用 rootDir 下的平铺文件名。 */
    fun modelFile(descriptor: ModelDescriptor): File =
        if (flatLayout) {
            File(rootDir, descriptor.fileName)
        } else {
            File(File(File(rootDir, descriptor.id), descriptor.version), descriptor.fileName)
        }

    /** 每次按实际文件大小与 SHA-256 复核，不信任旧元数据；缺失、非普通文件或摘要不符返回 null。 */
    fun installed(descriptor: ModelDescriptor): InstalledModel? {
        val file = modelFile(descriptor)
        if (!matches(file, descriptor.sizeBytes, descriptor.sha256)) return null
        return InstalledModel(
            id = descriptor.id,
            version = descriptor.version,
            file = file,
            sizeBytes = descriptor.sizeBytes,
            sha256 = descriptor.sha256,
        )
    }

    /** 按入参顺序返回已安装且校验通过的模型。 */
    fun listInstalled(descriptors: List<ModelDescriptor>): List<InstalledModel> =
        descriptors.mapNotNull { installed(it) }

    /** 按模型自带的文件路径、大小与摘要重新校验。 */
    fun verify(model: InstalledModel): Boolean =
        matches(model.file, model.sizeBytes, model.sha256)

    /**
     * 先完整校验来源文件大小与 SHA-256，再写入目标目录内的临时文件并原子替换目标。
     * 失败时不改动旧目标且不残留临时文件；成功时源文件保持不变。
     */
    fun importVerified(descriptor: ModelDescriptor, source: File): InstalledModel {
        val target = modelFile(descriptor)
        val parent = target.parentFile
            ?: throw ModelManagementException(
                ModelManagementErrorCode.INVALID_ARGUMENT,
                "模型目标路径缺少父目录：${target.path}",
            )
        try {
            if (!source.isFile) {
                throw ModelManagementException(
                    ModelManagementErrorCode.INVALID_ARGUMENT,
                    "导入来源不是普通文件：${source.path}",
                )
            }
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw ModelManagementException(
                    ModelManagementErrorCode.IO_ERROR,
                    "无法创建模型目录：${parent.path}",
                )
            }
            val temp = try {
                Files.createTempFile(parent.toPath(), ".import-", ".staging").toFile()
            } catch (error: IOException) {
                throw ModelManagementException(
                    ModelManagementErrorCode.IO_ERROR,
                    "无法创建导入临时文件：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            var moved = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                source.inputStream().use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            total += read
                            if (total > descriptor.sizeBytes) {
                                throw ModelManagementException(
                                    ModelManagementErrorCode.SIZE_MISMATCH,
                                    "导入来源大于期望大小：${descriptor.sizeBytes} 字节",
                                )
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                        }
                    }
                }
                if (total != descriptor.sizeBytes) {
                    throw ModelManagementException(
                        ModelManagementErrorCode.SIZE_MISMATCH,
                        "导入来源大小不符：期望 ${descriptor.sizeBytes}，实际 $total",
                    )
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (!actual.equals(descriptor.sha256, ignoreCase = true)) {
                    throw ModelManagementException(
                        ModelManagementErrorCode.CHECKSUM_MISMATCH,
                        "导入来源 SHA-256 不符：期望 ${descriptor.sha256}，实际 $actual",
                    )
                }
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                moved = true
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(temp.toPath())
                    } catch (_: IOException) {
                    } catch (_: SecurityException) {
                    }
                }
            }
        } catch (error: ModelManagementException) {
            throw error
        } catch (error: IOException) {
            throw ModelManagementException(
                ModelManagementErrorCode.IO_ERROR,
                "导入模型失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        } catch (error: SecurityException) {
            throw ModelManagementException(
                ModelManagementErrorCode.IO_ERROR,
                "无权访问模型文件：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        } catch (error: NoSuchAlgorithmException) {
            throw ModelManagementException(
                ModelManagementErrorCode.IO_ERROR,
                "运行环境缺少 SHA-256：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        return InstalledModel(
            id = descriptor.id,
            version = descriptor.version,
            file = target,
            sizeBytes = descriptor.sizeBytes,
            sha256 = descriptor.sha256,
        )
    }

    private fun matches(file: File, expectedSize: Long, expectedSha256: String): Boolean {
        try {
            if (!file.isFile) return false
            if (file.length() != expectedSize) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return actual.equals(expectedSha256, ignoreCase = true)
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        } catch (_: NoSuchAlgorithmException) {
            return false
        }
    }

    companion object {
        /** 与旧版 `filesDir/models` 平铺模型文件兼容的仓库；缓存位于独立的 `filesDir/model-cache`。 */
        fun forApp(filesDir: File): ModelRepository =
            ModelRepository(
                rootDir = File(filesDir, "models"),
                cacheDir = File(filesDir, "model-cache"),
                flatLayout = true,
            )
    }
}
