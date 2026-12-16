package io.github.djasdh.hermes_go.phone

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneBridgeConfigTest {
    @Test fun writesOwnerOnlyConfigAtomicallyAndDeletesOnlyOwnCopy() {
        val root = Files.createTempDirectory("hermes-phone-config-test").toFile()
        try {
            val config = File(root, "private/bridge.json")
            PhoneBridgeConfig.writeAtomic(config, "hermes-go.phone.abc", "tok-1")
            assertTrue(config.isFile)
            val text = config.readText(Charsets.UTF_8)
            val parsed = Json.parse(text) as Map<*, *>
            assertEquals(setOf("v", "abstract", "token"), parsed.keys)
            assertEquals(1L, parsed["v"])
            assertEquals("hermes-go.phone.abc", parsed["abstract"])
            assertEquals("tok-1", parsed["token"])
            assertEquals(listOf("bridge.json"), config.parentFile!!.list()!!.toList())

            val permissions = Files.getPosixFilePermissions(config.toPath())
            assertFalse(PosixFilePermission.GROUP_READ in permissions)
            assertFalse(PosixFilePermission.GROUP_WRITE in permissions)
            assertFalse(PosixFilePermission.OTHERS_READ in permissions)
            assertFalse(PosixFilePermission.OTHERS_WRITE in permissions)

            // 新端点原子覆盖后，旧端点 close 不能删掉新配置。
            PhoneBridgeConfig.writeAtomic(config, "hermes-go.phone.def", "tok-2")
            assertFalse(PhoneBridgeConfig.deleteIfOwned(config, "hermes-go.phone.abc", "tok-1"))
            assertTrue(config.isFile)
            val next = Json.parse(config.readText(Charsets.UTF_8)) as Map<*, *>
            assertEquals("tok-2", next["token"])

            assertTrue(PhoneBridgeConfig.deleteIfOwned(config, "hermes-go.phone.def", "tok-2"))
            assertFalse(config.exists())
            assertFalse(PhoneBridgeConfig.deleteIfOwned(config, "hermes-go.phone.def", "tok-2"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun refusesInvalidInputs() {
        val root = Files.createTempDirectory("hermes-phone-config-invalid").toFile()
        try {
            val config = File(root, "bridge.json")
            try {
                PhoneBridgeConfig.writeAtomic(config, "a\u0000b", "token")
                throw AssertionError("NUL abstract name must be refused")
            } catch (_: IllegalArgumentException) {
            }
            try {
                PhoneBridgeConfig.writeAtomic(config, "name", "")
                throw AssertionError("empty token must be refused")
            } catch (_: IllegalArgumentException) {
            }
            assertFalse(config.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
