package io.github.djasdh.hermes_go.runtime

import android.content.Context

/**
 * Which Hermes Gateway the Node Bridge connects to:
 *
 *   local  - the Hermes inside this app's PRoot rootfs (`hermes gateway attach`)
 *   remote - a server running Hermes with its Webapp listener enabled; the
 *            Bridge dials `<connectUrl>` directly with the official
 *            `GatewayClient` (canonical gateway protocol, token in query)
 */
data class HermesConnectionConfig(
    val mode: String = MODE_LOCAL,
    val url: String = "",
    val connectUrl: String = "",
    val token: String = "",
    val cwd: String = "",
    val profileId: String = "",
) {
    val isRemote: Boolean get() = mode == MODE_REMOTE

    /** WebSocket grant URL used by `connect {mode:"direct"}`. */
    val resolvedUrl: String get() = connectUrl.ifBlank { url }.trim()

    fun toMap(): Map<String, Any?> = mapOf(
        "mode" to mode,
        "url" to url,
        "connectUrl" to connectUrl,
        "token" to token,
        "cwd" to cwd,
        "profileId" to profileId,
    )

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, mode)
            .putString(KEY_URL, url)
            .putString(KEY_CONNECT_URL, connectUrl)
            .putString(KEY_TOKEN, token)
            .putString(KEY_CWD, cwd)
            .putString(KEY_PROFILE, profileId)
            .apply()
    }

    companion object {
        const val MODE_LOCAL = "local"
        const val MODE_REMOTE = "remote"
        private const val PREFS = "hermes_connection"
        private const val KEY_MODE = "mode"
        private const val KEY_URL = "url"
        private const val KEY_CONNECT_URL = "connect_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_CWD = "cwd"
        private const val KEY_PROFILE = "profile_id"

        fun load(context: Context): HermesConnectionConfig {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val mode = prefs.getString(KEY_MODE, null)
                ?.takeIf { it == MODE_LOCAL || it == MODE_REMOTE }
                ?: MODE_LOCAL
            return HermesConnectionConfig(
                mode = mode,
                url = prefs.getString(KEY_URL, "") ?: "",
                connectUrl = prefs.getString(KEY_CONNECT_URL, "") ?: "",
                token = prefs.getString(KEY_TOKEN, "") ?: "",
                cwd = prefs.getString(KEY_CWD, "") ?: "",
                profileId = prefs.getString(KEY_PROFILE, "") ?: "",
            )
        }

        fun fromMap(map: Map<*, *>?): HermesConnectionConfig {
            fun text(key: String): String = (map?.get(key) as? String)?.trim() ?: ""
            val mode = text("mode").let { if (it == MODE_REMOTE) MODE_REMOTE else MODE_LOCAL }
            return HermesConnectionConfig(
                mode = mode,
                url = text("url"),
                connectUrl = text("connectUrl"),
                token = text("token"),
                cwd = text("cwd"),
                profileId = text("profileId"),
            )
        }
    }
}
