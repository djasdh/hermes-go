package io.github.djasdh.hermes_go.runtime

import android.content.Context

/**
 * Which Hermes Gateway the Node Bridge connects to:
 *
 *   local  - the Hermes inside this app's PRoot rootfs (`hermes gateway attach`)
 *   remote - a server running Hermes Webapp. Flutter logs in with username and
 *            password and hands the resulting Cookie header to Android; the
 *            password never crosses the platform channel. Android protects
 *            [cookie] with an Android Keystore AES-GCM key and passes the
 *            plaintext only to the Bridge's `connect` command in memory.
 *
 * Public snapshots never contain [cookie]: Flutter only receives [hasSession].
 */
data class HermesConnectionConfig(
    val mode: String = MODE_LOCAL,
    val url: String = "",
    val connectUrl: String = "",
    val username: String = "",
    val cookie: String = "",
    val cwd: String = "",
    val profileId: String = "",
) {
    val isRemote: Boolean get() = mode == MODE_REMOTE

    /** Whether a remote session cookie is present in memory; never exposes its value. */
    val hasSession: Boolean get() = isRemote && cookie.isNotBlank()

    /** Canonical query-free WebSocket URL used by `connect {mode:"direct"}`. */
    val resolvedUrl: String get() = connectUrl.trim()

    /** Safe snapshot for Flutter. Cookie/token/ciphertext are never included. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "mode" to mode,
        "url" to HermesConnectionTarget.sanitizeLegacyUrl(url),
        "connectUrl" to HermesConnectionTarget.sanitizeLegacyUrl(connectUrl),
        "username" to username,
        "hasSession" to hasSession,
        "cwd" to cwd,
        "profileId" to profileId,
    )

    /** Persists this target and its encrypted session cookie. Throws on failure. */
    fun save(context: Context) {
        HermesConnectionStore.from(context).save(this).getOrThrow()
    }

    companion object {
        const val MODE_LOCAL = "local"
        const val MODE_REMOTE = "remote"
        internal const val MAX_COOKIE_LENGTH = 16 * 1024
        internal const val MAX_USERNAME_LENGTH = 512
        internal const val MAX_TEXT_LENGTH = 4096
        internal const val MAX_PROFILE_LENGTH = 256

        /** Loads persisted configuration, sanitizing legacy token configs. Never throws. */
        fun load(context: Context): HermesConnectionConfig =
            HermesConnectionStore.from(context).load()

        /**
         * Parses Flutter's `setConnectionConfig` payload. Credentials in URLs,
         * token-bearing query strings and mismatched connect targets are refused.
         * Old fields such as `token` or `password` are ignored and never stored.
         */
        fun fromMap(map: Map<*, *>?): HermesConnectionConfig {
            fun text(key: String): String = (map?.get(key) as? String)?.trim() ?: ""
            val rawMode = text("mode").lowercase()
            if (rawMode.isNotEmpty() && rawMode != MODE_LOCAL && rawMode != MODE_REMOTE) {
                throw HermesConnectionConfigException("Unsupported connection mode")
            }
            val mode = if (rawMode == MODE_REMOTE) MODE_REMOTE else MODE_LOCAL
            val cwd = normalizeConnectionText(text("cwd"), MAX_TEXT_LENGTH, "cwd")
            val profileId = normalizeConnectionText(text("profileId"), MAX_PROFILE_LENGTH, "profileId")
            val urlRaw = text("url")
            val connectRaw = text("connectUrl")
            if (mode == MODE_REMOTE) {
                val username = normalizeUsername(map?.get("username") as? String ?: "")
                val cookie = normalizeCookieValue(map?.get("cookie") as? String ?: "")
                if (cookie.isEmpty()) {
                    throw HermesConnectionConfigException("Remote session cookie is required")
                }
                val error = HermesConnectionTarget.validate(urlRaw, connectRaw)
                if (error != null) throw HermesConnectionConfigException(error)
                return HermesConnectionConfig(
                    mode = MODE_REMOTE,
                    url = urlRaw,
                    connectUrl = connectRaw,
                    username = username,
                    cookie = cookie,
                    cwd = cwd,
                    profileId = profileId,
                )
            }
            // Local mode never retains remote credentials or token-bearing URLs.
            return HermesConnectionConfig(
                mode = MODE_LOCAL,
                url = HermesConnectionTarget.sanitizeLegacyUrl(urlRaw),
                connectUrl = HermesConnectionTarget.sanitizeLegacyUrl(connectRaw),
                username = "",
                cookie = "",
                cwd = cwd,
                profileId = profileId,
            )
        }
    }
}

open class HermesConnectionConfigException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

class HermesConnectionSaveException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun normalizeCookieValue(raw: String): String {
    if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
        throw HermesConnectionConfigException("Cookie contains invalid control characters")
    }
    val trimmed = raw.trim()
    if (trimmed.length > HermesConnectionConfig.MAX_COOKIE_LENGTH) {
        throw HermesConnectionConfigException("Cookie is too long")
    }
    return trimmed
}

internal fun normalizeUsername(raw: String): String {
    if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
        throw HermesConnectionConfigException("Username contains invalid control characters")
    }
    val trimmed = raw.trim()
    if (trimmed.length > HermesConnectionConfig.MAX_USERNAME_LENGTH) {
        throw HermesConnectionConfigException("Username is too long")
    }
    return trimmed
}

internal fun normalizeConnectionText(raw: String, maxLength: Int, name: String): String {
    if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
        throw HermesConnectionConfigException("$name contains invalid control characters")
    }
    val trimmed = raw.trim()
    if (trimmed.length > maxLength) {
        throw HermesConnectionConfigException("$name is too long")
    }
    return trimmed
}
