package io.github.djasdh.hermes_go.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class HermesConnectionStoreTest {
    private class FakePrefs(initial: Map<String, String> = emptyMap()) : HermesConnectionPrefs {
        val values = LinkedHashMap<String, String>(initial)
        var failWrites = false
        var writes = 0

        override fun getString(key: String): String? = values[key]

        override fun write(values: Map<String, String?>): Boolean {
            writes++
            if (failWrites) return false
            for ((key, value) in values) {
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
            return true
        }
    }

    private class FakeCodec : HermesCookieCodec {
        var nextIv = 1
        val deleteCalls = AtomicInteger()
        var failEncrypt = false
        var failDecrypt = false

        override fun encrypt(plaintext: String): HermesEncryptedCookie {
            if (failEncrypt) throw IllegalStateException("keystore unavailable")
            val iv = "iv-${nextIv++}"
            val xored = plaintext.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return HermesEncryptedCookie(iv, Base64.getEncoder().encodeToString(xored))
        }

        override fun decrypt(iv: String, ciphertext: String): String {
            if (failDecrypt || !iv.startsWith("iv-")) throw IllegalStateException("bad key")
            val bytes = Base64.getDecoder().decode(ciphertext)
            return String(bytes.map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
        }

        override fun deleteKey() {
            deleteCalls.incrementAndGet()
        }
    }

    private fun validRemote(
        cookie: String = "hermes_session=secret-cookie; theme=dark",
        username: String = "alice",
    ) = HermesConnectionConfig(
        mode = HermesConnectionConfig.MODE_REMOTE,
        url = "https://server.example/hermes",
        connectUrl = "wss://server.example/hermes/api/ws",
        username = username,
        cookie = cookie,
        cwd = "/workspace",
        profileId = "work",
    )

    @Test
    fun encryptsCookieAndNeverPersistsPlaintext() {
        val prefs = FakePrefs()
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        val saved = store.save(validRemote()).getOrThrow()
        assertEquals("remote", saved.mode)
        assertTrue(saved.hasSession)
        assertTrue(prefs.values.containsKey("cookie_iv"))
        assertTrue(prefs.values.containsKey("cookie_ciphertext"))
        assertFalse(prefs.values.containsKey("token"))
        assertFalse(prefs.values.values.any { it.contains("secret-cookie") })
        assertFalse(prefs.values.values.any { it.contains("theme=dark") })
        assertEquals("wss://server.example/hermes/api/ws", prefs.values["connect_url"])
        assertEquals("alice", prefs.values["username"])

        val loaded = store.load()
        assertEquals(validRemote(), loaded)
        assertTrue(loaded.hasSession)
        assertEquals(0, codec.deleteCalls.get())
        assertFalse(loaded.toMap().toString().contains("secret-cookie"))
    }

    @Test
    fun replacesLegacyTokenConfigWithRedactedTargetRequiringLogin() {
        val prefs = FakePrefs(
            mapOf(
                "mode" to "remote",
                "url" to "https://user:pass@server.example/prefix?token=old-token",
                "connect_url" to "wss://user:pass@server.example/prefix/api/ws?token=old-token",
                "token" to "old-token",
                "username" to "alice",
                "cwd" to "/workspace",
                "profile_id" to "work",
            ),
        )
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)

        val loaded = store.load()
        assertEquals("remote", loaded.mode)
        assertEquals("https://server.example/prefix", loaded.url)
        assertEquals("wss://server.example/prefix/api/ws", loaded.connectUrl)
        assertEquals("alice", loaded.username)
        assertEquals("", loaded.cookie)
        assertFalse(loaded.hasSession)
        assertFalse(loaded.toMap().containsKey("cookie"))
        assertFalse(loaded.toMap().containsKey("token"))

        assertNull(prefs.values["token"])
        assertFalse(prefs.values.values.any { it.contains("old-token") })
        assertFalse(prefs.values.values.any { it.contains("pass") })
        assertEquals("https://server.example/prefix", prefs.values["url"])
        assertEquals("wss://server.example/prefix/api/ws", prefs.values["connect_url"])
        assertTrue(codec.deleteCalls.get() >= 1)
    }

    @Test
    fun legacyConfigWithoutConnectUrlDerivesQueryFreeTarget() {
        val prefs = FakePrefs(
            mapOf(
                "mode" to "remote",
                "url" to "http://192.168.1.10:9120?token=old",
                "token" to "old",
            ),
        )
        val store = HermesConnectionStore(prefs, FakeCodec())
        val loaded = store.load()
        assertEquals("remote", loaded.mode)
        assertEquals("http://192.168.1.10:9120", loaded.url)
        assertEquals("ws://192.168.1.10:9120/api/ws", loaded.connectUrl)
        assertFalse(loaded.hasSession)
        assertEquals("ws://192.168.1.10:9120/api/ws", prefs.values["connect_url"])
        assertNull(prefs.values["token"])
    }

    @Test
    fun invalidOldConfigFallsBackToLocalAndClearsCredentials() {
        val prefs = FakePrefs(
            mapOf(
                "mode" to "remote",
                "url" to "https://server.example",
                "connect_url" to "wss://other.example/api/ws",
                "username" to "alice",
                "cookie_iv" to "iv-old",
                "cookie_ciphertext" to "Y2lwaGVy",
                "token" to "old-token",
                "cwd" to "/remote",
                "profile_id" to "work",
            ),
        )
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        val loaded = store.load()
        assertEquals(HermesConnectionConfig(mode = HermesConnectionConfig.MODE_LOCAL), loaded)
        assertFalse(loaded.hasSession)
        assertEquals("local", prefs.values["mode"])
        assertEquals("", prefs.values["url"])
        assertEquals("", prefs.values["connect_url"])
        assertEquals("", prefs.values["username"])
        assertNull(prefs.values["cookie_iv"])
        assertNull(prefs.values["cookie_ciphertext"])
        assertNull(prefs.values["token"])
        assertTrue(codec.deleteCalls.get() >= 1)
    }

    @Test
    fun corruptEncryptedCookieBecomesLoggedOutRemoteWithoutKey() {
        val prefs = FakePrefs(
            mapOf(
                "mode" to "remote",
                "url" to "https://server.example",
                "connect_url" to "wss://server.example/api/ws",
                "username" to "alice",
                "cookie_iv" to "iv-1",
                "cookie_ciphertext" to "not-base64-and-not-valid",
            ),
        )
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        val loaded = store.load()
        assertEquals("remote", loaded.mode)
        assertEquals("alice", loaded.username)
        assertEquals("", loaded.cookie)
        assertFalse(loaded.hasSession)
        assertNull(prefs.values["cookie_iv"])
        assertNull(prefs.values["cookie_ciphertext"])
        assertTrue(codec.deleteCalls.get() >= 1)
    }

    @Test
    fun saveFailureLeavesPreviousStateUntouched() {
        val prefs = FakePrefs()
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        store.save(validRemote()).getOrThrow()
        val before = LinkedHashMap(prefs.values)

        prefs.failWrites = true
        val result = store.save(
            validRemote(cookie = "hermes_session=new-cookie").copy(username = "bob"),
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is HermesConnectionSaveException)
        assertEquals(before, prefs.values)
        // A failed commit must not delete the key that still protects the old session.
        assertEquals(0, codec.deleteCalls.get())
        assertEquals(validRemote(cookie = "hermes_session=secret-cookie; theme=dark"), store.load())
    }

    @Test
    fun encryptionFailureDoesNotWriteOrDeleteExistingSecret() {
        val prefs = FakePrefs()
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        store.save(validRemote()).getOrThrow()
        val before = LinkedHashMap(prefs.values)

        codec.failEncrypt = true
        val result = store.save(validRemote(cookie = "hermes_session=other"))
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as HermesConnectionSaveException
        assertEquals("CONFIG_SAVE_FAILED", error.code)
        assertEquals(before, prefs.values)
        assertEquals(0, codec.deleteCalls.get())
    }

    @Test
    fun switchingToLocalClearsCookieUsernameAndStoredCiphertext() {
        val prefs = FakePrefs(mapOf("token" to "legacy"))
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        store.save(validRemote()).getOrThrow()
        assertTrue(prefs.values.containsKey("cookie_ciphertext"))

        val local = HermesConnectionConfig(
            mode = HermesConnectionConfig.MODE_LOCAL,
            url = "https://server.example?token=legacy",
            connectUrl = "wss://server.example/api/ws?token=legacy",
            username = "alice",
            cookie = "hermes_session=should-be-cleared",
            cwd = "/root/workspace",
            profileId = "default",
        )
        val saved = store.save(local).getOrThrow()
        assertEquals("local", saved.mode)
        assertEquals("", saved.username)
        assertEquals("", saved.cookie)
        assertFalse(saved.hasSession)
        assertEquals("https://server.example", saved.url)
        assertEquals("wss://server.example/api/ws", saved.connectUrl)
        assertNull(prefs.values["cookie_iv"])
        assertNull(prefs.values["cookie_ciphertext"])
        assertNull(prefs.values["token"])
        assertFalse(prefs.values.values.any { it.contains("should-be-cleared") })
        assertTrue(codec.deleteCalls.get() >= 1)

        val loaded = store.load()
        assertEquals(saved, loaded)
        assertFalse(loaded.hasSession)
        assertEquals("", prefs.values["username"])
    }

    @Test
    fun invalidSaveDoesNotTouchPersistedRemoteSession() {
        val prefs = FakePrefs()
        val codec = FakeCodec()
        val store = HermesConnectionStore(prefs, codec)
        store.save(validRemote()).getOrThrow()
        val before = LinkedHashMap(prefs.values)
        val writesBefore = prefs.writes

        val invalid = validRemote().copy(connectUrl = "wss://other.example/api/ws")
        val result = store.save(invalid)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is HermesConnectionConfigException)
        assertEquals(before, prefs.values)
        assertEquals(writesBefore, prefs.writes)
        assertEquals(0, codec.deleteCalls.get())
    }

    @Test
    fun bridgeConnectParamsCarryCookieOnlyForValidatedRemoteSession() {
        val remote = validRemote()
        val built = HermesBridgeConnectRequestBuilder.build(remote).getOrThrow()
        assertEquals("remote", built.label)
        val params = built.params
        assertEquals("direct", params.getString("mode"))
        assertEquals("wss://server.example/hermes/api/ws", params.getString("url"))
        assertEquals("hermes_session=secret-cookie; theme=dark", params.getString("cookie"))
        assertEquals("alice", params.getString("username"))
        assertEquals("work", params.getString("profileId"))
        assertEquals("hermes-go-bridge", params.getString("instanceId"))
        assertEquals(30_000, params.getInt("timeoutMs"))
        assertFalse(params.has("token"))
        assertFalse(params.toString().contains("password"))

        val noProfile = HermesBridgeConnectRequestBuilder.build(
            remote.copy(profileId = ""),
        ).getOrThrow()
        assertEquals("default", noProfile.params.getString("profileId"))

        val loggedOut = HermesBridgeConnectRequestBuilder.build(remote.copy(cookie = ""))
        assertTrue(loggedOut.isFailure)
        assertTrue(loggedOut.exceptionOrNull() is HermesConnectionConfigException)

        val mismatched = HermesBridgeConnectRequestBuilder.build(
            remote.copy(connectUrl = "wss://other.example/hermes/api/ws"),
        )
        assertTrue(mismatched.isFailure)

        val credentialUrl = HermesBridgeConnectRequestBuilder.build(
            remote.copy(url = "https://user:pass@server.example/hermes"),
        )
        assertTrue(credentialUrl.isFailure)

        val local = HermesBridgeConnectRequestBuilder.build(
            HermesConnectionConfig(
                mode = HermesConnectionConfig.MODE_LOCAL,
                username = "ignored",
                cookie = "ignored-secret",
                profileId = "work",
            ),
        ).getOrThrow()
        assertEquals("local", local.label)
        assertEquals("local", local.params.getString("mode"))
        assertEquals("work", local.params.getString("profile"))
        assertFalse(local.params.has("cookie"))
        assertFalse(local.params.has("username"))
        assertFalse(local.params.has("token"))
        assertFalse(local.params.toString().contains("ignored-secret"))
    }

    @Test
    fun cookieControlCharactersAreRejectedBeforePersistOrConnect() {
        val store = HermesConnectionStore(FakePrefs(), FakeCodec())
        val result = store.save(validRemote(cookie = "session=abc\nInjected: 1"))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is HermesConnectionConfigException)

        val built = HermesBridgeConnectRequestBuilder.build(validRemote(cookie = "session=abc\r\nInjected: 1"))
        assertTrue(built.isFailure)
    }
}
