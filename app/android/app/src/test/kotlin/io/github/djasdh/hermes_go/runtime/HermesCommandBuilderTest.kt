package io.github.djasdh.hermes_go.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HermesCommandBuilderTest {
    @Test
    fun prootCommandBindsPersistentHomeAndRunsBridge() {
        val temp = Files.createTempDirectory("hermes-command").toFile()
        val native = File(temp, "native").apply { mkdirs() }
        File(native, "libproot.so").writeText("proot")
        File(native, "libproot-loader.so").writeText("loader")

        val rootfs = File(temp, "rootfs").apply { mkdirs() }
        File(rootfs, "opt/hermes-go/bin").mkdirs()
        File(rootfs, "opt/hermes-go/bridge").mkdirs()
        File(rootfs, "opt/hermes-go/bin/node").writeText("node")
        File(rootfs, "opt/hermes-go/bin/hermes").writeText("hermes")
        File(rootfs, "opt/hermes-go/bridge/bridge.cjs").writeText("bridge")
        File(rootfs, "opt/hermes-go/python/bin").mkdirs()
        File(rootfs, "opt/hermes-go/python/bin/python3.14").writeText("python")

        val paths = HermesRuntimePaths(
            base = temp,
            rootfs = rootfs,
            home = File(temp, "home").apply { mkdirs() },
            support = File(temp, "support").apply { mkdirs() },
            tmp = File(temp, "tmp").apply { mkdirs() },
            logs = File(temp, "logs").apply { mkdirs() },
        )
        assertTrue(paths.installed)

        val command = HermesCommandBuilder(native.absolutePath, sdkInt = 34).build(paths)
        assertTrue(command.argv.contains("--rootfs=${rootfs.absolutePath}"))
        assertTrue(command.argv.contains("${paths.home.absolutePath}:/root"))
        assertTrue(command.argv.contains("${paths.tmp.absolutePath}:/tmp"))
        assertTrue(command.argv.contains("/opt/hermes-go/bin/node"))
        assertTrue(command.argv.contains("/opt/hermes-go/bridge/bridge.cjs"))
        assertTrue(command.argv.contains("HERMES_HOME=/root/.hermes"))
        assertTrue(command.argv.contains("${paths.phone.absolutePath}:/opt/hermes-go/phone"))
        assertEquals(listOf(
            "/opt/hermes-go/python/bin/python3.14", "/opt/hermes-go/phone/hermes-phone.zip",
            paths.guestNode, HermesRuntimePaths.GUEST_BRIDGE,
        ), command.argv.takeLast(4))
        assertTrue(command.argv.single { it.startsWith("PYTHONPATH=") }.endsWith(":/opt/hermes-go/phone/hermes-phone.zip"))
        assertEquals(File(native, "libproot-loader.so").absolutePath, command.environment["PROOT_LOADER"])
        assertEquals(paths.home, command.workingDirectory)
    }
}
