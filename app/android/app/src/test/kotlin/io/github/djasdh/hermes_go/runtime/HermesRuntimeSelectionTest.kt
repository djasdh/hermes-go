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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HermesRuntimeSelectionTest {
    @Test
    fun selectRuntimeRejectsIncompleteUnsafeAndMismatchedVersions() {
        val temp = Files.createTempDirectory("hermes-select").toFile()
        val paths = tempPaths(temp)
        paths.ensure()
        writeCompleteVersion(paths, "base")
        writeCompleteVersion(paths, "next")
        paths.activateVersion("base")

        val onActivated = mutableListOf<String>()
        val coordinator = HermesRuntimeSwitchCoordinator(
            paths = paths,
            worker = HermesRuntimeWorker(),
            currentPhase = { HermesRuntimePhase.STOPPED },
            processAlive = { false },
            onActivated = {
                onActivated += paths.activeVersion.orEmpty()
                mapOf("runtimeVersion" to paths.activeVersion)
            },
        )

        assertFailure(coordinator.selectRuntime("../escape"), "RUNTIME_VERSION_INVALID")
        assertFailure(coordinator.selectRuntime("bad/name"), "RUNTIME_VERSION_INVALID")
        assertFailure(coordinator.selectRuntime("missing"), "RUNTIME_VERSION_NOT_INSTALLED")

        val noManifest = "no-manifest"
        writeRootfs(paths.versionRootfs(noManifest))
        assertFailure(coordinator.selectRuntime(noManifest), "RUNTIME_MANIFEST_MISSING")

        val malformed = "malformed-manifest"
        writeRootfs(paths.versionRootfs(malformed))
        paths.versionManifest(malformed).apply {
            parentFile?.mkdirs()
            writeText("{not json")
        }
        assertFailure(coordinator.selectRuntime(malformed), "RUNTIME_MANIFEST_INVALID")

        writeCompleteVersion(paths, "mismatch", manifestVersion = "other")
        assertFailure(coordinator.selectRuntime("mismatch"), "RUNTIME_MANIFEST_MISMATCH")

        for (protocol in listOf(null, 1, 3)) {
            val version = "incompatible-$protocol"
            writeCompleteVersion(paths, version, protocol = protocol)
            assertFailure(coordinator.selectRuntime(version), "RUNTIME_PROTOCOL_INCOMPATIBLE")
        }

        val requiredFiles = listOf(
            "opt/hermes-go/bridge/bridge.cjs",
            "opt/hermes-go/bin/node",
            "opt/hermes-go/bin/hermes",
            "opt/hermes-go/python/bin/python3.14",
        )
        requiredFiles.forEachIndexed { index, omitted ->
            val version = "incomplete-$index"
            writeCompleteVersion(paths, version, omitted = setOf(omitted))
            assertFailure(coordinator.selectRuntime(version), "RUNTIME_ROOTFS_INCOMPLETE")
        }

        assertEquals("base", paths.activeVersion)
        assertTrue(onActivated.isEmpty())

        val selected = coordinator.selectRuntime("next")
        assertTrue(selected.isSuccess)
        assertEquals("next", paths.activeVersion)
        assertEquals(listOf("next"), onActivated)
    }

    @Test
    fun selectRuntimeRejectsUnsafePhasesAndRunningProcess() {
        val temp = Files.createTempDirectory("hermes-select-phase").toFile()
        val paths = tempPaths(temp)
        paths.ensure()
        writeCompleteVersion(paths, "base")
        writeCompleteVersion(paths, "next")
        paths.activateVersion("base")

        val unsafePhases = listOf(
            HermesRuntimePhase.INSTALLING,
            HermesRuntimePhase.STARTING,
            HermesRuntimePhase.STOPPING,
            HermesRuntimePhase.RUNNING,
        )
        unsafePhases.forEach { phase ->
            val coordinator = HermesRuntimeSwitchCoordinator(
                paths = paths,
                worker = HermesRuntimeWorker(),
                currentPhase = { phase },
                processAlive = { false },
                onActivated = { throw AssertionError("activation must not run while $phase") },
            )
            assertFailure(coordinator.selectRuntime("next"), "RUNTIME_SWITCH_BUSY")
            assertEquals("base", paths.activeVersion)
        }

        val runningCoordinator = HermesRuntimeSwitchCoordinator(
            paths = paths,
            worker = HermesRuntimeWorker(),
            currentPhase = { HermesRuntimePhase.STOPPED },
            processAlive = { true },
            onActivated = { throw AssertionError("activation must not run while process is alive") },
        )
        assertFailure(runningCoordinator.selectRuntime("next"), "RUNTIME_SWITCH_RUNNING")
        assertEquals("base", paths.activeVersion)
    }

    @Test
    fun selectRuntimeWaitsForQueuedWorkerOperationBeforeActivating() {
        val temp = Files.createTempDirectory("hermes-select-serial").toFile()
        val paths = tempPaths(temp)
        paths.ensure()
        writeCompleteVersion(paths, "base")
        writeCompleteVersion(paths, "next")
        paths.activateVersion("base")

        val worker = HermesRuntimeWorker()
        val operationStarted = CountDownLatch(1)
        val releaseOperation = CountDownLatch(1)
        val order = mutableListOf<String>()
        worker.execute {
            order += "operation-start"
            operationStarted.countDown()
            releaseOperation.await(5, TimeUnit.SECONDS)
            order += "operation-end"
        }
        assertTrue(operationStarted.await(5, TimeUnit.SECONDS))

        val coordinator = HermesRuntimeSwitchCoordinator(
            paths = paths,
            worker = worker,
            currentPhase = { HermesRuntimePhase.STOPPED },
            processAlive = { false },
            onActivated = {
                order += "activated:${paths.activeVersion}"
                mapOf("runtimeVersion" to paths.activeVersion)
            },
        )
        val result = AtomicReference<Result<Map<String, Any?>>>()
        val selector = thread(name = "select-runtime-test") {
            result.set(coordinator.selectRuntime("next"))
        }
        awaitWaiting(selector)

        assertEquals("base", paths.activeVersion)
        assertEquals(listOf("operation-start"), order)

        releaseOperation.countDown()
        selector.join(5_000)
        assertTrue(result.get().isSuccess)
        assertEquals("next", paths.activeVersion)
        assertEquals(listOf("operation-start", "operation-end", "activated:next"), order)
    }

    @Test
    fun selectRuntimeRechecksPhaseOnWorkerAfterPrecheck() {
        val temp = Files.createTempDirectory("hermes-select-recheck").toFile()
        val paths = tempPaths(temp)
        paths.ensure()
        writeCompleteVersion(paths, "base")
        writeCompleteVersion(paths, "next")
        paths.activateVersion("base")

        val worker = HermesRuntimeWorker()
        val operationStarted = CountDownLatch(1)
        val releaseOperation = CountDownLatch(1)
        worker.execute {
            operationStarted.countDown()
            releaseOperation.await(5, TimeUnit.SECONDS)
        }
        assertTrue(operationStarted.await(5, TimeUnit.SECONDS))

        val phase = AtomicReference(HermesRuntimePhase.STOPPED)
        val coordinator = HermesRuntimeSwitchCoordinator(
            paths = paths,
            worker = worker,
            currentPhase = { phase.get() },
            processAlive = { false },
            onActivated = { throw AssertionError("activation must not run after phase changed") },
        )
        val result = AtomicReference<Result<Map<String, Any?>>>()
        val selector = thread(name = "select-runtime-recheck-test") {
            result.set(coordinator.selectRuntime("next"))
        }
        awaitWaiting(selector)

        // A queued start/connect operation moves to an unsafe phase while the
        // selector is already waiting on the worker queue.
        phase.set(HermesRuntimePhase.STARTING)
        releaseOperation.countDown()
        selector.join(5_000)

        assertFailure(result.get(), "RUNTIME_SWITCH_BUSY")
        assertEquals("base", paths.activeVersion)
    }

    @Test
    fun selectedRuntimeMissingPackagedCapabilitiesIsUpdatedAndRejectedOnSwitch() {
        val temp = Files.createTempDirectory("hermes-capability-update").toFile()
        val paths = tempPaths(temp)
        paths.ensure()

        val oldArchive = File(temp, "old.tar.xz")
        writeArchive(oldArchive, "old-bridge")
        val oldManifest = manifestJson("1.0.0", "old", oldArchive, capabilities = listOf("gateway-client"))
        assertTrue(installer(paths, oldManifest, oldArchive).installIfNeeded())
        assertEquals("1.0.0", paths.activeVersion)

        val newArchive = File(temp, "new.tar.xz")
        writeArchive(newArchive, "new-bridge")
        val newManifest = manifestJson(
            "2.0.0", "new", newArchive,
            capabilities = listOf("gateway-client", "desktop-live-settings"),
        )
        val updateInstaller = installer(paths, newManifest, newArchive)
        assertFalse(updateInstaller.selectedRuntimeCompatible())

        assertEquals(listOf("gateway-client", "desktop-live-settings"), updateInstaller.requiredCapabilities())
        assertTrue(updateInstaller.installIfNeeded())
        assertEquals("2.0.0", paths.activeVersion)
        assertTrue(updateInstaller.selectedRuntimeCompatible())
        assertEquals(
            "old-bridge",
            File(paths.versionRootfs("1.0.0"), "opt/hermes-go/bridge/bridge.cjs").readText(),
        )

        val coordinator = HermesRuntimeSwitchCoordinator(
            paths = paths,
            worker = HermesRuntimeWorker(),
            currentPhase = { HermesRuntimePhase.STOPPED },
            processAlive = { false },
            onActivated = { mapOf("runtimeVersion" to paths.activeVersion) },
            requiredCapabilities = { listOf("gateway-client", "desktop-live-settings") },
        )
        assertFailure(coordinator.selectRuntime("1.0.0"), "RUNTIME_CAPABILITY_MISSING")
        assertEquals("2.0.0", paths.activeVersion)

        writeCompleteVersion(
            paths, "compatible",
            capabilities = listOf("gateway-client", "desktop-live-settings"),
        )
        assertTrue(coordinator.selectRuntime("compatible").isSuccess)
        assertEquals("compatible", paths.activeVersion)
    }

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

    private fun assertFailure(result: Result<*>, expectedCode: String) {
        val error = result.exceptionOrNull()
        assertTrue("expected failure but got $result", error is HermesRuntimeInstaller.Failure)
        error as HermesRuntimeInstaller.Failure
        assertEquals(expectedCode, error.code)
        assertTrue(!error.message.isNullOrBlank())
    }

    private fun awaitWaiting(selector: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (selector.state != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(Thread.State.WAITING, selector.state)
    }

    private fun tempPaths(temp: File) = HermesRuntimePaths(
        base = File(temp, "base"),
        rootfs = File(temp, "base/runtime/rootfs"),
        home = File(temp, "base/home"),
        support = File(temp, "base/support"),
        tmp = File(temp, "tmp"),
        logs = File(temp, "base/logs"),
    )

    private fun writeRootfs(rootfs: File, omitted: Set<String> = emptySet()) {
        val files = mapOf(
            "opt/hermes-go/bridge/bridge.cjs" to "bridge",
            "opt/hermes-go/bin/node" to "node",
            "opt/hermes-go/bin/hermes" to "hermes",
            "opt/hermes-go/python/bin/python3.14" to "python",
        )
        files.forEach { (relative, content) ->
            if (relative in omitted) return@forEach
            File(rootfs, relative).apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }
    }

    private fun writeCompleteVersion(
        paths: HermesRuntimePaths,
        version: String,
        manifestVersion: String = version,
        omitted: Set<String> = emptySet(),
        protocol: Int? = 2,
        capabilities: List<String> = listOf("gateway-client"),
    ) {
        writeRootfs(paths.versionRootfs(version), omitted)
        paths.versionManifest(version).apply {
            parentFile?.mkdirs()
            writeText(
                JSONObject()
                    .put("runtime", "hermes-headless")
                    .put("protocolVersion", protocol)
                    .put("hostVersion", "0.2.0")
                    .put("bridgeVersion", "0.2.0")
                    .put("runtimeVersion", manifestVersion)
                    .put("abi", "arm64-v8a")
                    .put("archiveSha256", "sha-$version")
                    .put("capabilities", org.json.JSONArray().apply { capabilities.forEach(::put) })
                    .toString(2),
            )
        }
    }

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
            .put("bridgeVersion", "0.2.0")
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
