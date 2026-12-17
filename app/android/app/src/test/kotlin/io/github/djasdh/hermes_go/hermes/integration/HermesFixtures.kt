package io.github.djasdh.hermes_go.hermes.integration

import org.json.JSONArray
import org.json.JSONObject

/** 只从 classpath 读取固定 JSON 样本；不访问网络、本机 Hermes 或密钥。 */
internal object HermesFixtures {
    data class NamedFrame(val name: String, val frame: Map<String, Any?>)
    data class DesktopCase(
        val name: String,
        val valid: Boolean,
        val input: Map<String, Any?>,
        val expected: Map<String, Any?>,
    )

    private fun text(path: String): String {
        val stream = HermesFixtures::class.java.getResourceAsStream("/hermes/$path")
            ?: error("缺少固定样本 /hermes/$path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun objectAt(path: String): JSONObject = JSONObject(text(path))

    fun value(raw: Any?): Any? = when (raw) {
        null, JSONObject.NULL -> null
        is JSONObject -> LinkedHashMap<String, Any?>().also { out ->
            val keys = raw.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = value(raw.opt(key))
            }
        }
        is JSONArray -> ArrayList<Any?>(raw.length()).also { out ->
            for (index in 0 until raw.length()) out.add(value(raw.opt(index)))
        }
        is Int, is Long, is Double, is Float, is Boolean, is String -> raw
        is Number -> raw
        else -> raw.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun map(raw: Any?): Map<String, Any?> = (value(raw) as? Map<String, Any?>) ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    fun list(raw: Any?): List<Any?> = (value(raw) as? List<Any?>) ?: emptyList()

    fun events(): List<NamedFrame> {
        val list = objectAt("gateway_events.json").getJSONArray("events")
        return (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            NamedFrame(item.getString("name"), map(item.getJSONObject("frame")))
        }
    }

    fun event(name: String): Map<String, Any?> =
        events().firstOrNull { it.name == name }?.frame ?: error("缺失事件样本 $name")

    fun serverRequests(): List<NamedFrame> {
        val list = objectAt("gateway_server_requests.json").getJSONArray("requests")
        return (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            NamedFrame(item.getString("name"), map(item.getJSONObject("frame")))
        }
    }

    fun serverRequest(name: String): Map<String, Any?> =
        serverRequests().firstOrNull { it.name == name }?.frame ?: error("缺失服务端请求样本 $name")

    fun desktopCases(): List<DesktopCase> {
        val list = objectAt("desktop_notifications.json").getJSONArray("cases")
        return (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            DesktopCase(
                name = item.getString("name"),
                valid = item.getBoolean("valid"),
                input = map(item.getJSONObject("input")),
                expected = if (item.has("expected")) map(item.getJSONObject("expected")) else emptyMap(),
            )
        }
    }

    fun phoneSnapshots(): List<NamedFrame> {
        val list = objectAt("phone_status.json").getJSONArray("snapshots")
        return (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            NamedFrame(item.getString("name"), map(item.getJSONObject("status")))
        }
    }

    fun phoneSnapshot(name: String): Map<String, Any?> =
        phoneSnapshots().firstOrNull { it.name == name }?.frame ?: error("缺失手机状态样本 $name")
}
