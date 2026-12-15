package io.github.djasdh.hermes_go.runtime

import org.json.JSONArray
import org.json.JSONObject

/** Conversion between the bridge's JSON values and Flutter's StandardMessageCodec values. */
object HermesJson {
    fun toJson(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray -> value
        is Map<*, *> -> fromMap(value)
        is Iterable<*> -> JSONArray().also { array -> value.forEach { array.put(toJson(it)) } }
        else -> value
    }

    fun fromMap(value: Map<*, *>): JSONObject {
        val json = JSONObject()
        for ((key, entry) in value) {
            if (key is String) json.put(key, toJson(entry))
        }
        return json
    }

    fun toPlain(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> buildMap {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, toPlain(value.opt(key)))
            }
        }
        is JSONArray -> buildList {
            for (index in 0 until value.length()) add(toPlain(value.opt(index)))
        }
        is Map<*, *> -> value.entries.associate { (key, entry) -> key.toString() to toPlain(entry) }
        is Iterable<*> -> value.map { toPlain(it) }
        else -> value
    }
}
