package io.github.djasdh.hermes_go.hermes.activity

/** 单会话的展示投影。只保存通知摘要，流式游标按完整 UTF-16 长度推进。 */
internal class HermesActivity {
    var running = false
        private set
    var phase = "idle"
        private set
    var generation: Long? = null
        private set
    var authorityEpoch: Long? = null
        private set
    var replayEpoch: String? = null
        private set
    var sequence = -1L
        private set
    private var session: String? = null
    private var ended = false
    private val retired = linkedSetOf<Any>()
    private var beforePause: String? = null
    private data class Tool(val name: String, var percent: Int? = null)
    private val tools = linkedMapOf<String, Tool>()
    val toolName get() = tools.values.lastOrNull()?.name
    val percent get() = tools.values.lastOrNull()?.percent
    private var turn: String? = null
    private var segment = -1L
    private var end = 0L
    private var sealed = false
    private var preview = ""
    val body get() = preview.trim().dropLastWhile { it.isHighSurrogate() }

    fun reset() {
        session = null
        replayEpoch = null
        sequence = -1
        generation = null
        authorityEpoch = null
        retired.clear()
        begin(null)
        phase = "idle"
        running = false
    }

    private fun begin(id: String?) {
        running = true
        ended = false
        phase = "thinking"
        preview = ""
        turn = id
        segment = -1
        end = 0
        sealed = false
        beforePause = null
        tools.clear()
    }

    private fun finish(status: String) {
        running = false
        ended = true
        phase = status
        tools.clear()
        beforePause = null
    }

    private fun retire(value: Any?) {
        if (value != null) retired.add(value)
        if (retired.size > 64) retired.remove(retired.first())
    }

    /** 只有生命周期事件可切换既有执行者，回放序号和执行代数属于不同作用域。 */
    fun accept(event: Map<String, Any?>): Boolean {
        val type = (event["type"] as? String)?.takeIf { it.isNotBlank() } ?: return false
        val sid = event["session_id"]
        if (sid != null && (sid !is String || session != null && session != sid)) return false
        val p = event["payload"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val replay = (event["replay_epoch"] as? String)?.takeIf { it.isNotBlank() }
        val seq = number(event["seq"])
        if (replay != null && replay in retired || (replay == null || replay == replayEpoch) && seq != null && seq <= sequence) return false
        val epoch = number(event["authority_epoch"] ?: p["authority_epoch"])
        val gen = number(event["execution_generation"] ?: p["execution_generation"])
        val start = type == "message.start" || type == "session.info"
        val lifecycle = start || type == "message.complete" || type == "message.error"
        if (lifecycle && "authority_epoch" in event && event["admission_id"] is String &&
            (epoch == null || number(event["execution_generation"]) == null)) return false
        if (epoch != null && (epoch in retired || epoch != authorityEpoch && authorityEpoch != null && !start)) return false
        val newOwner = epoch != null && authorityEpoch != null && epoch != authorityEpoch
        if (authorityEpoch != null && lifecycle && (epoch == null || gen == null) &&
            !(type == "session.info" && p["running"] == false && gen != null)) return false
        if (!newOwner && gen != null && generation != null) {
            if (gen < generation!! || (gen > generation!! && !lifecycle)) return false
            if (gen == generation && ended && (type == "message.start" || p["running"] == true || !lifecycle)) return false
        }
        if (newOwner || gen != null && gen != generation && generation != null) begin(null)
        if (newOwner) retire(authorityEpoch)
        if (epoch != null && gen != null) authorityEpoch = epoch
        if (gen != null) generation = gen
        if (replay != null && replay != replayEpoch) {
            retire(replayEpoch)
            replayEpoch = replay
            sequence = -1
        }
        if (seq != null) sequence = seq
        if (sid is String) session = sid
        when (type) {
            "message.start" -> {
                val id = p["turn_id"] as? String
                if (!running || id == null || id != turn) begin(id)
            }
            "session.info" -> when (p["running"]) {
                true -> if (!running) begin(null)
                false -> if (running) finish("completed")
            }
            "message.complete" -> {
                text(p["text"]).ifBlank { text(p["rendered"]) }.takeIf { it.isNotBlank() }?.let { preview = it.trim().take(BODY_MAX) }
                finish(when (p["status"]) {
                    "error" -> "failed"
                    "interrupted" -> if (p["paused"] == true) "paused" else "interrupted"
                    else -> if (p["error"] is String && p["status"] == null) "failed" else "completed"
                })
            }
            "error", "message.error" -> finish("failed")
            else -> if (!ended) output(type, p)
        }
        return true
    }

    private fun output(type: String, p: Map<*, *>) {
        when (type) {
            "message.delta", "message.interim" -> stream(p, type == "message.interim")
            "tool.start", "tool.progress", "tool.complete" -> {
                val id = p["tool_id"] as? String ?: return
                val name = p["name"] as? String ?: "tool"
                when (type) {
                    "tool.start" -> if (tools.size < 128) tools[id] = Tool(name)
                    "tool.complete" -> tools.remove(id) ?: return
                    else -> {
                        if (tools.isEmpty()) tools[id] = Tool(name)
                        val tool = tools[id] ?: return
                        val total = (p["total"] as? Number)?.toDouble() ?: 0.0
                        val value = (p["percent"] as? Number)?.toDouble() ?: if (total > 0.0)
                            (p["progress"] as? Number)?.toDouble()?.let { 100.0 * it / total } else null
                        tool.percent = value?.takeIf { it.isFinite() }?.let { Math.round(it.coerceIn(0.0, 100.0)).toInt() }
                    }
                }
                running = true
                phase = if (tools.isEmpty()) "thinking" else "tool"
            }
            "approval.request", "clarify.request" -> {
                if (phase != "paused") beforePause = phase
                phase = "paused"
                running = true
            }
            "approval.settled", "clarify.settled" -> resumePrompt()
        }
    }

    fun resumePrompt() {
        if (phase == "paused" && running) phase = beforePause?.takeUnless { it == "idle" } ?: "thinking"
        beforePause = null
    }

    private fun stream(p: Map<*, *>, interim: Boolean) {
        val id = p["turn_id"] as? String
        if (id != null && turn != null && id != turn) return
        if (id != null) turn = id
        val part = number(p["segment"])
        if (part != null && part < segment) return
        if (part != null && part > segment) {
            sealed = segment >= 0
            segment = part
            end = 0
        }
        val raw = p["text"] as? String
        if (raw == null) {
            if ("text" in p) sealed = true
            return
        }
        if (interim) {
            if (p["already_streamed"] != true || preview.isEmpty()) append(raw, true)
            sealed = true
            if (part != null && part < Long.MAX_VALUE) segment = part + 1
            end = 0
        } else {
            val offset = number(p["offset"]) ?: end
            val skip = (end - offset).coerceIn(0L, raw.length.toLong()).toInt()
            if (skip == raw.length) return
            end = offset.coerceAtMost(Long.MAX_VALUE - raw.length) + raw.length
            append(raw.substring(skip), sealed)
            sealed = false
        }
        running = true
        phase = if (tools.isEmpty()) "streaming" else "tool"
    }

    private fun append(value: String, separate: Boolean) {
        if (preview.length >= BODY_MAX) return
        val separator = if (separate && preview.isNotEmpty()) "\n\n" else ""
        preview = (preview + separator + value.take(BODY_MAX)).trimStart().take(BODY_MAX)
    }

    fun restore(snapshot: Map<String, Any?>): Boolean {
        val epoch = number(snapshot["authority_epoch"])
        val replay = snapshot["replay_epoch"] as? String
        val seq = number(snapshot["last_sequence"]) ?: -1L
        val gen = number(snapshot["execution_generation"])
        if (epoch != null && epoch in retired || replay != null && replay in retired || replay == replayEpoch && seq < sequence ||
            epoch == authorityEpoch && gen != null && gen < (generation ?: 0L)) return false
        if (epoch != authorityEpoch) retire(authorityEpoch)
        if (replay != replayEpoch) retire(replayEpoch)
        session = snapshot["session_id"] as? String
        authorityEpoch = epoch
        generation = gen
        replayEpoch = replay
        sequence = seq
        begin(null)
        if (snapshot["running"] != true) finish("idle")
        else if (!(snapshot["prompts"] as? List<*>).isNullOrEmpty()) phase = "paused"
        val rows = (snapshot["display_messages"] ?: snapshot["messages"]) as? List<*> ?: return true
        for (item in rows.asReversed()) {
            val row = item as? Map<*, *> ?: continue
            if (row["role"] != "assistant" || row["hidden"] == true || row["display_kind"] == "hidden") continue
            preview = text(row["text"] ?: row["content"]).trim().take(BODY_MAX)
            if (preview.isNotEmpty()) break
        }
        return true
    }

    private fun text(value: Any?): String = when (value) {
        is String -> value
        is List<*> -> value.mapNotNull { part -> when (part) {
            is String -> part
            is Map<*, *> -> if (part["type"] in setOf("text", "output_text")) part["text"] as? String else null
            else -> null
        } }.joinToString("\n")
        else -> ""
    }

    private fun number(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }?.takeIf { it >= 0 }

    companion object { const val BODY_MAX = 140 }
}
