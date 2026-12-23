package io.github.djasdh.hermes_go.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesConnectionConfigTest {
    @Test
    fun remoteTargetMatchesCanonicalFlutterAddresses() {
        val valid = listOf(
            Pair("http://192.168.1.10:9120", "ws://192.168.1.10:9120/api/ws"),
            Pair("https://hermes.example.com", "wss://hermes.example.com/api/ws"),
            Pair("https://example.com/hermes/", "wss://example.com/hermes/api/ws"),
            Pair("https://example.com/hermes", "wss://example.com/hermes/api/ws"),
            Pair("wss://example.com/api/ws", "wss://example.com/api/ws"),
            Pair("wss://example.com/api/ws/", "wss://example.com/api/ws"),
            Pair("192.168.1.10:9120", "ws://192.168.1.10:9120/api/ws"),
            Pair("[::1]:9120", "ws://[::1]:9120/api/ws"),
            Pair("https://example.com:443", "wss://example.com/api/ws"),
            Pair("http://example.com:80", "ws://example.com/api/ws"),
        )
        valid.forEach { (url, connect) ->
            assertNull("$url -> $connect", HermesConnectionTarget.validate(url, connect))
            assertEquals(connect, HermesConnectionTarget.deriveConnectUrl(url))
        }
    }

    @Test
    fun rejectsCredentialsQueriesMismatchedAndNonWebSocketTargets() {
        val invalid = listOf(
            "" to "ws://host/api/ws",
            "https://host" to "",
            "https://user:pass@host" to "wss://host/api/ws",
            "https://host?token=secret" to "wss://host/api/ws",
            "https://host" to "wss://host/api/ws?token=secret",
            "wss://user@host/api/ws" to "wss://host/api/ws",
            "ftp://host" to "wss://host/api/ws",
            "host:99999" to "ws://host/api/ws",
            "https://host:9120" to "ws://host:9120/api/ws",
            "https://host/prefix" to "wss://host/api/ws",
            "https://host" to "wss://other/api/ws",
            "https://host" to "wss://host:8443/api/ws",
            "https://host" to "https://host/api/ws",
            "https://host" to "wss://host/ws",
            "https://host" to "wss://host/api/ws#frag",
            "https://host/path with space" to "wss://host/path%20with%20space/api/ws",
            "https://host" to "wss://host/api/ws/extra",
        )
        invalid.forEach { (url, connect) ->
            assertNotNull("expected rejection: $url -> $connect", HermesConnectionTarget.validate(url, connect))
        }
    }

    @Test
    fun sanitizesLegacyUrlsRemovingTokensUserInfoQueryAndFragment() {
        assertEquals("http://host:9120", HermesConnectionTarget.sanitizeLegacyUrl("http://host:9120?token=old"))
        assertEquals(
            "https://host/prefix",
            HermesConnectionTarget.sanitizeLegacyUrl("https://user:pass@host/prefix?token=old&x=1#frag"),
        )
        assertEquals(
            "ws://host/api/ws",
            HermesConnectionTarget.sanitizeLegacyUrl("ws://host/api/ws?token=old"),
        )
        assertEquals("host:9120", HermesConnectionTarget.sanitizeLegacyUrl("host:9120?token=old"))
        assertEquals(
            "ws://host:9120/api/ws",
            HermesConnectionTarget.deriveConnectUrl("http://host:9120?token=old"),
        )
    }

    @Test
    fun publicMapExposesSessionFlagButNeverCookieOrToken() {
        val remote = HermesConnectionConfig(
            mode = HermesConnectionConfig.MODE_REMOTE,
            url = "https://server.example/prefix",
            connectUrl = "wss://server.example/prefix/api/ws",
            username = "alice",
            cookie = "hermes_session=top-secret; other=1",
            cwd = "/workspace",
            profileId = "work",
        )
        val map = remote.toMap()
        assertEquals("remote", map["mode"])
        assertEquals("alice", map["username"])
        assertEquals(true, map["hasSession"])
        assertEquals("wss://server.example/prefix/api/ws", map["connectUrl"])
        assertFalse(map.containsKey("cookie"))
        assertFalse(map.containsKey("token"))
        assertFalse(map.values.any { it is String && it.contains("top-secret") })
        assertTrue(remote.hasSession)

        val localWithStaleSecret = HermesConnectionConfig(
            mode = HermesConnectionConfig.MODE_LOCAL,
            cookie = "stale-secret",
            username = "alice",
        )
        assertFalse(localWithStaleSecret.hasSession)
        assertFalse(localWithStaleSecret.toMap().values.any { it is String && it.contains("stale-secret") })

        val directUnsafe = HermesConnectionConfig(
            mode = HermesConnectionConfig.MODE_REMOTE,
            url = "https://user:pass@host?token=leak",
            connectUrl = "wss://host/api/ws?token=leak",
            cookie = "session=secret",
        )
        val safeMap = directUnsafe.toMap()
        assertEquals("https://host", safeMap["url"])
        assertEquals("wss://host/api/ws", safeMap["connectUrl"])
        assertFalse(safeMap.toString().contains("leak"))
    }

    @Test
    fun fromMapValidatesRemoteAndIgnoresPasswordAndTokenFields() {
        val parsed = HermesConnectionConfig.fromMap(
            mapOf(
                "mode" to "remote",
                "url" to "https://server.example/hermes",
                "connectUrl" to "wss://server.example/hermes/api/ws",
                "username" to " alice ",
                "password" to "must-not-be-used",
                "token" to "legacy-token",
                "cookie" to " session=abc; theme=dark ",
                "cwd" to "/repo",
                "profileId" to "work",
            ),
        )
        assertEquals("remote", parsed.mode)
        assertEquals("alice", parsed.username)
        assertEquals("session=abc; theme=dark", parsed.cookie)
        assertTrue(parsed.hasSession)
        assertFalse(parsed.toMap().toString().contains("must-not-be-used"))
        assertFalse(parsed.toMap().toString().contains("legacy-token"))
        assertFalse(parsed.toMap().toString().contains("session=abc"))

        val remoteNoSession = runCatching {
            HermesConnectionConfig.fromMap(
                mapOf(
                    "mode" to "remote",
                    "url" to "https://server.example",
                    "connectUrl" to "wss://server.example/api/ws",
                ),
            )
        }
        assertTrue(remoteNoSession.isFailure)
        val unknownMode = runCatching {
            HermesConnectionConfig.fromMap(mapOf("mode" to "bogus"))
        }
        assertTrue(unknownMode.isFailure)

        val local = HermesConnectionConfig.fromMap(
            mapOf(
                "mode" to "local",
                "url" to "http://server?token=old",
                "connectUrl" to "ws://server/api/ws?token=old",
                "username" to "alice",
                "cookie" to "stale=secret",
                "cwd" to "/root/workspace",
            ),
        )
        assertEquals("local", local.mode)
        assertEquals("", local.username)
        assertEquals("", local.cookie)
        assertEquals("http://server", local.url)
        assertEquals("ws://server/api/ws", local.connectUrl)
        assertFalse(local.hasSession)
    }

    @Test
    fun fromMapRejectsInvalidTargetsAndCookies() {
        val badTargets = listOf(
            mapOf(
                "mode" to "remote",
                "url" to "https://other.example",
                "connectUrl" to "wss://server.example/api/ws",
                "cookie" to "session=abc",
            ),
            mapOf(
                "mode" to "remote",
                "url" to "https://user:pass@server.example",
                "connectUrl" to "wss://server.example/api/ws",
                "cookie" to "session=abc",
            ),
            mapOf(
                "mode" to "remote",
                "url" to "https://server.example",
                "connectUrl" to "wss://server.example/api/ws?token=abc",
                "cookie" to "session=abc",
            ),
            mapOf(
                "mode" to "remote",
                "url" to "https://server.example",
                "connectUrl" to "",
                "cookie" to "session=abc",
            ),
        )
        badTargets.forEach { map ->
            val failed = runCatching { HermesConnectionConfig.fromMap(map) }
            assertTrue("expected rejection: $map", failed.isFailure)
        }
        val newlineCookie = runCatching {
            HermesConnectionConfig.fromMap(
                mapOf(
                    "mode" to "remote",
                    "url" to "https://server.example",
                    "connectUrl" to "wss://server.example/api/ws",
                    "cookie" to "session=abc\r\nInjected: 1",
                ),
            )
        }
        assertTrue(newlineCookie.isFailure)
    }
}
