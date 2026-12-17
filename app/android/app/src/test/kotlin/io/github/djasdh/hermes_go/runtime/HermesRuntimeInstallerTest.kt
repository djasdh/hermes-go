package io.github.djasdh.hermes_go.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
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
              "runtime": "hermes-headless",
              "protocolVersion": 2,
              "desktopCommit": "desktop-test",
              "hostVersion": "0.2.0",
              "runtimeVersion": "test",
              "abi": "arm64-v8a",
              "archive": "${archive.name}",
              "archiveBytes": ${archive.length()},
              "archiveSha256": "$sha",
              "uncompressedBytes": 4,
              "hermesVersion": "1.0.4",
              "hermesCommit": "hermes-test",
              "sharedCommit": "shared-test",
              "nodeVersion": "24.22.1",
              "nodeMinimumMajor": 24,
              "pythonVersion": "3.14.11",
              "bridgeVersion": "0.2.0",
              "capabilities": ["gateway-client"]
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
        assertEquals("test", paths.activeVersion)
        val installed = paths.versionManifest("test").inputStream().use(HermesRuntimeManifest::parse)
        assertEquals(2, installed.protocolVersion)
        assertEquals("desktop-test", installed.desktopCommit)
        assertTrue(File(paths.selectedRootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)
        assertTrue(File(paths.selectedRootfs, "opt/hermes-go/bin/hermes").isFile)
        assertTrue(File(paths.selectedRootfs, "opt/hermes-go/python/bin/python3.14").isFile)
        assertFalse(installer.installIfNeeded())
    }

    @Test
    fun consumesFullCompressedArchiveBeforeCheckingSizeAndDigest() {
        val temp = Files.createTempDirectory("hermes-installer-large").toFile()
        val archive = File(temp, "hermes-rootfs-test.tar.xz")
        // The XZ input buffer reads compressed data in chunks. A large
        // incompressible payload forces the tar reader to stop before the XZ
        // index/footer unless the installer explicitly drains the stream.
        writeArchive(archive, payloadBytes = 512 * 1024)
        val sha = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        val manifest = """
            {
              "runtime": "hermes-headless",
              "protocolVersion": 2,
              "hostVersion": "0.2.0",
              "runtimeVersion": "large-archive",
              "abi": "arm64-v8a",
              "archive": "${archive.name}",
              "archiveBytes": ${archive.length()},
              "archiveSha256": "$sha",
              "uncompressedBytes": ${archive.length()},
              "hermesVersion": "1.0.4",
              "hermesCommit": "hermes-test",
              "sharedCommit": "shared-test",
              "nodeVersion": "24.22.1",
              "nodeMinimumMajor": 24,
              "pythonVersion": "3.14.11",
              "bridgeVersion": "0.2.0",
              "capabilities": ["gateway-client"]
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
        assertEquals("large-archive", paths.activeVersion)
        assertTrue(File(paths.selectedRootfs, "opt/hermes-go/large.bin").isFile)
    }

    @Test
    fun rejectsArchiveWithWrongDigestWithoutActivatingIt() {
        val temp = Files.createTempDirectory("hermes-installer-digest").toFile()
        val archive = File(temp, "hermes-rootfs-test.tar.xz")
        writeArchive(archive)
        val manifest = """
            {
              "runtime": "hermes-headless",
              "protocolVersion": 2,
              "hostVersion": "0.2.0",
              "runtimeVersion": "bad-digest",
              "abi": "arm64-v8a",
              "archive": "${archive.name}",
              "archiveBytes": ${archive.length()},
              "archiveSha256": "0000000000000000000000000000000000000000000000000000000000000000",
              "uncompressedBytes": 4,
              "hermesVersion": "1.0.4",
              "hermesCommit": "hermes-test",
              "sharedCommit": "shared-test",
              "nodeVersion": "24.22.1",
              "nodeMinimumMajor": 24,
              "pythonVersion": "3.14.11",
              "bridgeVersion": "0.2.0",
              "capabilities": ["gateway-client"]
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

        try {
            installer.installIfNeeded()
            throw AssertionError("expected digest failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            assertEquals("RUNTIME_ARCHIVE_DIGEST_MISMATCH", error.code)
        }
        assertTrue(paths.activeVersion == null)
        assertFalse(paths.versionRootfs("bad-digest").exists())
    }

    @Test
    fun rejectsManifestWithInvalidUncompressedBytesBeforeExtracting() {
        val temp = Files.createTempDirectory("hermes-installer-manifest").toFile()
        val archive = File(temp, "hermes-rootfs-test.tar.xz")
        writeArchive(archive)
        val sha = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        val manifest = """
            {
              "runtime": "hermes-headless",
              "protocolVersion": 2,
              "hostVersion": "0.2.0",
              "runtimeVersion": "bad-manifest",
              "abi": "arm64-v8a",
              "archive": "${archive.name}",
              "archiveBytes": ${archive.length()},
              "archiveSha256": "$sha",
              "uncompressedBytes": 0,
              "hermesVersion": "1.0.4",
              "hermesCommit": "hermes-test",
              "sharedCommit": "shared-test",
              "nodeVersion": "24.22.1",
              "nodeMinimumMajor": 24,
              "pythonVersion": "3.14.11",
              "bridgeVersion": "0.2.0",
              "capabilities": ["gateway-client"]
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
        var openedArchive = false
        val installer = HermesRuntimeInstaller(
            openAsset = { name ->
                when (name) {
                    HermesRuntimeManifest.ASSET -> ByteArrayInputStream(manifest)
                    "runtime/${archive.name}" -> {
                        openedArchive = true
                        ByteArrayInputStream(archive.readBytes())
                    }
                    else -> throw IllegalArgumentException(name)
                }
            },
            paths = paths,
        )

        try {
            installer.installIfNeeded()
            throw AssertionError("expected manifest validation failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            assertEquals("RUNTIME_MANIFEST_INVALID", error.code)
        }
        assertFalse(openedArchive)
        assertEquals(null, paths.activeVersion)
        assertFalse(paths.versionRootfs("bad-manifest").exists())
    }

    private fun writeArchive(archive: File, payloadBytes: Int = 0) {
        FileOutputStream(archive).use { file ->
            XZOutputStream(file, LZMA2Options()).use { xz ->
                TarArchiveOutputStream(xz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    add(tar, "opt/hermes-go/bridge/bridge.cjs", "bridge".toByteArray(), 0x1A4)
                    add(tar, "opt/hermes-go/bin/node", "node".toByteArray(), 0x1ED)
                    add(tar, "opt/hermes-go/bin/hermes", "hermes".toByteArray(), 0x1ED)
                    add(tar, "opt/hermes-go/python/bin/python3.14", "python".toByteArray(), 0x1ED)
                    if (payloadBytes > 0) {
                        val payload = ByteArray(payloadBytes)
                        java.util.Random(0x5EED).nextBytes(payload)
                        add(tar, "opt/hermes-go/large.bin", payload, 0x1A4)
                    }
                }
            }
        }
    }

    private fun add(tar: TarArchiveOutputStream, name: String, bytes: ByteArray, mode: Int) {
        val entry = TarArchiveEntry(name).apply {
            size = bytes.size.toLong()
            this.mode = mode
        }
        tar.putArchiveEntry(entry)
        tar.write(bytes)
        tar.closeArchiveEntry()
    }
}

