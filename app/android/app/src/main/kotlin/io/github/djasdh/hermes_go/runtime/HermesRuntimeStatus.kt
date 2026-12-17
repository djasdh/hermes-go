package io.github.djasdh.hermes_go.runtime

import org.json.JSONObject

enum class HermesRuntimePhase(val wire: String) {
    NOT_INSTALLED("notInstalled"),
    INSTALLING("installing"),
    STARTING("starting"),
    RUNNING("running"),
    STOPPING("stopping"),
    STOPPED("stopped"),
    ERROR("error"),
}

/**
 * Process phase plus the last gateway connection state reported by the Node
 * Bridge. `phase` describes the local runtime; `connection` describes the
 * Gateway socket inside it.
 */
data class HermesRuntimeStatus(
    val phase: HermesRuntimePhase = HermesRuntimePhase.NOT_INSTALLED,
    val bridgeReady: Boolean = false,
    val connection: String? = null,
    val canonical: Boolean? = null,
    val profileId: String? = null,
    val instanceId: String? = null,
    val epoch: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val installProgress: Int? = null,
    val runtimeVersion: String? = null,
    val runtimeHostVersion: String? = null,
    val runtimeCapabilities: List<String> = emptyList(),
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "phase" to phase.wire,
        "bridgeReady" to bridgeReady,
        "connection" to connection,
        "canonical" to canonical,
        "profileId" to profileId,
        "instanceId" to instanceId,
        "epoch" to epoch.takeIf { connection == "connected" },
        "error" to error,
        "errorCode" to errorCode,
        "installProgress" to installProgress,
        "runtimeVersion" to runtimeVersion,
        "runtimeHostVersion" to runtimeHostVersion,
        "runtimeCapabilities" to runtimeCapabilities,
    )

    /** Fold one bridge event into this status. Pure so it can be unit-tested. */
    fun reduce(event: HermesBridgeFrame.Event): HermesRuntimeStatus {
        if (event.name !in setOf("bridge.ready", "connection.state")) return this
        val data: Map<*, *>? = when (val value = event.data) {
            is JSONObject -> HermesJson.toPlain(value) as? Map<*, *>
            is Map<*, *> -> value
            else -> null
        }
        return when (event.name) {
            "bridge.ready" -> copy(
                phase = if (phase == HermesRuntimePhase.RUNNING) phase else HermesRuntimePhase.STARTING,
                bridgeReady = true,
                error = null,
                errorCode = null,
            )
            "connection.state" -> {
                val state = (data?.get("state") as? String)?.takeIf { it.isNotEmpty() }
                val message = (data?.get("message") as? String)?.takeIf { it.isNotEmpty() }
                copy(
                    phase = if (state == "connected") HermesRuntimePhase.RUNNING else phase,
                    connection = state ?: connection,
                    epoch = when (state) {
                        "connected" -> data["epoch"] as? String
                        null -> epoch
                        else -> null
                    },
                    canonical = data?.get("canonical") as? Boolean ?: canonical,
                    profileId = (data?.get("profileId") as? String)?.takeIf { it.isNotEmpty() } ?: profileId,
                    instanceId = (data?.get("instanceId") as? String)?.takeIf { it.isNotEmpty() } ?: instanceId,
                    error = when (state) {
                        "connected" -> null
                        "error" -> message ?: error
                        else -> error
                    },
                    errorCode = if (state == "connected") null else errorCode,
                )
            }
            else -> this
        }
    }
}
