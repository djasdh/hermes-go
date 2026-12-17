package io.github.djasdh.hermes_go.hermes

import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions
import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import io.github.djasdh.hermes_go.hermes.phone.PhoneExtension
import io.github.djasdh.hermes_go.hermes.phone.PhoneView

internal typealias Fields = Map<String, Any?>
internal typealias BridgeCall = Pair<String, Fields>

@Suppress("UNCHECKED_CAST")
internal fun Any?.fields(): Fields = this as? Fields ?: emptyMap()

internal sealed interface StateChange {
    data object Ignored : StateChange
    data class Applied(val sessionId: String, val profile: String) : StateChange
    data class NeedState(val sessionId: String, val profile: String) : StateChange
}

/**
 * 主线程串行消费 Node Bridge 的版本化会话状态。
 *
 * 状态中的消息、工具进度和待处理交互都由 Node 生成；Kotlin 只做连接 epoch
 * 与版本校验、通知卡片投影和锁屏动作校验，不再自行恢复会话或维护交互队列。
 */
internal class HermesCoordinator(private val clock: () -> Long = System::currentTimeMillis) {
    private class Session(
        val profile: String,
        val id: String,
        var started: Long,
    ) {
        val state = HermesSessionState(profile, id)
        var visible = false
        var dismissed = false
        var order = 0L
        var turn: Any = Any()
    }

    private val sessions = linkedMapOf<Pair<String, String>, Session>()
    private val phones = PhoneExtension()
    private val extensions = HermesExtensions()
    private var order = 0L
    private var currentEpoch: String? = null

    private val shown: Session?
        get() = sessions.values
            .filter { it.visible && !it.dismissed }
            .maxWithOrNull(compareBy({ it.state.prompt != null }, { it.state.active }, { it.order }))

    val sessionId: String? get() = shown?.id
    val shownKey: Pair<String, String>? get() = shown?.let { it.profile to it.id }
    val turn: Any? get() = shown?.turn
    val prompt: HermesInteraction? get() = shown?.state?.prompt
    val phoneView: PhoneView? get() = shown?.takeIf { it.state.active }?.let { phones.forSession(it.id) }
    val connectionEpoch: String? get() = currentEpoch

    fun reset() {
        sessions.clear()
        phones.reset()
        currentEpoch = null
    }

    /** connection.state.connected 带来的 UUID epoch；新连接清空旧会话并拒绝旧 epoch 帧。 */
    fun bindConnectionEpoch(raw: Any?): Boolean {
        val next = parseEpoch(raw) ?: return false
        if (currentEpoch != null && currentEpoch != next) {
            sessions.clear()
        }
        currentEpoch = next
        return true
    }

    fun dismiss(token: Any) {
        sessions.values.filter { it.turn === token }.forEach { it.dismissed = true }
    }

    fun phone(status: Fields) = phones.accept(status)

    fun applyChanged(data: Fields): StateChange {
        val id = validText(data["session_id"]) ?: return StateChange.Ignored
        val profile = validText(data["profile"]) ?: return StateChange.Ignored
        val epoch = parseEpoch(data["epoch"]) ?: return StateChange.Ignored
        if (currentEpoch == null || epoch != currentEpoch) return StateChange.Ignored
        val version = HermesSessionState.nonNegativeLong(data["version"]) ?: return StateChange.Ignored
        val baseVersion = HermesSessionState.nonNegativeLong(data["baseVersion"]) ?: return StateChange.Ignored
        val patch = stringMap(data["patch"]) ?: return StateChange.Ignored
        val hasStart = data["messageStart"] != null
        val hasTail = data["messageTail"] != null
        if (hasStart != hasTail) return StateChange.Ignored
        val messageStart = if (hasStart) {
            HermesSessionState.nonNegativeLong(data["messageStart"]) ?: return StateChange.Ignored
        } else null
        val messageTail = if (hasTail) {
            data["messageTail"] as? List<*> ?: return StateChange.Ignored
        } else null
        val key = profile to id
        val existing = sessions[key]
        val stored = parseStored(data, existing?.state?.storedSessionId)
        if (!stored.valid) return StateChange.Ignored

        if (existing == null) {
            if (baseVersion != 0L) return StateChange.NeedState(id, profile)
            val session = createSession(profile, id)
            initialize(session, epoch, stored.value, version, patch, messageStart, messageTail)
            return StateChange.Applied(id, profile)
        }
        if (existing.state.epoch != epoch) return StateChange.Ignored
        if (baseVersion == 0L) {
            initialize(existing, epoch, stored.value, version, patch, messageStart, messageTail)
            return StateChange.Applied(id, profile)
        }
        if (version <= existing.state.version) return StateChange.Ignored
        if (baseVersion != existing.state.version) return StateChange.NeedState(id, profile)

        val beforeActive = existing.state.active
        val beforeGeneration = existing.state.generation
        existing.state.storedSessionId = stored.value
        existing.state.applyPatch(patch, messageStart, messageTail)
        existing.state.version = version
        afterUpdate(existing, beforeActive, beforeGeneration)
        return StateChange.Applied(id, profile)
    }

    /** 应用 desktop.state 返回的完整状态；迟到或旧 epoch 快照直接拒绝。 */
    fun applyState(data: Fields): Boolean {
        val id = validText(data["session_id"]) ?: return false
        val profile = validText(data["profile"]) ?: return false
        val epoch = parseEpoch(data["epoch"]) ?: return false
        if (currentEpoch == null || epoch != currentEpoch) return false
        val version = HermesSessionState.nonNegativeLong(data["version"]) ?: return false
        val rawState = stringMap(data["state"]) ?: return false
        val key = profile to id
        val existing = sessions[key]
        val stored = parseStored(data, existing?.state?.storedSessionId)
        if (!stored.valid) return false
        if (existing != null && version <= existing.state.version) return false
        if (existing != null && existing.state.epoch != epoch) return false

        val session = existing ?: createSession(profile, id)
        val beforeActive = session.state.active
        val beforeGeneration = session.state.generation
        session.state.epoch = epoch
        session.state.storedSessionId = stored.value
        session.state.replace(rawState)
        session.state.version = version
        afterUpdate(session, beforeActive, beforeGeneration)
        return true
    }

    private fun parseStored(data: Fields, previous: String?): StoredValue {
        if (!data.containsKey("stored_session_id")) return StoredValue(previous, true)
        val raw = data["stored_session_id"]
        if (raw == null) return StoredValue(null, true)
        val text = raw as? String ?: return StoredValue(null, false)
        if (text.length > MAX_ID_CHARS || text.indexOf('\u0000') >= 0) return StoredValue(null, false)
        return StoredValue(text.takeIf { it.isNotBlank() }, true)
    }

    private data class StoredValue(val value: String?, val valid: Boolean)

    private fun createSession(profile: String, id: String): Session {
        val key = profile to id
        val session = Session(profile, id, clock())
        sessions[key] = session
        if (sessions.size > MAX_SESSIONS) {
            val victim = sessions.entries
                .filter { it.key != key }
                .minWithOrNull(compareBy({ it.value.state.active }, { it.value.order }))
            victim?.let { sessions.remove(it.key) }
        }
        return session
    }

    private fun initialize(
        session: Session,
        epoch: String,
        stored: String?,
        version: Long,
        patch: Fields,
        messageStart: Long?,
        messageTail: List<Any?>?,
    ) {
        val beforeActive = session.state.active
        val beforeGeneration = session.state.generation
        session.state.reset()
        session.state.epoch = epoch
        session.state.storedSessionId = stored
        session.state.applyPatch(patch, messageStart, messageTail)
        session.state.version = version
        afterUpdate(session, beforeActive, beforeGeneration)
    }

    private fun afterUpdate(
        session: Session,
        beforeActive: Boolean,
        beforeGeneration: Long?,
    ) {
        val active = session.state.active
        val generationChanged = beforeGeneration != null &&
            session.state.generation != null &&
            beforeGeneration != session.state.generation
        val newTurn = active && (!beforeActive || generationChanged)
        if (newTurn) {
            session.turn = Any()
            session.dismissed = false
            session.started = clock()
        }
        if (newTurn || active) {
            session.visible = true
            session.order = ++order
        } else if (beforeActive) {
            session.visible = true
            session.order = ++order
        }
    }

    /** 只允许从当前本地动作表取值，快捷选项用索引与动作名隔离。 */
    fun respond(id: String, text: String? = null): BridgeCall? {
        val session = shown ?: return null
        if (actions(session, phoneView).none { it["id"] == id } || id == "open") return null
        val request = session.state.prompt
        if (request != null) {
            val answer = when {
                id == "approve:${request.promptId}" -> "once"
                id == "reject:${request.promptId}" -> "deny"
                id == "reply" -> text?.takeIf {
                    it.isNotBlank() && it.length <= 4096 && it.indexOf('\u0000') < 0
                } ?: return null
                id.startsWith("choice:") -> request.choices.getOrNull(
                    id.substringAfter(':').toIntOrNull() ?: return null,
                ) ?: return null
                else -> id
            }
            val epoch = session.state.epoch ?: return null
            val params = request.answerParams(answer, session.profile, epoch) ?: return null
            return "desktop.answer" to params
        }
        if (id != "interrupt") return null
        val generation = session.state.generation ?: return null
        val epoch = session.state.epoch ?: return null
        return "desktop.request" to linkedMapOf(
            "method" to "session.interrupt",
            "params" to linkedMapOf(
                "session_id" to session.id,
                "execution_generation" to generation,
                "profile" to session.profile,
            ),
            "epoch" to epoch,
        )
    }

    private fun actions(session: Session, phone: PhoneView?): List<Fields> = buildList {
        fun button(id: String, text: String) { add(mapOf("id" to id, "text" to text)) }
        val request = session.state.prompt
        when {
            request?.kind == "approval" -> {
                // 长期授权须在应用内查看完整范围。通知只展示请求实际提供的选项。
                if (!request.edited && request.approvalKind !in setOf("access", "network") &&
                    "once" in request.choices) button("approve:${request.promptId}", "允许一次")
                if ("deny" in request.choices) button("reject:${request.promptId}", "拒绝")
                button("open", "查看详情")
            }
            request != null -> {
                if (!request.needsReview && !request.multiSelect && request.questions.size <= 1) {
                    request.choices.take(2).forEachIndexed { index, choice ->
                        if (choice.length <= 40 && choice.none { it.isISOControl() }) {
                            button("choice:$index", choice)
                        }
                    }
                    if (request.freeForm) button("reply", "回复")
                }
                if (isEmpty() || size < request.choices.size && size < 3) button("open", "查看问题")
            }
            phone != null -> phone.actions.take(3).forEach { id -> phoneLabels[id]?.let { button(id, it) } }
            session.state.busy && session.state.generation != null -> button("interrupt", "停止任务")
        }
    }

    val card: Fields? get() {
        val session = shown ?: return null
        val state = session.state
        val phone = phoneView
        val request = state.prompt
        val sessionPhase = when {
            state.busy -> when {
                state.toolActive -> "tool"
                state.streaming -> "streaming"
                else -> "thinking"
            }
            state.failed -> "failed"
            state.interrupted -> "interrupted"
            else -> "completed"
        }
        val short = when {
            request != null -> if (request.kind == "approval") "待授权" else "待回复"
            phone != null -> if (phone.paused) "已暂停" else "操控中"
            else -> phases[sessionPhase] ?: "执行中"
        }
        val title = listOfNotNull("Hermes Go", short, phone?.label).joinToString(" · ")
        val body = request?.text ?: state.latestAssistantText.ifBlank {
            if (state.active) "正在处理任务" else "任务已结束"
        }
        val summary = body.take(140).dropLastWhile { it.isHighSurrogate() }
        // Desktop 的通知 kind 是可选的；进行态由实时活动扩展表达。
        val kind = when {
            request?.kind == "approval" -> "approval"
            request != null -> "input"
            sessionPhase == "completed" -> "turnDone"
            sessionPhase == "failed" -> "turnError"
            else -> null
        }
        var card: Fields = buildMap {
            put("title", title)
            put("body", summary)
            put("sessionId", session.id)
            put("silent", true)
            if (kind != null) put("kind", kind)
            put("actions", actions(session, phone))
        }
        if (phone != null) card = extensions.extend(card, HermesExtensions.PHONE, 1, phone.data)
        return extensions.extend(card, HermesExtensions.LIVE_UPDATE, 1, buildMap {
            put("shortText", short)
            put("ongoing", state.active)
            put("promote", state.active && (phone != null || request != null || sessionPhase == "tool"))
            put("startedAt", state.turnStartedAt ?: session.started)
            if (request == null) state.toolPercent?.let { put("percent", it) }
        })
    }

    private companion object {
        const val MAX_ID_CHARS = 512
        const val MAX_SESSIONS = 32
        val phases = mapOf(
            "thinking" to "思考中", "streaming" to "回复中", "tool" to "执行中",
            "completed" to "已完成", "failed" to "失败", "interrupted" to "已中断",
        )
        val phoneLabels = mapOf("pause" to "暂停", "resume" to "恢复", "stop" to "停止操作", "takeover" to "接管")
        val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        fun validText(raw: Any?): String? {
            val text = raw as? String ?: return null
            if (text.isBlank() || text.length > MAX_ID_CHARS || text.indexOf('\u0000') >= 0) return null
            return text
        }

        fun parseEpoch(raw: Any?): String? {
            val text = raw as? String ?: return null
            return text.takeIf { UUID_PATTERN.matches(it) }
        }

        fun stringMap(raw: Any?): Fields? {
            val map = raw as? Map<*, *> ?: return null
            val out = LinkedHashMap<String, Any?>()
            for ((key, value) in map) {
                if (key !is String) return null
                out[key] = value
            }
            return out
        }
    }
}
