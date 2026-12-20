package io.github.djasdh.hermes_go.hermes

import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import kotlin.math.floor

internal data class ConversationPreview(val user: String?, val reply: String?)

/** 输入框会话列表中展示的一条可见消息。 */
internal data class ConversationMessage(val fromUser: Boolean, val text: String)

/**
 * Node Bridge 发布的单个会话业务状态。
 *
 * 客户端只做版本化状态合并与展示投影：消息正文、终态与工具进度都由 Node 算好，
 * 这里不再解析流式增量事件，也不维护审批/澄清队列与计时器。
 */
internal class HermesSessionState(
    val profile: String,
    val id: String,
) {
    var epoch: String? = null
    var storedSessionId: String? = null
    var version: Long = -1L

    private val values = LinkedHashMap<String, Any?>()
    private var messages: List<Any?> = emptyList()
    private var promptInput: List<Map<String, Any?>> = emptyList()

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
    var failed: Boolean = false
        private set
    var interrupted: Boolean = false
        private set

    val active: Boolean get() = busy || interactions.isNotEmpty()
    val prompt: HermesInteraction? get() = interactions.firstOrNull()
    val title: String? get() = values["title"] as? String

    // 工具调用可能早于手机任务快照到达；此时也不能短暂提升通知。
    val runningPhoneTool: Boolean get() {
        val last = messages.lastOrNull() as? Map<*, *> ?: return false
        if (last["role"] != "assistant") return false
        return (last["parts"] as? List<*>)?.any { item ->
            val part = item as? Map<*, *> ?: return@any false
            part["type"] == "tool-call" && (part["toolName"] as? String)?.startsWith("phone_") == true &&
                part["result"] == null && part["completedAt"] == null
        } == true
    }

    fun reset() {
        epoch = null
        storedSessionId = null
        version = -1L
        values.clear()
        messages = emptyList()
        promptInput = emptyList()
        interactions = emptyList()
        busy = false
        generation = null
        turnStartedAt = null
        toolActive = false
        toolPercent = null
        latestAssistantText = ""
        streaming = false
        failed = false
        interrupted = false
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
        val nextInput = parsed.map { it.second }
        if (nextInput == promptInput) return
        promptInput = nextInput
        interactions = parsed.map { it.first }
    }

    private fun refreshMessages() {
        val last = messages.lastOrNull() as? Map<*, *>
        if (last == null) {
            latestAssistantText = ""
            streaming = false
            failed = false
            interrupted = false
            return
        }
        failed = when (val error = last["error"]) {
            is String -> error.isNotBlank()
            is Boolean -> error
            else -> false
        }
        interrupted = last["interrupted"] == true && last["continued"] != true
        val visibleAssistant = last["role"] == "assistant" && last["hidden"] != true
        val body = if (visibleAssistant) partsText(last["parts"]).trim() else ""
        latestAssistantText = capText(body, BODY_MAX)
        streaming = visibleAssistant && last["pending"] == true && body.isNotEmpty()
    }

    /** 只在打开输入框时回看对话，跳过工具、隐藏消息和新一轮尚未完成的占位。 */
    fun conversationPreview(): ConversationPreview? {
        var latest: ConversationPreview? = null
        var reply: String? = null
        for (item in messages.asReversed()) {
            val message = item as? Map<*, *> ?: continue
            if (message["hidden"] == true) continue
            val role = message["role"]
            if (role != "assistant" && role != "user") continue
            val text = partsText(message["parts"]).trim().takeIf { it.isNotEmpty() }
            if (role == "user") {
                if (reply != null) return ConversationPreview(text, reply)
                if (latest == null && text != null) latest = ConversationPreview(text, null)
            } else if (text != null && reply == null) {
                if (message["pending"] != true && message["interim"] != true) reply = text
                else if (latest == null) latest = ConversationPreview(null, text)
            }
        }
        return reply?.let { ConversationPreview(null, it) } ?: latest
    }

    /**
     * 输入框会话列表：按时间顺序返回最近的可见用户/助手消息，跳过隐藏消息、工具进度、
     * 系统消息与空占位；保留 Markdown 原文交给悬浮层渲染。流式中的助手文本也会实时出现。
     */
    fun conversationMessages(limit: Int = MAX_PREVIEW_MESSAGES): List<ConversationMessage> {
        if (limit <= 0) return emptyList()
        val visible = ArrayList<ConversationMessage>()
        for (item in messages) {
            val message = item as? Map<*, *> ?: continue
            if (message["hidden"] == true) continue
            val fromUser = when (message["role"]) {
                "user" -> true
                "assistant" -> false
                else -> continue
            }
            val text = partsText(message["parts"]).trim().takeIf { it.isNotEmpty() } ?: continue
            visible.add(ConversationMessage(fromUser, text))
        }
        return if (visible.size > limit) visible.subList(visible.size - limit, visible.size).toList() else visible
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
        const val MAX_PREVIEW_MESSAGES = 20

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
