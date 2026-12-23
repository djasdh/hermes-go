package io.github.djasdh.hermes_go.runtime

import org.json.JSONArray
import org.json.JSONObject

internal data class HermesBridgeConnectRequest(
    val label: String,
    val params: JSONObject,
)

/**
 * Builds the JSON arguments for the Bridge `connect` call from a validated
 * configuration. Remote calls use only the query-free `connectUrl` and pass
 * the decrypted Cookie header in memory; no token or userinfo URL is accepted.
 */
internal object HermesBridgeConnectRequestBuilder {
    fun build(config: HermesConnectionConfig): Result<HermesBridgeConnectRequest> {
        if (!config.isRemote) {
            val params = JSONObject()
                .put("mode", "local")
                .put("timeoutMs", 120_000)
                .put("startupTimeoutMs", 120_000)
            val profile = try {
                normalizeConnectionText(
                    config.profileId,
                    HermesConnectionConfig.MAX_PROFILE_LENGTH,
                    "profileId",
                )
            } catch (error: Exception) {
                return Result.failure(error)
            }
            if (profile.isNotEmpty()) params.put("profile", profile)
            return Result.success(HermesBridgeConnectRequest("local", params))
        }

        val url = config.url.trim()
        val connectUrl = config.connectUrl.trim()
        val targetError = HermesConnectionTarget.validate(url, connectUrl)
        if (targetError != null) {
            return Result.failure(HermesConnectionConfigException(targetError))
        }
        val cookie = try {
            normalizeCookieValue(config.cookie)
        } catch (error: Exception) {
            return Result.failure(error)
        }
        if (cookie.isEmpty()) {
            return Result.failure(HermesConnectionConfigException("Remote login required"))
        }
        val username = try {
            normalizeUsername(config.username)
        } catch (error: Exception) {
            return Result.failure(error)
        }
        val profileId = try {
            normalizeConnectionText(
                config.profileId,
                HermesConnectionConfig.MAX_PROFILE_LENGTH,
                "profileId",
            ).ifBlank { "default" }
        } catch (error: Exception) {
            return Result.failure(error)
        }
        val params = JSONObject()
            .put("mode", "direct")
            .put("url", connectUrl)
            .put("cookie", cookie)
            .put("username", username)
            .put("protocols", JSONArray())
            .put("profileId", profileId)
            .put("instanceId", "hermes-go-bridge")
            .put("timeoutMs", 30_000)
        return Result.success(HermesBridgeConnectRequest("remote", params))
    }
}
