package io.github.djasdh.hermes_go.runtime

import org.json.JSONObject

/**
 * Frames of the Node Bridge JSON Lines protocol. Keep this in sync with
 * `bridge/src/protocol.ts`; the native side is deliberately a thin codec and
 * does not reinterpret Hermes Gateway events.
 */
sealed interface HermesBridgeFrame {
    data class Result(override val id: String, val value: Any?) : HermesBridgeFrame
    data class Failure(
        override val id: String?,
        val code: String,
        val message: String,
        val data: Any?,
    ) : HermesBridgeFrame
    data class Event(val name: String, val data: Any?) : HermesBridgeFrame {
        override val id: String? = null
    }

    val id: String?
}

object HermesBridgeProtocol {
    fun encodeCall(id: String, method: String, params: JSONObject?): String {
        val call = JSONObject()
            .put("type", "call")
            .put("id", id)
            .put("method", method)
        if (params != null) call.put("params", params)
        return call.toString()
    }

    fun parse(line: String): HermesBridgeFrame? {
        val json = try {
            JSONObject(line)
        } catch (_: Exception) {
            return null
        }
        return when (json.optString("type")) {
            "result" -> {
                val id = json.opt("id")?.toString() ?: return null
                HermesBridgeFrame.Result(id, HermesJson.toPlain(json.opt("result")))
            }
            "error" -> {
                val error = json.optJSONObject("error") ?: return null
                HermesBridgeFrame.Failure(
                    id = json.opt("id")?.toString(),
                    code = error.optString("code", "BRIDGE_ERROR"),
                    message = error.optString("message", "Hermes bridge error"),
                    data = HermesJson.toPlain(error.opt("data")),
                )
            }
            "event" -> {
                val name = json.optString("event")
                if (name.isEmpty()) null
                else HermesBridgeFrame.Event(name, HermesJson.toPlain(json.opt("data")))
            }
            else -> null
        }
    }
}
