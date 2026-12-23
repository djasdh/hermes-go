package io.github.djasdh.hermes_go.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

class HermesRuntimeSelectionTest {
    @Test
    fun failedUpdateRollbackKeepsOldVersionAndStatusReportsIt() {
        val temp = Files.createTempDirectory("hermes-rollback").toFile()
        val paths = tempPaths(temp)
        paths.ensure()

        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive, "old-bridge")
        val oldManifest = manifestJson("1.0.0", "old", oldArchive)
        val oldInstaller = installer(paths, oldManifest, oldArchive)
        assertTrue(oldInstaller.installIfNeeded())
        assertTrue(paths.installed)
        assertEquals("1.0.0", paths.activeVersion)

        // Simulate a failure after the new version has already replaced the
        // old directory: writing the installed digest fails because the target
        // path is now a directory. The installer must restore the old version.
        val digestFile = File(paths.runtime, "version.json")
        digestFile.delete()
        assertTrue(digestFile.mkdirs())

        val newArchive = File(temp, "new.tar.xz")
        writeArchive(newArchive, "new-bridge")
        val newManifest = manifestJson("1.0.0", "new", newArchive)
        val updateInstaller = installer(paths, newManifest, newArchive)
        val failure = try {
            updateInstaller.installIfNeeded()
            throw AssertionError("expected install failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            error
        }
        assertEquals("RUNTIME_INSTALL_FAILED", failure.code)

        assertEquals("1.0.0", paths.activeVersion)
        assertTrue(paths.installed)
        assertEquals(
            "old-bridge",
            File(paths.versionRootfs("1.0.0"), "opt/hermes-go/bridge/bridge.cjs").readText(),
        )

        val status = installFailureStatus(
            current = HermesRuntimeStatus(
                phase = HermesRuntimePhase.INSTALLING,
                installProgress = 55,
                error = "previous error",
                errorCode = "PREVIOUS_CODE",
            ),
            remaining = mapOf(
                "runtimeVersion" to paths.activeVersion,
                "hostVersion" to "0.2.0",
                "capabilities" to listOf("gateway-client"),
            ),
            runtimeAvailable = paths.installed,
            error = failure,
        )
        assertEquals(HermesRuntimePhase.STOPPED, status.phase)
        assertEquals("RUNTIME_INSTALL_FAILED", status.errorCode)
        assertEquals(failure.message, status.error)
        assertNull(status.installProgress)
        assertEquals("1.0.0", status.runtimeVersion)
        assertEquals("0.2.0", status.runtimeHostVersion)
        assertEquals(listOf("gateway-client"), status.runtimeCapabilities)
        assertEquals("RUNTIME_INSTALL_FAILED", status.toMap()["errorCode"])
    }

    @Test
    fun failedFirstInstallReportsNotInstalledWithPreservedErrorCode() {
        val failure = HermesRuntimeInstaller.Failure(
            "RUNTIME_ARCHIVE_DIGEST_MISMATCH",
            "runtime archive checksum mismatch",
        )
        val status = installFailureStatus(
            current = HermesRuntimeStatus(
                phase = HermesRuntimePhase.INSTALLING,
                installProgress = 12,
                runtimeVersion = "stale",
            ),
            remaining = emptyMap(),
            runtimeAvailable = false,
            error = failure,
        )
        assertEquals(HermesRuntimePhase.NOT_INSTALLED, status.phase)
        assertEquals("RUNTIME_ARCHIVE_DIGEST_MISMATCH", status.errorCode)
        assertEquals(failure.message, status.error)
        assertNull(status.installProgress)
        assertNull(status.runtimeVersion)
        assertTrue(status.runtimeCapabilities.isEmpty())
    }

    @Test
    fun failedFirstInstallRemovesCommittedVersionDirectory() {
        val temp = Files.createTempDirectory("hermes-first-failure").toFile()
        val paths = tempPaths(temp)
        paths.ensure()
        val digestFile = File(paths.runtime, "version.json")
        assertTrue(digestFile.mkdirs())

        val archive = File(temp, "first.tar.xz")
        writeArchive(archive, "first-bridge")
        val manifest = manifestJson("1.0.0", "first", archive)
        val failure = try {
            installer(paths, manifest, archive).installIfNeeded()
            throw AssertionError("expected install failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            error
        }
        assertEquals("RUNTIME_INSTALL_FAILED", failure.code)
        assertNull(paths.activeVersion)
        assertFalse(paths.installed)
        assertFalse(paths.versionDirectory("1.0.0").exists())
        assertFalse(paths.versionRootfs("1.0.0").exists())
        assertEquals(
            emptyList<String>(),
            paths.versions.listFiles().orEmpty().map { it.name }.filter { it.startsWith(".") },
        )
    }

    @Test
    fun failedUpdateToNewVersionRemovesNewVersionAndKeepsOldOne() {
        val temp = Files.createTempDirectory("hermes-update-failure").toFile()
        val paths = tempPaths(temp)
        paths.ensure()

        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive, "old-bridge")
        assertTrue(installer(paths, manifestJson("1.0.0", "old", oldArchive), oldArchive).installIfNeeded())
        assertEquals("1.0.0", paths.activeVersion)

        val digestFile = File(paths.runtime, "version.json")
        assertTrue(digestFile.delete())
        assertTrue(digestFile.mkdirs())

        val newArchive = File(temp, "new.tar.xz")
        writeArchive(newArchive, "new-bridge")
        val failure = try {
            installer(paths, manifestJson("2.0.0", "new", newArchive), newArchive).installIfNeeded()
            throw AssertionError("expected install failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            error
        }
        assertEquals("RUNTIME_INSTALL_FAILED", failure.code)
        assertEquals("1.0.0", paths.activeVersion)
        assertTrue(paths.installed)
        assertEquals(
            "old-bridge",
            File(paths.versionRootfs("1.0.0"), "opt/hermes-go/bridge/bridge.cjs").readText(),
        )
        assertFalse(paths.versionDirectory("2.0.0").exists())
        assertFalse(paths.versionRootfs("2.0.0").exists())
    }

    private fun tempPaths(temp: File) = HermesRuntimePaths(
        base = File(temp, "base"),
        rootfs = File(temp, "base/runtime/rootfs"),
        home = File(temp, "base/home"),
        support = File(temp, "base/support"),
        tmp = File(temp, "tmp"),
        logs = File(temp, "base/logs"),
    )

    private fun installer(paths: HermesRuntimePaths, manifest: ByteArray, archive: File) =
        HermesRuntimeInstaller(
            openAsset = { name ->
                when (name) {
                    HermesRuntimeManifest.ASSET -> ByteArrayInputStream(manifest)
                    "runtime/${archive.name}" -> ByteArrayInputStream(archive.readBytes())
                    else -> throw IllegalArgumentException(name)
                }
            },
            paths = paths,
        )

    private fun manifestJson(
        version: String,
        archiveName: String,
        archive: File,
        capabilities: List<String> = listOf("gateway-client"),
    ): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        return JSONObject()
            .put("runtime", "hermes-headless")
            .put("protocolVersion", 2)
            .put("hostVersion", "0.2.0")
            .put("runtimeVersion", version)
            .put("abi", "arm64-v8a")
            .put("archive", archive.name)
            .put("archiveBytes", archive.length())
            .put("archiveSha256", sha)
            .put("uncompressedBytes", 4)
            .put("hermesVersion", archiveName)
            .put("hermesCommit", "hermes-test")
            .put("sharedCommit", "shared-test")
            .put("nodeVersion", "24.22.1")
            .put("nodeMinimumMajor", 24)
            .put("pythonVersion", "3.14.11")
            .put("bridgeVersion", "0.2.0")
            .put("capabilities", org.json.JSONArray().apply { capabilities.forEach(::put) })
            .toString(2)
            .toByteArray()
    }

    private fun writeArchive(archive: File, bridgeContent: String) {
        FileOutputStream(archive).use { file ->
            XZOutputStream(file, LZMA2Options()).use { xz ->
                TarArchiveOutputStream(xz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    add(tar, "opt/hermes-go/bridge/bridge.cjs", bridgeContent, 0x1A4)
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
