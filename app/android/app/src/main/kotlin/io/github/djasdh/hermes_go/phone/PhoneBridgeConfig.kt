package io.github.djasdh.hermes_go.phone

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * 手机桥接私有配置文件的原子读写。调用者提供私有路径；文件只包含
 * `{"v":1,"abstract":"...","token":"..."}`，权限尽量限制为仅属主可读写。
 */
internal object PhoneBridgeConfig {
    const val MAX_BYTES = 64 * 1024

    fun writeAtomic(file: File, abstractName: String, token: String) {
        require(abstractName.isNotEmpty() && '\u0000' !in abstractName) { "invalid abstract name" }
        require(token.isNotEmpty()) { "empty token" }
        val target = file.absoluteFile
        val directory = target.parentFile ?: throw IOException("配置路径没有父目录")
        if (directory.exists() && !directory.isDirectory) throw IOException("配置父路径不是目录")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建配置目录")
        }
        val text = Json.write(linkedMapOf("v" to 1, "abstract" to abstractName, "token" to token)) + "\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) throw IOException("配置过大")
        val temp = createOwnerOnlyTemp(directory, target.name)
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }

    /** 只删除仍由当前端点写入的配置；新端点已覆盖时保留新文件。 */
    fun deleteIfOwned(file: File, abstractName: String, token: String): Boolean {
        val target = file.absoluteFile
        return try {
            if (!target.exists() || Files.isSymbolicLink(target.toPath())) return false
            if (!target.isFile) return false
            val bytes = readBounded(target) ?: return false
            val parsed = try { Json.parse(String(bytes, Charsets.UTF_8)) as? Map<*, *> } catch (_: Exception) { null }
                ?: return false
            if (parsed["v"] != 1L || parsed["abstract"] != abstractName || parsed["token"] != token) return false
            target.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun readBounded(file: File): ByteArray? {
        FileInputStream(file).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > MAX_BYTES) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun createOwnerOnlyTemp(directory: File, name: String): File {
        val prefix = "." + name.take(40) + "."
        return try {
            Files.createTempFile(
                directory.toPath(),
                prefix,
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).toFile()
        } catch (_: Exception) {
            Files.createTempFile(directory.toPath(), prefix, ".tmp").toFile().also(::restrict)
        }
    }

    private fun restrict(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }
}
