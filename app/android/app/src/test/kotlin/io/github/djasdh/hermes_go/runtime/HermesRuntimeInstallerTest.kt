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

    @Test
    fun successfulInstallPrunesObsoleteManagedRuntimeAndLegacyRootfsOnly() {
        val temp = Files.createTempDirectory("hermes-prune-success").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive)
        val oldManifest = installerManifest("1.0.0", oldArchive)
        assertTrue(installerFor(paths, oldManifest, oldArchive).installIfNeeded())
        assertEquals("1.0.0", paths.activeVersion)

        writeRootfsFiles(paths.rootfs)
        val staleStaging = File(paths.versions, ".2.0.0.staging-7").apply {
            mkdirs()
            File(this, "leftover").writeText("leftover")
        }
        val staleBackup = File(paths.versions, ".1.0.0.backup-7").apply {
            mkdirs()
            File(this, "leftover").writeText("leftover")
        }
        val stalePointer = File(paths.runtime, ".current.7.tmp").apply { writeText("1.0.0") }
        val unknownVersionsFile = File(paths.versions, "notes.txt").apply { writeText("keep") }
        val unknownDirectory = File(paths.versions, "foreign").apply {
            mkdirs()
            File(this, "data.txt").writeText("keep")
        }
        val unownedVersionName = File(paths.versions, "1.2.3").apply {
            mkdirs()
            File(this, "manifest.json").writeText("{\"unrelated\":true}")
        }
        val unknownRuntimeFile = File(paths.runtime, "keep.txt").apply { writeText("keep") }
        val userFile = File(paths.home, "precious.txt").apply { writeText("user data") }
        val logFile = File(paths.logs, "runtime.log").apply { writeText("log") }

        val newArchive = File(temp, "new.tar.xz")
        writeArchive(newArchive)
        val newManifest = installerManifest("2.0.0", newArchive)
        val newInstaller = installerFor(paths, newManifest, newArchive)

        assertTrue(newInstaller.installIfNeeded())
        assertEquals("2.0.0", paths.activeVersion)
        assertTrue(paths.installed)
        assertTrue(newInstaller.isCurrent())
        assertFalse(paths.versionDirectory("1.0.0").exists())
        assertFalse(paths.rootfs.exists())
        assertFalse(staleStaging.exists())
        assertFalse(staleBackup.exists())
        assertFalse(stalePointer.exists())

        assertTrue(unknownVersionsFile.isFile)
        assertEquals("keep", File(unknownDirectory, "data.txt").readText())
        assertEquals("{\"unrelated\":true}", File(unownedVersionName, "manifest.json").readText())
        assertTrue(unknownRuntimeFile.isFile)
        assertEquals("user data", userFile.readText())
        assertEquals("log", logFile.readText())
        assertTrue(File(paths.versionRootfs("2.0.0"), "opt/hermes-go/bridge/bridge.cjs").isFile)
    }

    @Test
    fun alreadyCurrentInstallPrunesObsoleteVersionsAndTempLeftovers() {
        val temp = Files.createTempDirectory("hermes-prune-current").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val archive = File(temp, "current.tar.xz")
        writeArchive(archive)
        val manifest = installerManifest("1.0.0", archive)
        val installer = installerFor(paths, manifest, archive)
        assertTrue(installer.installIfNeeded())

        writeCompleteVersion(paths, "0.9.0")
        val staleStaging = File(paths.versions, ".0.9.0.staging-3").apply {
            mkdirs()
            File(this, "x").writeText("x")
        }
        val unknown = File(paths.versions, "unknown.txt").apply { writeText("keep") }

        assertFalse(installer.installIfNeeded())
        assertEquals("1.0.0", paths.activeVersion)
        assertFalse(paths.versionDirectory("0.9.0").exists())
        assertFalse(staleStaging.exists())
        assertTrue(unknown.isFile)
        assertTrue(installer.isCurrent())
    }

    @Test
    fun pruneRequiresValidAndMatchedCurrentRuntime() {
        val temp = Files.createTempDirectory("hermes-prune-invalid").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val archive = File(temp, "base.tar.xz")
        writeArchive(archive)
        val manifest = installerManifest("1.0.0", archive)
        val installer = installerFor(paths, manifest, archive)
        assertTrue(installer.installIfNeeded())
        writeCompleteVersion(paths, "0.9.0")
        writeRootfsFiles(paths.rootfs)

        val differentArchive = File(temp, "different.tar.xz")
        writeArchive(differentArchive, payloadBytes = 4096)
        val differentManifest = installerManifest("2.0.0", differentArchive)
        val differentInstaller = installerFor(paths, differentManifest, differentArchive)
        assertFalse(differentInstaller.isCurrent())
        differentInstaller.pruneObsoleteRuntimes()
        assertTrue(paths.versionDirectory("0.9.0").exists())
        assertTrue(File(paths.rootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)

        assertTrue(File(paths.versionRootfs("1.0.0"), "opt/hermes-go/bin/hermes").delete())
        assertFalse(installer.isCurrent())
        installer.pruneObsoleteRuntimes()
        assertTrue(paths.versionDirectory("0.9.0").exists())
        assertTrue(File(paths.rootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)
    }

    @Test
    fun pruneKeepsLegacyRuntimeWhenNoVersionedCurrentExists() {
        val temp = Files.createTempDirectory("hermes-prune-legacy").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        writeRootfsFiles(paths.rootfs)
        val archive = File(temp, "legacy.tar.xz")
        writeArchive(archive)
        val manifest = installerManifest("1.0.0", archive)
        val sha = org.json.JSONObject(String(manifest, Charsets.UTF_8)).getString("archiveSha256")
        File(paths.runtime, "version.json").writeText(
            org.json.JSONObject()
                .put("runtimeVersion", "legacy")
                .put("archiveSha256", sha)
                .toString(),
        )
        assertTrue(paths.installed)

        installerFor(paths, manifest, archive).pruneObsoleteRuntimes()
        assertTrue(File(paths.rootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)
        assertTrue(paths.installed)
    }

    @Test
    fun pruneNeverFollowsSymlinksOrDeletesUserData() {
        val temp = Files.createTempDirectory("hermes-prune-symlink").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val archive = File(temp, "base.tar.xz")
        writeArchive(archive)
        val manifest = installerManifest("1.0.0", archive)
        val installer = installerFor(paths, manifest, archive)
        assertTrue(installer.installIfNeeded())

        val userData = File(temp, "user-data").apply {
            mkdirs()
            File(this, "secret.txt").writeText("secret")
        }
        val outside = File(temp, "outside").apply {
            mkdirs()
            File(this, "outside.txt").writeText("outside")
        }
        writeCompleteVersion(paths, "0.9.0")
        Files.createSymbolicLink(
            File(paths.versionDirectory("0.9.0"), "user-link").toPath(),
            userData.toPath(),
        )
        Files.createSymbolicLink(
            File(paths.versionRootfs("0.9.0"), "outside-link").toPath(),
            outside.toPath(),
        )
        val linkedVersion = File(paths.versions, "0.8.0")
        Files.createSymbolicLink(linkedVersion.toPath(), userData.toPath())
        assertTrue(paths.rootfs.delete())
        Files.createSymbolicLink(paths.rootfs.toPath(), userData.toPath())
        val homeFile = File(paths.home, "precious.txt").apply { writeText("home") }

        assertFalse(installer.installIfNeeded())
        assertFalse(paths.versionDirectory("0.9.0").exists())
        assertEquals("secret", File(userData, "secret.txt").readText())
        assertEquals("outside", File(outside, "outside.txt").readText())
        assertTrue(Files.isSymbolicLink(linkedVersion.toPath()))
        assertTrue(Files.isSymbolicLink(paths.rootfs.toPath()))
        assertEquals("secret", File(userData, "secret.txt").readText())
        assertEquals("home", homeFile.readText())
        assertTrue(installer.isCurrent())
    }

    @Test
    fun failedUpgradeKeepsOldRuntimeAndSkipsCleanupForRecovery() {
        val temp = Files.createTempDirectory("hermes-prune-failed-upgrade").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive)
        val oldManifest = installerManifest("1.0.0", oldArchive)
        assertTrue(installerFor(paths, oldManifest, oldArchive).installIfNeeded())
        assertEquals("1.0.0", paths.activeVersion)
        writeCompleteVersion(paths, "0.9.0")
        writeRootfsFiles(paths.rootfs)

        val digestFile = File(paths.runtime, "version.json")
        assertTrue(digestFile.delete())
        assertTrue(digestFile.mkdirs())

        val newArchive = File(temp, "new.tar.xz")
        writeArchive(newArchive, payloadBytes = 4096)
        val newManifest = installerManifest("2.0.0", newArchive)
        val failure = try {
            installerFor(paths, newManifest, newArchive).installIfNeeded()
            throw AssertionError("expected install failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            error
        }
        assertEquals("RUNTIME_INSTALL_FAILED", failure.code)
        assertEquals("1.0.0", paths.activeVersion)
        assertTrue(paths.installed)
        assertTrue(File(paths.versionRootfs("1.0.0"), "opt/hermes-go/bridge/bridge.cjs").isFile)
        assertTrue(paths.versionDirectory("0.9.0").exists())
        assertTrue(File(paths.rootfs, "opt/hermes-go/bridge/bridge.cjs").isFile)
        assertFalse(paths.versionDirectory("2.0.0").exists())
    }

    @Test
    fun pruneRetriesIncompleteCleanupAndHandlesReadOnlyDirectories() {
        val temp = Files.createTempDirectory("hermes-prune-failure").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive)
        val oldManifest = installerManifest("1.0.0", oldArchive)
        assertTrue(installerFor(paths, oldManifest, oldArchive).installIfNeeded())
        val pending = File(paths.versions, ".0.9.0.backup-123")
        val mount = File(pending, "rootfs/opt/hermes-go/phone").apply { mkdirs() }
        Files.setPosixFilePermissions(mount.toPath(), emptySet())
        val locked = File(pending, "rootfs/locked").apply {
            mkdirs()
            File(this, "keep.txt").writeText("locked")
        }
        assertTrue(locked.setWritable(false, false))
        try {
            val newArchive = File(temp, "new.tar.xz")
            writeArchive(newArchive)
            val newManifest = installerManifest("2.0.0", newArchive)
            val newInstaller = installerFor(paths, newManifest, newArchive)

            assertTrue(newInstaller.installIfNeeded())
            assertEquals("2.0.0", paths.activeVersion)
            assertTrue(paths.installed)
            assertTrue(newInstaller.isCurrent())
            assertFalse(pending.exists())
        } finally {
            locked.setWritable(true, false)
        }
    }

    @Test
    fun staleStagingSymlinkIsRejectedWithoutTouchingItsTarget() {
        val temp = Files.createTempDirectory("hermes-prune-staging-link").toFile()
        val paths = installerPaths(temp)
        paths.ensure()
        val userData = File(temp, "user-data").apply {
            mkdirs()
            File(this, "secret.txt").writeText("secret")
        }
        val staging = File(
            paths.versions,
            ".1.0.0.staging-${Thread.currentThread().id}",
        )
        Files.createSymbolicLink(staging.toPath(), userData.toPath())
        val archive = File(temp, "staging.tar.xz")
        writeArchive(archive)
        val manifest = installerManifest("1.0.0", archive)

        val failure = try {
            installerFor(paths, manifest, archive).installIfNeeded()
            throw AssertionError("expected unsafe staging failure")
        } catch (error: HermesRuntimeInstaller.Failure) {
            error
        }
        assertEquals("RUNTIME_STAGING_UNSAFE", failure.code)
        assertEquals("secret", File(userData, "secret.txt").readText())
        assertTrue(Files.isSymbolicLink(staging.toPath()))
        assertFalse(paths.installed)
    }

    private fun installerPaths(temp: File) = HermesRuntimePaths(
        base = File(temp, "base"),
        rootfs = File(temp, "base/runtime/rootfs"),
        home = File(temp, "base/home"),
        support = File(temp, "base/support"),
        tmp = File(temp, "tmp"),
        logs = File(temp, "base/logs"),
    )

    private fun installerFor(paths: HermesRuntimePaths, manifest: ByteArray, archive: File) =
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

    private fun installerManifest(version: String, archive: File): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        return org.json.JSONObject()
            .put("runtime", "hermes-headless")
            .put("protocolVersion", 2)
            .put("hostVersion", "0.2.0")
            .put("bridgeVersion", "0.2.0")
            .put("runtimeVersion", version)
            .put("abi", "arm64-v8a")
            .put("archive", archive.name)
            .put("archiveBytes", archive.length())
            .put("archiveSha256", sha)
            .put("uncompressedBytes", 4)
            .put("hermesVersion", "1.0.4")
            .put("hermesCommit", "hermes-test")
            .put("sharedCommit", "shared-test")
            .put("nodeVersion", "24.22.1")
            .put("nodeMinimumMajor", 24)
            .put("pythonVersion", "3.14.11")
            .put("capabilities", org.json.JSONArray().put("gateway-client"))
            .toString(2)
            .toByteArray()
    }

    private fun writeRootfsFiles(rootfs: File) {
        val files = mapOf(
            "opt/hermes-go/bridge/bridge.cjs" to "bridge",
            "opt/hermes-go/bin/node" to "node",
            "opt/hermes-go/bin/hermes" to "hermes",
            "opt/hermes-go/python/bin/python3.14" to "python",
        )
        files.forEach { (relative, content) ->
            File(rootfs, relative).apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }
    }

    private fun writeCompleteVersion(paths: HermesRuntimePaths, version: String) {
        writeRootfsFiles(paths.versionRootfs(version))
        paths.versionManifest(version).apply {
            parentFile?.mkdirs()
            writeText(
                org.json.JSONObject()
                    .put("runtime", "hermes-headless")
                    .put("protocolVersion", 2)
                    .put("hostVersion", "0.2.0")
                    .put("bridgeVersion", "0.2.0")
                    .put("runtimeVersion", version)
                    .put("abi", "arm64-v8a")
                    .put("archiveSha256", "sha-$version")
                    .put("capabilities", org.json.JSONArray().put("gateway-client"))
                    .toString(2),
            )
        }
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

