package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.io.FileInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var cache: File
    private lateinit var repository: RepositoryFixture

    @Before
    fun setUp() {
        root = File(temp.root, "models")
        cache = File(temp.root, "cache")
        repository = RepositoryFixture(root, cache)
    }

    private fun sourceFile(name: String, bytes: ByteArray): File =
        File(temp.root, name).apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }

    @Test
    fun recognizesPreinstalledVerifiedModelsAndRejectsCorruptMissingOrPartialFiles() {
        val installedBytes = "installed-embedding-model-v1".toByteArray()
        val installedDescriptor = DescriptorFixture(
            id = "org.example/embed",
            version = "1.0.0",
            fileName = "model.litertlm",
            bytes = installedBytes,
        )
        val target = repository.modelFile(installedDescriptor)
        assertEquals(File(File(File(root, installedDescriptor.id), installedDescriptor.version), installedDescriptor.fileName), target)
        target.parentFile!!.mkdirs()
        target.writeBytes(installedBytes)

        // 同名缓存分片即使内容完整也不等于已安装模型。
        val cachedPartial = File(cache, "${installedDescriptor.id}/${installedDescriptor.version}/${installedDescriptor.fileName}.part")
        cachedPartial.parentFile!!.mkdirs()
        cachedPartial.writeBytes(installedBytes)

        val missingDescriptor = DescriptorFixture("org.example/missing", "1", "missing.bin", "missing".toByteArray())
        val fresh = RepositoryFixture(root, cache)
        val found = fresh.listInstalled(listOf(missingDescriptor, installedDescriptor))
        assertEquals(1, found.size)
        val recognized = found.single()
        assertEquals(installedDescriptor.id, recognized.id)
        assertEquals(installedDescriptor.version, recognized.version)
        assertEquals(target, recognized.file)
        assertEquals(installedDescriptor.sizeBytes, recognized.sizeBytes)
        assertEquals(installedDescriptor.sha256, recognized.sha256)
        assertTrue(fresh.verify(recognized))
        assertNotNull(fresh.installed(installedDescriptor))
        assertNull(fresh.installed(missingDescriptor))

        // 大小相同但内容被篡改也必须按 SHA-256 判为未安装。
        target.writeBytes(ByteArray(installedBytes.size) { (installedBytes[it].toInt() xor 0x5A).toByte() })
        assertNull(fresh.installed(installedDescriptor))
        assertFalse(fresh.verify(recognized))
        assertEquals(0, fresh.listInstalled(listOf(installedDescriptor)).size)

        // 目标路径若是目录而不是普通文件也不得识别。
        target.delete()
        target.mkdirs()
        assertNull(fresh.installed(installedDescriptor))
    }

    @Test
    fun importVerifiesBeforeAtomicReplacementAndLeavesOldTargetIntactOnFailure() {
        val oldBytes = "old-model-content".toByteArray()
        val oldDescriptor = DescriptorFixture("org.example/embed", "1.0.0", "weights.bin", oldBytes)
        val importedOld = repository.importVerified(oldDescriptor, sourceFile("old.src", oldBytes))
        val target = importedOld.file
        assertEquals(repository.modelFile(oldDescriptor), target)
        assertArrayEquals(oldBytes, target.readBytes())

        val newBytes = "new-model-content-longer-than-old".toByteArray()
        val newDescriptor = DescriptorFixture("org.example/embed", "1.0.0", "weights.bin", newBytes)
        val corruptSameSize = ByteArray(newBytes.size) { index -> (index * 31 + 7).toByte() }

        expectManagementError("CHECKSUM_MISMATCH") {
            repository.importVerified(newDescriptor, sourceFile("corrupt.src", corruptSameSize))
        }
        assertArrayEquals("SHA 校验失败不得覆盖旧模型", oldBytes, target.readBytes())
        assertNull(repository.installed(newDescriptor))
        assertNotNull(repository.installed(oldDescriptor))
        assertTrue(
            "失败导入后目标目录不得残留临时文件：${target.parentFile!!.list()?.toList()}",
            target.parentFile!!.listFiles().orEmpty().none {
                it.name.endsWith(".tmp") || it.name.endsWith(".part") || it.name.endsWith(".new")
            },
        )

        expectManagementError("SIZE_MISMATCH") {
            repository.importVerified(newDescriptor, sourceFile("short.src", "short".toByteArray()))
        }
        assertArrayEquals("大小校验失败不得覆盖旧模型", oldBytes, target.readBytes())

        val importedNew = repository.importVerified(newDescriptor, sourceFile("new.src", newBytes))
        assertEquals(target, importedNew.file)
        assertEquals(newDescriptor.sizeBytes, importedNew.sizeBytes)
        assertEquals(newDescriptor.sha256, importedNew.sha256)
        assertArrayEquals(newBytes, target.readBytes())
        assertArrayEquals("导入是复制而非移动源文件", newBytes, File(temp.root, "new.src").readBytes())
        assertNull("旧摘要不再被识别为已安装版本", repository.installed(oldDescriptor))
        val fresh = RepositoryFixture(root, cache)
        val recognizedNew = fresh.installed(newDescriptor)
        assertNotNull(recognizedNew)
        assertEquals(newDescriptor.sha256, recognizedNew!!.sha256)
        assertTrue(fresh.verify(recognizedNew))
        assertTrue(
            "成功导入后目标目录不得残留临时文件",
            target.parentFile!!.listFiles().orEmpty().none {
                it.name.endsWith(".tmp") || it.name.endsWith(".part") || it.name.endsWith(".new")
            },
        )
    }

    @Test
    fun atomicReplacementKeepsAlreadyOpenOldReaderOnOldInode() {
        val oldBytes = "old-inode-model-bytes".toByteArray()
        val newBytes = "new-inode-model-bytes".toByteArray()
        val oldDescriptor = DescriptorFixture("org.example/atomic", "1", "model.bin", oldBytes)
        val target = repository.importVerified(oldDescriptor, sourceFile("atomic-old.src", oldBytes)).file
        val newDescriptor = DescriptorFixture("org.example/atomic", "1", "model.bin", newBytes)

        val oldReader = FileInputStream(target)
        try {
            repository.importVerified(newDescriptor, sourceFile("atomic-new.src", newBytes))
            assertArrayEquals(
                "原子替换应换名到新 inode，已打开旧流继续读取旧内容",
                oldBytes,
                oldReader.readBytes(),
            )
        } finally {
            oldReader.close()
        }
        assertArrayEquals(newBytes, target.readBytes())
    }
}
