package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue

/** 卡片、扩展和回执的结构不变量；契约测试与序列 fuzz 共用。 */
internal object CardInvariants {
    const val LIVE = "hermes-go.android.live-update"
    const val PHONE = "hermes-go.phone"

    private val CARD_KEYS = setOf("title", "body", "sessionId", "silent", "kind", "actions", "extensions")
    private val LIVE_KEYS = setOf("shortText", "ongoing", "promote", "percent", "startedAt")
    private val DESKTOP_KEYS = setOf(
        "title", "body", "silent", "kind", "sessionId", "focusSessionId", "tag", "icon", "activate", "notifyId", "actions",
    )
    private val CALL_METHODS = setOf("gateway.respond", "gateway.request")

    @Suppress("UNCHECKED_CAST")
    private fun asMap(raw: Any?): Map<String, Any?>? {
        val map = raw as? Map<*, *> ?: return null
        return if (map.keys.all { it is String }) map.entries.associate { it.key as String to it.value } else null
    }

    fun actions(card: Map<String, Any?>): List<Map<String, Any?>> {
        val raw = card["actions"] as? List<*> ?: return emptyList()
        return raw.mapNotNull { asMap(it) }
    }

    fun actionIds(card: Map<String, Any?>): List<String> =
        actions(card).mapNotNull { it["id"] as? String }

    @Suppress("UNCHECKED_CAST")
    fun liveData(card: Map<String, Any?>): Map<String, Any?> {
        val extensions = card["extensions"] as? Map<*, *> ?: error("卡片缺少 extensions")
        val entry = extensions[LIVE] as? Map<*, *> ?: error("卡片缺少 $LIVE")
        assertEquals("live-update 版本必须为 1", 1, entry["version"])
        return entry["data"] as? Map<String, Any?> ?: error("live-update 缺少 data")
    }

    fun validate(card: Map<String, Any?>?, context: String = "") {
        if (card == null) return
        val prefix = if (context.isBlank()) "" else "$context: "

        assertTrue(prefix + "顶层只允许投影字段与扩展", card.keys.all { it in CARD_KEYS })

        val title = card["title"] as? String
        assertNotNull(prefix + "title 必须是字符串", title)
        assertTrue(prefix + "title 必须以 Hermes Go 开头", title!!.startsWith("Hermes Go"))
        assertFalse(prefix + "title 不应包含换行", title.contains('\n') || title.contains('\r'))

        val body = card["body"] as? String
        assertNotNull(prefix + "body 必须是字符串", body)
        assertTrue(prefix + "body 长度不能超过 140 UTF-16 单元: ${body!!.length}", body.length <= 140)
        assertFalse(
            prefix + "body 截断后不能留下孤立高代理项",
            body.isNotEmpty() && Character.isHighSurrogate(body.last()),
        )

        val sessionId = card["sessionId"] as? String
        assertNotNull(prefix + "sessionId 必须是字符串", sessionId)
        assertTrue(prefix + "sessionId 不能为空", sessionId!!.isNotBlank())
        assertTrue(prefix + "sessionId 长度不能超过 512", sessionId.length <= 512)

        assertEquals(prefix + "silent 必须为 true", true, card["silent"])
        val kind = card["kind"] as? String
        assertTrue(prefix + "kind 必须是 Desktop 已知类型: $kind", "kind" !in card || kind in setOf("approval", "input", "turnDone", "turnError"))

        val rawActions = card["actions"] as? List<*>
        assertNotNull(prefix + "actions 必须是数组", rawActions)
        assertTrue(prefix + "actions 最多 3 个", rawActions!!.size <= 3)
        val ids = mutableSetOf<String>()
        for (raw in rawActions) {
            val action = asMap(raw)
            assertNotNull(prefix + "每个 action 必须是对象", action)
            assertTrue(prefix + "action 只允许 id/text", action!!.keys.all { it == "id" || it == "text" })
            val id = action["id"] as? String
            val text = action["text"] as? String
            assertTrue(prefix + "action id 必须非空", id != null && id.isNotBlank())
            assertTrue(prefix + "action text 必须非空", text != null && text.isNotBlank())
            assertTrue(prefix + "action id 不能重复: $id", ids.add(id!!))
        }

        val extensions = card["extensions"] as? Map<*, *>
        assertNotNull(prefix + "extensions 必须是对象", extensions)
        assertTrue(prefix + "只允许已知扩展命名空间", extensions!!.keys.all { it == LIVE || it == PHONE })

        val live = liveData(card)
        assertTrue(prefix + "live-update 字段必须是已知键", live.keys.all { it in LIVE_KEYS })
        val shortText = live["shortText"] as? String
        assertTrue(prefix + "shortText 必须非空", shortText != null && shortText.isNotBlank())
        assertTrue(prefix + "ongoing 必须是布尔", live["ongoing"] is Boolean)
        assertTrue(prefix + "promote 必须是布尔", live["promote"] is Boolean)
        val startedAt = live["startedAt"]
        assertTrue(prefix + "startedAt 必须是非负长整数", startedAt is Long && startedAt >= 0L)
        live["percent"]?.let { percent ->
            assertTrue(prefix + "percent 必须是整数: $percent", percent is Int)
            val value = percent as Int
            assertTrue(prefix + "percent 必须在 0..100: $value", value in 0..100)
        }
        if (kind == "approval" || kind == "input") {
            assertFalse(prefix + "待处理请求不应显示进度百分比", live.containsKey("percent"))
        }

        extensions[PHONE]?.let { raw ->
            val entry = raw as? Map<*, *> ?: error(prefix + "phone 扩展必须是对象")
            assertEquals(prefix + "phone 扩展版本", 1, entry["version"])
            val data = entry["data"] as? Map<*, *> ?: error(prefix + "phone 扩展缺少 data")
            val taskId = data["taskId"] as? Number
            assertTrue(prefix + "phone taskId 必须为正整数", taskId != null && taskId.toLong() > 0L)
            assertEquals(prefix + "phone 任务必须属于卡片会话", sessionId, data["sessionId"])
            assertTrue(prefix + "phone 数据键必须是字符串", data.keys.all { it is String })
        }

        val desktop = HermesExtensions().desktop(card)
        val expectedDesktop = LinkedHashMap<String, Any?>()
        for ((key, value) in card) if (key in DESKTOP_KEYS) expectedDesktop[key] = value
        assertEquals(prefix + "Desktop 投影必须只保留标准字段", expectedDesktop, desktop)
        assertTrue(prefix + "Desktop 投影不得携带 extensions", "extensions" !in desktop)

        // 卡片不得携带可执行参数或原始事件载荷。
        for (forbidden in listOf("params", "payload", "requestId", "request_id", "prompt_id", "command", "method", "nonce")) {
            assertFalse(prefix + "卡片顶层不得泄露 $forbidden", forbidden in card)
        }
    }

    fun validateCallShape(call: Pair<String, Map<String, Any?>>, context: String = "") {
        val (method, params) = call
        val prefix = if (context.isBlank()) "" else "$context: "
        assertTrue(prefix + "未知 bridge.call 方法: $method", method in CALL_METHODS)
        assertTrue(prefix + "回执参数必须只包含可序列化值", jsonSafe(params))

        when (method) {
            "gateway.respond" -> {
                assertEquals(prefix + "gateway.respond 参数键", setOf("requestId", "result"), params.keys)
                assertNonBlankString(params["requestId"], prefix + "requestId")
                val result = asMap(params["result"])
                assertNotNull(prefix + "gateway.respond 必须带 result 对象", result)
                assertEquals(prefix + "result 只允许标准结果键", 1, result!!.size)
                if ("choice" in result) {
                    assertTrue(prefix + "result.choice 必须是字符串", result["choice"] is String)
                } else {
                    assertEquals(prefix + "只允许 choice 或 answers", setOf("answers"), result.keys)
                    val answers = asMap(result["answers"])
                    assertNotNull(prefix + "answers 必须是对象", answers)
                    assertTrue(prefix + "answers 值必须是字符串", answers!!.isNotEmpty() && answers.values.all { it is String })
                    assertTrue(prefix + "answers qid 必须非空", answers.keys.all { it.isNotBlank() })
                }
            }
            "gateway.request" -> {
                assertEquals(prefix + "gateway.request 参数键", setOf("method", "params"), params.keys)
                val inner = asMap(params["params"])
                assertNotNull(prefix + "gateway.request 需要 params", inner)
                when (val innerMethod = params["method"]) {
                    "session.interrupt" -> {
                        assertEquals(prefix + "interrupt 参数键", setOf("session_id", "execution_generation"), inner!!.keys)
                        assertNonBlankString(inner["session_id"], prefix + "session_id")
                        assertTrue(prefix + "interrupt generation 必须是整数", inner["execution_generation"] is Number)
                    }
                    "approval.respond" -> {
                        assertEquals(
                            prefix + "approval.respond 参数键",
                            setOf("session_id", "execution_generation", "prompt_id", "choice"),
                            inner!!.keys,
                        )
                        assertNonBlankString(inner["session_id"], prefix + "session_id")
                        assertNonBlankString(inner["prompt_id"], prefix + "prompt_id")
                        assertTrue(prefix + "execution_generation 必须是整数", inner["execution_generation"] is Number)
                        assertTrue(prefix + "choice 必须是字符串", inner["choice"] is String)
                    }
                    "clarify.respond" -> {
                        assertEquals(
                            prefix + "clarify.respond 参数键",
                            setOf("session_id", "execution_generation", "prompt_id", "answer"),
                            inner!!.keys,
                        )
                        assertNonBlankString(inner["session_id"], prefix + "session_id")
                        assertNonBlankString(inner["prompt_id"], prefix + "prompt_id")
                        assertTrue(prefix + "execution_generation 必须是整数", inner["execution_generation"] is Number)
                        assertTrue(prefix + "answer 必须是字符串", inner["answer"] is String)
                    }
                    else -> assertTrue(prefix + "未知 gateway.request method: $innerMethod", false)
                }
            }
        }
    }

    private fun assertNonBlankString(raw: Any?, label: String) {
        assertTrue("$label 必须是非空字符串", raw is String && raw.isNotBlank())
    }

    fun jsonSafe(raw: Any?, depth: Int = 0): Boolean {
        if (depth > 16) return false
        return when (raw) {
            null, is String, is Boolean, is Int, is Long, is Short, is Byte -> true
            is Double -> raw.isFinite()
            is Float -> raw.isFinite()
            is Map<*, *> -> raw.all { (key, value) -> key is String && jsonSafe(value, depth + 1) }
            is Iterable<*> -> raw.all { jsonSafe(it, depth + 1) }
            is Array<*> -> raw.all { jsonSafe(it, depth + 1) }
            else -> false
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun stableString(raw: Any?): String = when (raw) {
        null -> "null"
        is String -> "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        is Map<*, *> -> raw.entries.sortedBy { it.key.toString() }
            .joinToString(",", "{", "}") { stableString(it.key.toString()) + ":" + stableString(it.value) }
        is Iterable<*> -> raw.joinToString(",", "[", "]") { stableString(it) }
        is Array<*> -> raw.joinToString(",", "[", "]") { stableString(it) }
        else -> raw.toString()
    }
}
