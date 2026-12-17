package io.github.djasdh.hermes_go.hermes

import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import kotlin.math.floor

/**
 * Node Bridge 发布的单个会话业务状态。
 *
 * 客户端只做版本化状态合并与展示投影：消息正文和工具进度由 Node 算好，
 * 这里不再解析流式增量事件，也不维护审批/澄清队列与计时器。
 */
internal class HermesSessionState(
    val profile: String,
    val id: String,
) {
    var epoch: Any? = null
    var storedSessionId: String? = null
    var version: Long = -1L

    private val values = LinkedHashMap<String, Any?>()
    private var messages: List<Any?> = emptyList()
    private var promptRaw: List<Map<String, Any?>> = emptyList()

    var interactions: List<HermesInteraction> = emptyList()
        private set
    var busy: Boolean = false
        private set
    var generation: Long? = null
        private set
    var turnStartedAt: Long? = null
        private set
    var toolActive: Boolean = false
        private set
    var toolPercent: Int? = null
        private set
    var latestAssistantText: String = ""
        private set
    var streaming: Boolean = false
        private set

    val rawPrompts: List<Map<String, Any?>> get() = promptRaw
    val active: Boolean get() = busy || interactions.isNotEmpty()
    val prompt: HermesInteraction? get() = interactions.firstOrNull()
    val title: String? get() = values["title"] as? String

    val failed: Boolean
        get() {
            val error = values["error"] as? String
            if (!error.isNullOrBlank()) return true
            val status = (values["status"] ?: values["phase"] ?: values["turnStatus"]) as? String
            return status in setOf("error", "failed", "failure")
        }

    val interrupted: Boolean
        get() {
            if (values["interrupted"] == true) return true
            val status = (values["status"] ?: values["turnStatus"]) as? String
            return status in setOf("interrupted", "cancelled", "canceled", "aborted")
        }

    fun reset() {
        epoch = null
        storedSessionId = null
        version = -1L
        values.clear()
        messages = emptyList()
        promptRaw = emptyList()
        interactions = emptyList()
        busy = false
        generation = null
        turnStartedAt = null
        toolActive = false
        toolPercent = null
        latestAssistantText = ""
        streaming = false
    }

    /** 用 desktop.state 的完整状态替换本地缓存；旧顶层字段全部丢弃。 */
    fun replace(state: Map<String, Any?>) {
        values.clear()
        for ((key, value) in state) {
            if (key !is String || key == "messages") continue
            values[key] = value
        }
        messages = state["messages"] as? List<*> ?: emptyList()
        refresh()
    }

    /** 顶层字段整体替换；消息按 start 保留前缀后追加 tail。 */
    fun applyPatch(
        patch: Map<String, Any?>,
        messageStart: Long? = null,
        messageTail: List<Any?>? = null,
    ) {
        val previousMessages = messages
        for ((key, value) in patch) {
            if (key !is String || key == "messages") continue
            values[key] = value
        }
        if (messageStart != null || messageTail != null) {
            val start = messageStart ?: 0L
            val prefix = previousMessages.take(
                start.coerceIn(0L, previousMessages.size.toLong()).toInt(),
            )
            messages = prefix + (messageTail ?: emptyList())
        }
        if (patch.containsKey("messages")) {
            messages = patch["messages"] as? List<*> ?: emptyList()
        }
        refresh()
    }

    private fun refresh() {
        busy = values["busy"] == true
        generation = nonNegativeLong(values["executionGeneration"])
        turnStartedAt = nonNegativeLong(values["turnStartedAt"])
        refreshTools()
        refreshPrompts()
        refreshMessages()
    }

    private fun refreshTools() {
        val raw = values["toolProgress"] as? Map<*, *>
        var active = false
        var percent: Int? = null
        if (raw != null) {
            for ((_, value) in raw) {
                val entry = value as? Map<*, *> ?: continue
                active = true
                percent = (entry["percent"] as? Number)?.toDouble()
                    ?.takeIf { it.isFinite() }
                    ?.let { Math.round(it.coerceIn(0.0, 100.0)).toInt() }
            }
        }
        toolActive = active
        toolPercent = if (active) percent else null
    }

    private fun refreshPrompts() {
        val raw = values["prompts"] as? List<*> ?: emptyList<Any?>()
        val parsed = ArrayList<Pair<HermesInteraction, Map<String, Any?>>>()
        for (item in raw) {
            val map = item as? Map<*, *> ?: continue
            val copied = LinkedHashMap<String, Any?>()
            for ((key, value) in map) if (key is String) copied[key] = value
            val interaction = HermesInteraction.fromPrompt(copied) ?: continue
            if (interaction.sessionId != id) continue
            parsed.add(interaction to copied)
        }
        val nextRaw = parsed.map { it.second }
        if (nextRaw == promptRaw) return
        promptRaw = nextRaw
        interactions = parsed.map { it.first }
    }

    private fun refreshMessages() {
        var body = ""
        var isStreaming = false
        for (item in messages.asReversed()) {
            val row = item as? Map<*, *> ?: continue
            if (row["role"] != "assistant" || row["hidden"] == true) continue
            val text = partsText(row["parts"])
            if (text.isEmpty()) continue
            body = text
            isStreaming = row["pending"] == true
            break
        }
        latestAssistantText = capText(body.trim(), BODY_MAX)
        streaming = isStreaming
    }

    private fun partsText(raw: Any?): String {
        val parts = raw as? List<*> ?: return ""
        val builder = StringBuilder()
        for (item in parts) {
            val part = item as? Map<*, *> ?: continue
            if (part["type"] != "text") continue
            val text = part["text"] as? String ?: continue
            if (text.isEmpty()) continue
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(text)
        }
        return builder.toString()
    }

    companion object {
        const val BODY_MAX = 140

        internal fun nonNegativeLong(value: Any?): Long? =
            integralLong(value)?.takeIf { it >= 0L }

        internal fun capText(value: String, limit: Int): String {
            if (value.length <= limit) return value
            return value.take(limit).dropLastWhile { it.isHighSurrogate() }
        }

        internal fun integralLong(value: Any?): Long? = when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            is Float -> integral(value.toDouble())
            is Double -> integral(value)
            else -> null
        }

        private fun integral(value: Double): Long? {
            if (!value.isFinite() || value != floor(value)) return null
            if (value < Long.MIN_VALUE.toDouble() || value > Long.MAX_VALUE.toDouble()) return null
            return value.toLong()
        }
    }
}
