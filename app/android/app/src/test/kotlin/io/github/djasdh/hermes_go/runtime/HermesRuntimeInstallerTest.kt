package io.github.djasdh.hermes_go.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

class HermesRuntimeInstallerTest {
    @Test
    fun installsArchiveAndRecordsDigest() {
        val temp = Files.createTempDirectory("hermes-installer").toFile()
        val archive = File(temp, "hermes-rootfs-test.tar.xz")
        writeArchive(archive)
        val sha = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        val manifest = """
            {
              "runtimeVersion": "test",
              "abi": "arm64-v8a",
              "archive": "${archive.name}",
              "archiveBytes": ${archive.length()},
              "archiveSha256": "$sha",
              "uncompressedBytes": 4,
              "hermesVersion": "1.0.4",
              "nodeVersion": "24.22.1",
              "pythonVersion": "3.14.11",
              "bridgeVersion": "0.1.0"
            }
        """.trimIndent().toByteArray()

        val paths = HermesRuntimePaths(
            base = File(temp, "base"),
            rootfs = File(temp, "base/runtime/rootfs"),
            home = File(temp, "base/home"),
            support = File(temp, "base/support"),
            tmp = File(temp, "tmp"),
            logs = File(temp, "base/logs"),
        )
        paths.ensure()

        val installer = HermesRuntimeInstaller(
            openAsset = { name ->
                when (name) {
                    HermesRuntimeManifest.ASSET -> ByteArrayInputStream(manifest)
                    "runtime/${archive.name}" -> ByteArrayInputStream(archive.readBytes())
                    else -> throw IllegalArgumentException(name)
                }
            },
            paths = paths,
        )

        assertTrue(installer.installIfNeeded())
        assertTrue(paths.installed)
        assertTrue(File(paths.rootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)
        assertTrue(File(paths.rootfs, "opt/hermes-go/bin/hermes").isFile)
        assertTrue(File(paths.rootfs, "opt/hermes-go/python/bin/python3.14").isFile)
        assertFalse(installer.installIfNeeded())
    }

    private fun writeArchive(archive: File) {
        FileOutputStream(archive).use { file ->
            XZOutputStream(file, LZMA2Options()).use { xz ->
                TarArchiveOutputStream(xz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    add(tar, "opt/hermes-go/bridge/bridge.cjs", "bridge", 0x1A4)
                    add(tar, "opt/hermes-go/bin/node", "node", 0x1ED)
                    add(tar, "opt/hermes-go/bin/hermes", "hermes", 0x1ED)
                    add(tar, "opt/hermes-go/python/bin/python3.14", "python", 0x1ED)
                }
            }
        }
    }

    private fun add(tar: TarArchiveOutputStream, name: String, content: String, mode: Int) {
        val bytes = content.toByteArray()
        val entry = TarArchiveEntry(name).apply {
            size = bytes.size.toLong()
            this.mode = mode
        }
        tar.putArchiveEntry(entry)
        tar.write(bytes)
        tar.closeArchiveEntry()
    }
}

