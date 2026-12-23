package io.github.djasdh.hermes_go.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HermesRuntimePathsTest {
    @Test
    fun selectableVersionFailureAcceptsCompleteVersionWithoutCapabilityGate() {
        val temp = Files.createTempDirectory("hermes-paths-valid").toFile()
        val paths = testPaths(temp)
        paths.ensure()
        writeVersion(paths, "v1", capabilities = emptyList())

        assertNull(paths.selectableVersionFailure("v1"))
        paths.activateVersion("v1")
        assertTrue(paths.installed)
        assertEquals("v1", paths.activeVersion)
        assertEquals(paths.versionRootfs("v1").canonicalFile, paths.selectedRootfs.canonicalFile)
    }

    @Test
    fun selectableVersionFailureRejectsInvalidAndIncompleteVersions() {
        val temp = Files.createTempDirectory("hermes-paths-invalid").toFile()
        val paths = testPaths(temp)
        paths.ensure()

        assertCode("RUNTIME_VERSION_INVALID", paths.selectableVersionFailure("../escape"))
        assertCode("RUNTIME_VERSION_INVALID", paths.selectableVersionFailure("bad/name"))
        assertCode("RUNTIME_VERSION_NOT_INSTALLED", paths.selectableVersionFailure("missing"))

        writeRootfs(paths.versionRootfs("no-manifest"))
        assertCode("RUNTIME_MANIFEST_MISSING", paths.selectableVersionFailure("no-manifest"))

        writeRootfs(paths.versionRootfs("malformed"))
        paths.versionManifest("malformed").apply {
            parentFile?.mkdirs()
            writeText("{not json")
        }
        assertCode("RUNTIME_MANIFEST_INVALID", paths.selectableVersionFailure("malformed"))

        writeVersion(paths, "mismatch", manifestVersion = "other")
        assertCode("RUNTIME_MANIFEST_MISMATCH", paths.selectableVersionFailure("mismatch"))

        for (protocol in listOf(null, 1, 3)) {
            val version = "protocol-$protocol"
            writeVersion(paths, version, protocol = protocol)
            assertCode("RUNTIME_PROTOCOL_INCOMPATIBLE", paths.selectableVersionFailure(version))
        }

        writeVersion(paths, "wrong-runtime", runtime = "other-runtime")
        assertCode("RUNTIME_MANIFEST_INCOMPATIBLE", paths.selectableVersionFailure("wrong-runtime"))

        writeVersion(paths, "wrong-abi", abi = "x86_64")
        assertCode("RUNTIME_ABI_MISMATCH", paths.selectableVersionFailure("wrong-abi"))

        writeVersion(paths, "blank-host", hostVersion = " ")
        assertCode("RUNTIME_HOST_INCOMPATIBLE", paths.selectableVersionFailure("blank-host"))

        writeVersion(paths, "mismatched-host", bridgeVersion = "9.9.9")
        assertCode("RUNTIME_HOST_INCOMPATIBLE", paths.selectableVersionFailure("mismatched-host"))

        val noRootfs = "no-rootfs"
        paths.versionManifest(noRootfs).apply {
            parentFile?.mkdirs()
            writeText(manifestJson(noRootfs))
        }
        assertCode("RUNTIME_ROOTFS_INCOMPLETE", paths.selectableVersionFailure(noRootfs))

        val requiredFiles = listOf(
            "opt/hermes-go/bridge/bridge.cjs",
            "opt/hermes-go/bin/hermes",
            "opt/hermes-go/python/bin/python3.14",
        )
        requiredFiles.forEachIndexed { index, omitted ->
            val version = "incomplete-$index"
            writeVersion(paths, version, omitted = setOf(omitted))
            assertCode("RUNTIME_ROOTFS_INCOMPLETE", paths.selectableVersionFailure(version))
        }

        val noNode = "no-node"
        writeRootfs(paths.versionRootfs(noNode), omitted = setOf("opt/hermes-go/bin/node"))
        paths.versionManifest(noNode).apply {
            parentFile?.mkdirs()
            writeText(manifestJson(noNode))
        }
        assertCode("RUNTIME_ROOTFS_INCOMPLETE", paths.selectableVersionFailure(noNode))

        val systemNode = "system-node"
        writeRootfs(
            paths.versionRootfs(systemNode),
            omitted = setOf("opt/hermes-go/bin/node"),
        )
        File(paths.versionRootfs(systemNode), "usr/bin/node").apply {
            parentFile?.mkdirs()
            writeText("node")
        }
        paths.versionManifest(systemNode).apply {
            parentFile?.mkdirs()
            writeText(manifestJson(systemNode))
        }
        assertNull(paths.selectableVersionFailure(systemNode))
    }

    @Test
    fun activateVersionSwitchesPointerAndRejectsUnsafeStatus() {
        val temp = Files.createTempDirectory("hermes-paths-activate").toFile()
        val paths = testPaths(temp)
        paths.ensure()
        writeVersion(paths, "first")
        writeVersion(paths, "second")

        assertNull(paths.activeVersion)
        assertEquals(paths.rootfs.canonicalFile, paths.selectedRootfs.canonicalFile)

        paths.activateVersion("first")
        assertEquals("first", paths.activeVersion)
        paths.activateVersion("second")
        assertEquals("second", paths.activeVersion)
        assertEquals(paths.versionRootfs("second").canonicalFile, paths.selectedRootfs.canonicalFile)

        paths.deactivateVersion()
        assertNull(paths.activeVersion)
        assertEquals(paths.rootfs.canonicalFile, paths.selectedRootfs.canonicalFile)

        assertThrows(IllegalArgumentException::class.java) {
            paths.versionDirectory("../escape")
        }
        assertThrows(IllegalArgumentException::class.java) {
            paths.activateVersion("../escape")
        }
        assertThrows(IllegalStateException::class.java) {
            paths.activateVersion("missing")
        }
    }

    @Test
    fun ensureCreatesRequiredDirectories() {
        val temp = Files.createTempDirectory("hermes-paths-ensure").toFile()
        val paths = testPaths(temp)
        paths.ensure()

        listOf(
            paths.base,
            paths.runtime,
            paths.versions,
            paths.rootfs,
            paths.home,
            File(paths.home, ".hermes"),
            File(paths.home, "workspace"),
            paths.support,
            paths.phone,
            File(paths.support, "empty"),
            File(paths.support, "shm"),
            paths.tmp,
            paths.logs,
        ).forEach { assertTrue("${it.absolutePath} should exist", it.isDirectory) }
        assertFalse(paths.installed)
    }

    private fun testPaths(temp: File) = HermesRuntimePaths(
        base = File(temp, "base"),
        rootfs = File(temp, "base/runtime/rootfs"),
        home = File(temp, "base/home"),
        support = File(temp, "base/support"),
        tmp = File(temp, "tmp"),
        logs = File(temp, "base/logs"),
    )

    private fun assertCode(expected: String, failure: HermesRuntimeInstaller.Failure?) {
        assertNotNull("expected $expected", failure)
        failure!!
        assertEquals(expected, failure.code)
        assertTrue(failure.message.orEmpty().isNotBlank())
    }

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

    private fun writeVersion(
        paths: HermesRuntimePaths,
        version: String,
        manifestVersion: String = version,
        protocol: Int? = 2,
        runtime: String = "hermes-headless",
        abi: String = "arm64-v8a",
        hostVersion: String = "0.2.0",
        bridgeVersion: String = "0.2.0",
        omitted: Set<String> = emptySet(),
        capabilities: List<String> = listOf("gateway-client"),
    ) {
        writeRootfs(paths.versionRootfs(version), omitted)
        paths.versionManifest(version).apply {
            parentFile?.mkdirs()
            writeText(
                manifestJson(
                    version = manifestVersion,
                    protocol = protocol,
                    runtime = runtime,
                    abi = abi,
                    hostVersion = hostVersion,
                    bridgeVersion = bridgeVersion,
                    capabilities = capabilities,
                ),
            )
        }
    }

    private fun manifestJson(
        version: String,
        protocol: Int? = 2,
        runtime: String = "hermes-headless",
        abi: String = "arm64-v8a",
        hostVersion: String = "0.2.0",
        bridgeVersion: String = "0.2.0",
        capabilities: List<String> = listOf("gateway-client"),
    ): String {
        val json = JSONObject()
            .put("runtime", runtime)
            .put("hostVersion", hostVersion)
            .put("bridgeVersion", bridgeVersion)
            .put("runtimeVersion", version)
            .put("abi", abi)
            .put("archiveSha256", "sha-$version")
            .put("capabilities", JSONArray().apply { capabilities.forEach(::put) })
        if (protocol != null) json.put("protocolVersion", protocol)
        return json.toString(2)
    }

    private fun assertThrows(expected: Class<out Throwable>, block: () -> Unit) {
        val error = try {
            block()
            null
        } catch (caught: Throwable) {
            caught
        }
        assertNotNull("expected ${expected.simpleName}", error)
        assertTrue(
            "expected ${expected.simpleName}, got ${error!!.javaClass.simpleName}",
            expected.isInstance(error),
        )
    }
}
