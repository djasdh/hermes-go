package io.github.djasdh.hermes_go.runtime

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class HermesEncryptedCookie(val iv: String, val ciphertext: String)

internal interface HermesCookieCodec {
    fun encrypt(plaintext: String): HermesEncryptedCookie
    fun decrypt(iv: String, ciphertext: String): String
    fun deleteKey()
}

internal interface HermesConnectionPrefs {
    fun getString(key: String): String?
    /** Writes/removes all keys in one synchronous transaction. Returns false on commit failure. */
    fun write(values: Map<String, String?>): Boolean
}

/**
 * Persistence and legacy migration for [HermesConnectionConfig].
 *
 * The cookie is encrypted with an Android Keystore AES-GCM key before it
 * reaches SharedPreferences; only the IV and ciphertext are stored. Legacy
 * plaintext `token` values and token-bearing URLs are scrubbed and never
 * converted into a session, so old configs require a fresh login.
 */
internal class HermesConnectionStore(
    private val prefs: HermesConnectionPrefs,
    private val codec: HermesCookieCodec,
) {
    fun load(): HermesConnectionConfig {
        val raw = try {
            readRaw()
        } catch (_: Exception) {
            return HermesConnectionConfig()
        }
        val mode = if (raw.mode == HermesConnectionConfig.MODE_REMOTE) {
            HermesConnectionConfig.MODE_REMOTE
        } else {
            HermesConnectionConfig.MODE_LOCAL
        }
        val cleanUrl = HermesConnectionTarget.sanitizeLegacyUrl(raw.url)
        val cleanConnectRaw = HermesConnectionTarget.sanitizeLegacyUrl(raw.connectUrl)
        val cleanUsername = try {
            normalizeUsername(raw.username)
        } catch (_: Exception) {
            ""
        }
        val cleanCwd = try {
            normalizeConnectionText(raw.cwd, HermesConnectionConfig.MAX_TEXT_LENGTH, "cwd")
        } catch (_: Exception) {
            ""
        }
        val cleanProfile = try {
            normalizeConnectionText(raw.profileId, HermesConnectionConfig.MAX_PROFILE_LENGTH, "profileId")
        } catch (_: Exception) {
            ""
        }

        var finalConfig: HermesConnectionConfig
        var encryptedForWrite: Pair<String, String>? = null
        var clearKey = false

        if (mode == HermesConnectionConfig.MODE_REMOTE) {
            val connectUrl = cleanConnectRaw.ifBlank {
                HermesConnectionTarget.deriveConnectUrl(cleanUrl).orEmpty()
            }
            val targetError = HermesConnectionTarget.validate(cleanUrl, connectUrl)
            if (targetError != null) {
                // Invalid remote target: fall back to local and erase old secrets.
                finalConfig = HermesConnectionConfig()
                clearKey = true
            } else {
                var cookie = ""
                if (raw.cookieIv != null || raw.cookieCipher != null) {
                    val iv = raw.cookieIv?.trim()
                    val cipher = raw.cookieCipher?.trim()
                    val decrypted = if (!iv.isNullOrEmpty() && !cipher.isNullOrEmpty()) {
                        try {
                            codec.decrypt(iv, cipher)
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }
                    if (decrypted != null) {
                        val safe = try {
                            normalizeCookieValue(decrypted)
                        } catch (_: Exception) {
                            null
                        }
                        if (safe != null && safe.isNotEmpty()) {
                            cookie = safe
                            encryptedForWrite = iv!! to cipher!!
                        } else {
                            clearKey = true
                        }
                    } else {
                        clearKey = true
                    }
                } else if (raw.legacyToken != null || raw.legacyCookie != null) {
                    // Old token/plain-cookie configs require a fresh login.
                    clearKey = true
                }
                finalConfig = HermesConnectionConfig(
                    mode = HermesConnectionConfig.MODE_REMOTE,
                    url = cleanUrl,
                    connectUrl = connectUrl,
                    username = cleanUsername,
                    cookie = cookie,
                    cwd = cleanCwd,
                    profileId = cleanProfile,
                )
            }
        } else {
            finalConfig = HermesConnectionConfig(
                mode = HermesConnectionConfig.MODE_LOCAL,
                url = cleanUrl,
                connectUrl = cleanConnectRaw,
                username = "",
                cookie = "",
                cwd = cleanCwd,
                profileId = cleanProfile,
            )
            if (raw.cookieIv != null || raw.cookieCipher != null || raw.legacyToken != null || raw.legacyCookie != null) {
                clearKey = true
            }
        }

        val desiredIv = if (finalConfig.isRemote && finalConfig.cookie.isNotEmpty()) encryptedForWrite?.first else null
        val desiredCipher = if (finalConfig.isRemote && finalConfig.cookie.isNotEmpty()) encryptedForWrite?.second else null
        val hadAnyStored = raw.mode != null || raw.url.isNotEmpty() || raw.connectUrl.isNotEmpty() ||
            raw.username.isNotEmpty() || raw.cwd.isNotEmpty() || raw.profileId.isNotEmpty() ||
            raw.cookieIv != null || raw.cookieCipher != null ||
            raw.legacyToken != null || raw.legacyCookie != null
        val needsRepair = hadAnyStored && (
            (raw.mode ?: HermesConnectionConfig.MODE_LOCAL) != finalConfig.mode ||
                raw.url.trim() != finalConfig.url ||
                raw.connectUrl.trim() != finalConfig.connectUrl ||
                raw.username.trim() != finalConfig.username ||
                raw.cwd.trim() != finalConfig.cwd ||
                raw.profileId.trim() != finalConfig.profileId ||
                raw.cookieIv != desiredIv ||
                raw.cookieCipher != desiredCipher ||
                raw.legacyToken != null ||
                raw.legacyCookie != null
            )
        if (needsRepair) {
            // Best effort repair: the in-memory result is already safe if commit fails.
            writeState(finalConfig, desiredIv, desiredCipher)
        }
        if (clearKey && desiredIv == null) {
            try {
                codec.deleteKey()
            } catch (_: Exception) {
                // Best effort: ciphertext was already removed or was unreadable.
            }
        }
        return finalConfig
    }

    fun save(next: HermesConnectionConfig): Result<HermesConnectionConfig> {
        val normalized = try {
            normalizeForSave(next)
        } catch (error: HermesConnectionConfigException) {
            return Result.failure(error)
        } catch (error: Exception) {
            return Result.failure(HermesConnectionConfigException("Invalid connection configuration", error))
        }
        val encrypted = if (normalized.isRemote && normalized.cookie.isNotEmpty()) {
            try {
                val secret = codec.encrypt(normalized.cookie)
                if (secret.iv.isBlank() || secret.ciphertext.isBlank()) {
                    throw IllegalStateException("Empty encrypted session")
                }
                secret
            } catch (error: Exception) {
                return Result.failure(
                    HermesConnectionSaveException(
                        "CONFIG_SAVE_FAILED",
                        "Could not protect session credentials",
                        error,
                    ),
                )
            }
        } else {
            null
        }
        if (!writeState(normalized, encrypted?.iv, encrypted?.ciphertext)) {
            return Result.failure(
                HermesConnectionSaveException(
                    "CONFIG_SAVE_FAILED",
                    "Could not persist connection configuration",
                ),
            )
        }
        if (!normalized.isRemote || normalized.cookie.isEmpty()) {
            try {
                codec.deleteKey()
            } catch (_: Exception) {
                // The ciphertext is gone; an orphaned key no longer protects a session.
            }
        }
        return Result.success(normalized)
    }

    private fun normalizeForSave(next: HermesConnectionConfig): HermesConnectionConfig {
        val mode = if (next.mode == HermesConnectionConfig.MODE_REMOTE) {
            HermesConnectionConfig.MODE_REMOTE
        } else {
            HermesConnectionConfig.MODE_LOCAL
        }
        val cwd = normalizeConnectionText(next.cwd, HermesConnectionConfig.MAX_TEXT_LENGTH, "cwd")
        val profileId = normalizeConnectionText(
            next.profileId,
            HermesConnectionConfig.MAX_PROFILE_LENGTH,
            "profileId",
        )
        val url = next.url.trim()
        val connectUrl = next.connectUrl.trim()
        if (mode == HermesConnectionConfig.MODE_REMOTE) {
            val error = HermesConnectionTarget.validate(url, connectUrl)
            if (error != null) throw HermesConnectionConfigException(error)
            val cookie = normalizeCookieValue(next.cookie)
            if (cookie.isEmpty()) {
                throw HermesConnectionConfigException("Remote session cookie is required")
            }
            return HermesConnectionConfig(
                mode = HermesConnectionConfig.MODE_REMOTE,
                url = url,
                connectUrl = connectUrl,
                username = normalizeUsername(next.username),
                cookie = cookie,
                cwd = cwd,
                profileId = profileId,
            )
        }
        // Switching back to local clears credentials and scrubs legacy tokens from URLs.
        return HermesConnectionConfig(
            mode = HermesConnectionConfig.MODE_LOCAL,
            url = HermesConnectionTarget.sanitizeLegacyUrl(url),
            connectUrl = HermesConnectionTarget.sanitizeLegacyUrl(connectUrl),
            username = "",
            cookie = "",
            cwd = cwd,
            profileId = profileId,
        )
    }

    private fun writeState(
        config: HermesConnectionConfig,
        encryptedIv: String?,
        encryptedCiphertext: String?,
    ): Boolean {
        val values: Map<String, String?> = linkedMapOf(
            KEY_MODE to config.mode,
            KEY_URL to config.url,
            KEY_CONNECT_URL to config.connectUrl,
            KEY_USERNAME to config.username,
            KEY_CWD to config.cwd,
            KEY_PROFILE to config.profileId,
            KEY_COOKIE_IV to encryptedIv,
            KEY_COOKIE_CIPHER to encryptedCiphertext,
            // Scrub legacy credential shapes on every write.
            KEY_LEGACY_TOKEN to null,
            KEY_LEGACY_COOKIE to null,
        )
        return try {
            prefs.write(values)
        } catch (_: Exception) {
            false
        }
    }

    private fun readRaw(): Raw = Raw(
        mode = prefs.getString(KEY_MODE),
        url = prefs.getString(KEY_URL).orEmpty(),
        connectUrl = prefs.getString(KEY_CONNECT_URL).orEmpty(),
        username = prefs.getString(KEY_USERNAME).orEmpty(),
        cookieIv = prefs.getString(KEY_COOKIE_IV),
        cookieCipher = prefs.getString(KEY_COOKIE_CIPHER),
        cwd = prefs.getString(KEY_CWD).orEmpty(),
        profileId = prefs.getString(KEY_PROFILE).orEmpty(),
        legacyToken = prefs.getString(KEY_LEGACY_TOKEN),
        legacyCookie = prefs.getString(KEY_LEGACY_COOKIE),
    )

    private data class Raw(
        val mode: String?,
        val url: String,
        val connectUrl: String,
        val username: String,
        val cookieIv: String?,
        val cookieCipher: String?,
        val cwd: String,
        val profileId: String,
        val legacyToken: String?,
        val legacyCookie: String?,
    )

    companion object {
        const val PREFS_NAME = "hermes_connection"
        const val KEY_MODE = "mode"
        const val KEY_URL = "url"
        const val KEY_CONNECT_URL = "connect_url"
        const val KEY_USERNAME = "username"
        const val KEY_CWD = "cwd"
        const val KEY_PROFILE = "profile_id"
        const val KEY_COOKIE_IV = "cookie_iv"
        const val KEY_COOKIE_CIPHER = "cookie_ciphertext"
        const val KEY_LEGACY_TOKEN = "token"
        const val KEY_LEGACY_COOKIE = "cookie"

        fun from(context: Context): HermesConnectionStore {
            val app = context.applicationContext
            return HermesConnectionStore(
                prefs = SharedPreferencesConnectionPrefs(app),
                codec = AndroidKeystoreCookieCodec(),
            )
        }
    }
}

private class SharedPreferencesConnectionPrefs(context: Context) : HermesConnectionPrefs {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(HermesConnectionStore.PREFS_NAME, Context.MODE_PRIVATE)

    override fun getString(key: String): String? =
        try {
            prefs.getString(key, null)
        } catch (_: Exception) {
            null
        }

    override fun write(values: Map<String, String?>): Boolean {
        val editor = prefs.edit()
        for ((key, value) in values) {
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        return editor.commit()
    }
}

/**
 * AES-256-GCM key kept in the Android Keystore (non-exportable). The Keystore
 * generates a fresh random IV for every encryption; only the IV and ciphertext
 * are persisted in SharedPreferences.
 */
private class AndroidKeystoreCookieCodec : HermesCookieCodec {
    override fun encrypt(plaintext: String): HermesEncryptedCookie = synchronized(LOCK) {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("AES-GCM IV is unavailable")
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        HermesEncryptedCookie(encode(iv), encode(ciphertext))
    }

    override fun decrypt(iv: String, ciphertext: String): String = synchronized(LOCK) {
        val ivBytes = decode(iv)
        val ciphertextBytes = decode(ciphertext)
        if (ivBytes.isEmpty() || ciphertextBytes.isEmpty()) {
            throw IllegalArgumentException("Empty encrypted session")
        }
        val keyStore = keyStore()
        val key = keyStore.getKey(ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("Session key is missing")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, ivBytes))
        String(cipher.doFinal(ciphertextBytes), Charsets.UTF_8)
    }

    override fun deleteKey() {
        synchronized(LOCK) {
            try {
                val keyStore = keyStore()
                if (keyStore.containsAlias(ALIAS)) keyStore.deleteEntry(ALIAS)
            } catch (_: Exception) {
                // Best effort deletion.
            }
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = keyStore()
        val existing = try {
            keyStore.getKey(ALIAS, null) as? SecretKey
        } catch (_: Exception) {
            null
        }
        if (existing != null) return existing
        if (keyStore.containsAlias(ALIAS)) {
            try {
                keyStore.deleteEntry(ALIAS)
            } catch (_: Exception) {
                // Let generation report the real provider error below.
            }
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }

    private fun encode(value: ByteArray): String = Base64.getEncoder().encodeToString(value)
    private fun decode(value: String): ByteArray = Base64.getDecoder().decode(value)

    companion object {
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val ALIAS = "hermes_connection_cookie_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val TAG_BITS = 128
        private val LOCK = Any()
    }
}
