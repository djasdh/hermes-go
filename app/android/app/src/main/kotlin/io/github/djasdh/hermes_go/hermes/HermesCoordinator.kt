package io.github.djasdh.hermes_go.hermes

import io.github.djasdh.hermes_go.hermes.activity.HermesActivity
import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions
import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import io.github.djasdh.hermes_go.hermes.phone.PhoneExtension
import io.github.djasdh.hermes_go.hermes.phone.PhoneView

internal typealias Fields = Map<String, Any?>
internal typealias BridgeCall = Pair<String, Fields>

@Suppress("UNCHECKED_CAST")
internal fun Any?.fields(): Fields = this as? Fields ?: emptyMap()

/** 主线程串行消费 Bridge 事件。回执只认本地绑定的请求，不从通知携带可执行参数。 */
internal class HermesCoordinator(private val clock: () -> Long = System::currentTimeMillis) {
    private class Pending(val request: HermesInteraction, val source: Fields)
    private class Session(val id: String, var started: Long) {
        val activity = HermesActivity()
        val prompts = linkedMapOf<Pair<String, String>, Pending>()
        var turn = Any()
        var visible = false
        var dismissed = false
        var order = 0L
        val prompt get() = prompts.values.firstOrNull()?.request
        val active get() = activity.running || prompt != null
    }

    private val sessions = linkedMapOf<String, Session>()
    private val phones = PhoneExtension()
    private val extensions = HermesExtensions()
    private var order = 0L
    private fun session(id: String): Session {
        if (id !in sessions && sessions.size >= 32) {
            val oldest = sessions.values.minWith(compareBy({ it.active }, { it.order }))
            sessions.remove(oldest.id)
        }
        return sessions.getOrPut(id) { Session(id, clock()) }
    }

    private val shown get() = sessions.values.filter { it.visible && !it.dismissed }
        .maxWithOrNull(compareBy({ it.prompt != null }, { it.active }, { it.order }))
    val sessionId get() = shown?.id
    val turn get() = shown?.turn
    val prompt get() = shown?.prompt
    // Gateway 的流式 turn_id 独立于执行引擎的 runId。控制权以原生任务编号和 owner 为准。
    val phoneView get() = shown?.takeIf { it.active }?.let { phones.forSession(it.id) }
    val activeSessions get() = sessions.values.filter { it.active }.map { it.id }
    fun pending(id: String) = sessions[id]?.prompt
    fun pendingQueue(id: String) = sessions[id]?.prompts?.values?.map { it.request }.orEmpty()
    fun forget(id: String) { sessions.remove(id) }
    fun source(request: HermesInteraction) = sessions[request.sessionId]?.prompts?.values
        ?.firstOrNull { it.request === request }?.source.orEmpty()

    fun reset() {
        sessions.clear()
        phones.reset()
    }

    fun dismiss(token: Any) {
        sessions.values.firstOrNull { it.turn === token }?.dismissed = true
    }

    fun phone(status: Fields) = phones.accept(status)

    fun bridge(name: String, data: Fields) {
        when (name) {
            "gateway.event" -> event(data)
            "gateway.server_request" -> {
                val request = HermesInteraction.fromServer(data) ?: return
                val s = session(request.sessionId)
                if (request.generation != null && s.activity.generation != null && request.generation != s.activity.generation) return
                if (!s.active) begin(s)
                add(s, request, data["params"].fields())
                s.visible = true
                s.order = ++order
            }
        }
    }

    private fun begin(s: Session) {
        s.turn = Any()
        s.started = clock()
        s.dismissed = false
        s.prompts.clear()
    }

    private fun add(s: Session, request: HermesInteraction, raw: Fields) {
        if (request.sessionId != s.id || s.prompts.size >= 32) return
        val key = request.kind to (request.requestId ?: request.promptId)
        s.prompts[key] = Pending(request, raw)
    }

    private fun event(data: Fields) {
        val type = data["type"] as? String ?: return
        val payload = data["payload"].fields()
        val id = (data["session_id"] ?: payload["session_id"]) as? String ?: return
        if (id.isBlank() || id.length > 512 || (payload["session_id"] != null && payload["session_id"] != id)) return
        val request = if (type == "approval.request" || type == "clarify.request") {
            HermesInteraction.fromEvent(data) ?: return
        } else null
        val s = session(id)
        val activity = s.activity
        val oldGeneration = activity.generation
        val oldEpoch = activity.authorityEpoch
        val wasActive = s.active
        if (!activity.accept(data)) return
        val changed = (oldGeneration != null && oldGeneration != activity.generation) ||
            (oldEpoch != null && oldEpoch != activity.authorityEpoch)
        if (changed || (!wasActive && (activity.running || type.endsWith(".request")))) {
            begin(s)
            s.visible = false
        }
        when (type) {
            "approval.request", "clarify.request" -> {
                if (request == null) return
                if (activity.generation != null && request.generation != activity.generation) return
                add(s, request, payload)
            }
            "approval.settled", "clarify.settled" -> s.prompts.values.removeAll {
                it.request.requestId == null && it.request.matchesSettled(data)
            }
            "request.cancel" -> s.prompts.values.removeAll { it.request.requestId != null && it.request.requestId == payload["id"] }
            "message.complete", "error", "message.error", "session.info" -> if (!activity.running) s.prompts.clear()
        }
        if (data["replayed"] != true && (s.active || wasActive || type == "message.complete")) {
            s.visible = s.active || activity.phase in terminal
            s.order = ++order
        } else if (!s.active && (wasActive || data["replayed"] == true)) s.visible = false
    }

    /** 仅对已绑定会话的权威快照恢复；丢弃晚于新事件返回的旧快照。 */
    fun restore(snapshot: Fields) {
        val id = snapshot["session_id"] as? String ?: return
        if (id.isBlank() || id.length > 512 || snapshot["running"] !is Boolean) return
        val s = session(id)
        val generation = (snapshot["execution_generation"] as? Number)?.toLong() ?: return
        val epoch = (snapshot["authority_epoch"] as? Number)?.toLong()
        val changed = epoch != s.activity.authorityEpoch || generation != s.activity.generation
        if (!s.activity.restore(snapshot)) return
        if (changed) begin(s)
        // @hermes/shared 自行重投 open_requests，保留已绑定的 transport requestId。
        val open = (snapshot["open_requests"] as? List<*>)?.map { it.fields()["id"] }.orEmpty()
        s.prompts.values.removeAll { it.request.requestId == null || it.request.requestId !in open }
        if (s.activity.running) (snapshot["prompts"] as? List<*>)?.forEach { raw ->
            val payload = raw.fields()
            if ((payload["execution_generation"] as? Number)?.toLong() == generation) {
                HermesInteraction.fromEvent(mapOf("type" to "${payload["kind"]}.request", "session_id" to id,
                    "execution_generation" to generation, "payload" to payload))?.let { add(s, it, payload) }
            }
        }
        s.visible = s.active
        s.order = ++order
    }

    fun settled(request: HermesInteraction) {
        val s = sessions[request.sessionId] ?: return
        s.prompts.values.removeAll { it.request === request }
        if (s.prompt == null) s.activity.resumePrompt()
        if (!s.active && s.activity.phase !in terminal) s.visible = false
    }

    fun find(requestId: String?, sessionId: String?, generation: Long?, promptId: String?): HermesInteraction? =
        sessions[sessionId]?.prompts?.values?.firstOrNull { pending ->
            val request = pending.request
            request.requestId == requestId && request.promptId == promptId &&
                (requestId != null || request.generation == generation)
        }?.request

    /** 只允许从当前本地动作表取值，快捷选项用索引与动作名隔离。 */
    fun respond(id: String, text: String? = null): BridgeCall? {
        val s = shown ?: return null
        if (actions(s, phoneView).none { it["id"] == id } || id == "open") return null
        val request = s.prompt
        if (request != null) {
            val answer = when {
                id == "approve:${request.promptId}" -> "once"
                id == "reject:${request.promptId}" -> "deny"
                id == "reply" -> text?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: return null
                id.startsWith("choice:") -> request.choices.getOrNull(id.substringAfter(':').toIntOrNull() ?: return null) ?: return null
                else -> id
            }
            return request.respond(answer)
        }
        if (id != "interrupt") return null
        return "gateway.request" to mapOf("method" to "session.interrupt", "params" to mapOf(
            "session_id" to s.id, "execution_generation" to (s.activity.generation ?: return null)))
    }

    private fun actions(s: Session, phone: PhoneView?): List<Fields> = buildList {
        fun button(id: String, text: String) { add(mapOf("id" to id, "text" to text)) }
        val request = s.prompt
        when {
            request?.kind == "approval" -> {
                // 长期授权须在应用内查看完整范围。通知只展示请求实际提供的选项。
                if (source(request)["edit"] == null && (source(request)["kind"] as? String) !in setOf("access", "network") &&
                    "once" in request.choices) button("approve:${request.promptId}", "允许一次")
                if ("deny" in request.choices) button("reject:${request.promptId}", "拒绝")
                button("open", "查看详情")
            }
            request != null -> {
                if (!request.needsReview) {
                    request.choices.take(2).forEachIndexed { i, choice ->
                        if (choice.length <= 40 && choice.none { it.isISOControl() }) button("choice:$i", choice)
                    }
                    if (request.freeForm) button("reply", "回复")
                }
                if (isEmpty() || size < request.choices.size && size < 3) button("open", "查看问题")
            }
            phone != null -> phone.actions.take(3).forEach { id -> phoneLabels[id]?.let { button(id, it) } }
            s.activity.running && s.activity.generation != null -> button("interrupt", "停止任务")
        }
    }

    val card: Fields? get() {
        val s = shown ?: return null
        val a = s.activity
        val phone = phoneView
        val request = s.prompt
        val short = when {
            request != null -> if (request.kind == "approval") "待授权" else "待回复"
            phone != null -> if (phone.paused) "已暂停" else "操控中"
            else -> phases[a.phase] ?: "执行中"
        }
        val title = listOfNotNull("Hermes Go", short, phone?.label).joinToString(" · ")
        val body = request?.text ?: a.body.ifBlank { if (s.active) "正在处理任务" else "任务已结束" }
        val summary = body.take(140).dropLastWhile { it.isHighSurrogate() }
        // Desktop 的通知 kind 是可选的；进行态由实时活动扩展表达。
        val kind = when {
            request?.kind == "approval" -> "approval"
            request != null -> "input"
            a.phase == "completed" -> "turnDone"
            a.phase == "failed" -> "turnError"
            else -> null
        }
        var card: Fields = buildMap {
            put("title", title)
            put("body", summary)
            put("sessionId", s.id)
            put("silent", true)
            if (kind != null) put("kind", kind)
            put("actions", actions(s, phone))
        }
        if (phone != null) card = extensions.extend(card, HermesExtensions.PHONE, 1, phone.data)
        return extensions.extend(card, HermesExtensions.LIVE_UPDATE, 1, buildMap {
            put("shortText", short)
            put("ongoing", s.active)
            put("promote", s.active && (phone != null || request != null || a.phase == "tool"))
            put("startedAt", s.started)
            if (request == null) a.percent?.let { put("percent", it) }
        })
    }

    private companion object {
        val terminal = setOf("completed", "failed", "interrupted")
        val phases = mapOf("thinking" to "思考中", "streaming" to "回复中", "tool" to "执行中",
            "paused" to "已暂停", "completed" to "已完成", "failed" to "失败", "interrupted" to "已中断")
        val phoneLabels = mapOf("pause" to "暂停", "resume" to "恢复", "stop" to "停止操作", "takeover" to "接管")
    }
}
