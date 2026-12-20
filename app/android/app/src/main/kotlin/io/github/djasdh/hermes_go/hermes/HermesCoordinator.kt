package io.github.djasdh.hermes_go.hermes

import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions
import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import io.github.djasdh.hermes_go.hermes.phone.PhoneExtension
import io.github.djasdh.hermes_go.hermes.phone.PhoneView
import io.github.djasdh.hermes_go.phone.mascot.MascotTiming

internal typealias Fields = Map<String, Any?>
internal typealias BridgeCall = Pair<String, Fields>

@Suppress("UNCHECKED_CAST")
internal fun Any?.fields(): Fields = this as? Fields ?: emptyMap()

/** 当前会话的实时进度，供吉祥物气泡展示（不替代通知卡片）。 */
internal data class HermesMascotFeed(
    val sessionId: String,
    val text: String,
    /** `reply` 或 `tool`。 */
    val kind: String,
    val signature: String,
)

/** 吉祥物对当前授权/反问的只读投影；动作仍由 [HermesCoordinator.respond]/[answerMascot] 校验。 */
internal data class HermesMascotPrompt(
    val sessionId: String,
    val profile: String,
    val prompt: HermesInteraction,
    val actions: List<Pair<String, String>>,
    val directQuestion: DirectQuestion?,
) {
    data class DirectQuestion(
        val text: String,
        val choices: List<String>,
        val freeForm: Boolean,
        val multiSelect: Boolean,
    )
}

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

    private fun mascotTarget(sessionId: String?): Session? =
        shown?.takeIf { sessionId == null || it.id == sessionId }
            ?: sessions.values.singleOrNull { it.id == sessionId }

    fun mascotPreview(sessionId: String? = null): ConversationPreview? = mascotTarget(sessionId)?.state?.conversationPreview()

    fun mascotConversation(
        sessionId: String? = null,
        limit: Int = HermesSessionState.MAX_PREVIEW_MESSAGES,
    ): List<ConversationMessage> = mascotTarget(sessionId)?.state?.conversationMessages(limit).orEmpty()

    /** 输入框打开时绑定目标；会话、连接或回合发生切换时拒绝旧草稿。 */
    fun mascotComposer(): ((String) -> BridgeCall?)? {
        val target = shown ?: return null
        val epoch = currentEpoch ?: return null
        val token = target.turn
        return { raw ->
            val text = raw.trim()
            if (shown !== target || target.turn !== token || currentEpoch != epoch || prompt != null ||
                text.isEmpty() || text.length > MascotTiming.ANSWER_MAX_CHARS || text.indexOf('\u0000') >= 0) {
                null
            } else {
                "desktop.request" to mapOf(
                    "epoch" to epoch, "method" to "prompt.submit",
                    "params" to buildMap<String, Any?> {
                        put("session_id", target.id)
                        put("profile", target.profile)
                        put("text", text)
                        // 当前回合仍在运行时走排队提交，与对话页 queueMessage 协议一致。
                        if (target.state.active) put("queued", true)
                    },
                )
            }
        }
    }

    /**
     * 当前显示会话的实时气泡内容：流式文本优先于工具进度，最后是最近一句回复。
     * 仅返回展示文本与稳定签名；签名相同不刷新 5 秒计时。
     */
    fun mascotFeed(): HermesMascotFeed? {
        val session = shown ?: return null
        val state = session.state
        val text: String
        val kind: String
        when {
            state.streaming && state.latestAssistantText.isNotBlank() -> {
                text = state.latestAssistantText
                kind = "reply"
            }
            state.toolActive -> {
                text = state.toolPercent?.let { "正在执行工具 · $it%" } ?: "正在执行工具"
                kind = "tool"
            }
            state.latestAssistantText.isNotBlank() -> {
                text = state.latestAssistantText
                kind = "reply"
            }
            else -> return null
        }
        return HermesMascotFeed(session.id, text, kind, "${session.id}\u0000$kind\u0000$text")
    }

    /**
     * 吉祥物反问/授权投影。授权只暴露 [actions] 已允许的按钮；澄清单题（含单选多选/输入）
     * 给出结构化问题，其余复杂澄清只给「去查看」。
     */
    fun mascotPrompt(): HermesMascotPrompt? {
        val session = shown ?: return null
        val prompt = session.state.prompt ?: return null
        val pairs = actions(session, phoneView).mapNotNull { action ->
            val id = action["id"] as? String ?: return@mapNotNull null
            val text = action["text"] as? String ?: return@mapNotNull null
            id to text
        }
        var direct: HermesMascotPrompt.DirectQuestion? = null
        if (prompt.kind == "clarify" && prompt.questions.size == 1 &&
            prompt.choices.size <= MascotTiming.MAX_CHOICES) {
            val multi = prompt.multiSelect && !prompt.freeForm && prompt.choices.isNotEmpty()
            val single = !prompt.needsReview && (prompt.freeForm || prompt.choices.isNotEmpty())
            if (multi || single) {
                val text = prompt.questions.firstOrNull() ?: prompt.text
                direct = HermesMascotPrompt.DirectQuestion(
                    text = text,
                    choices = if (multi || prompt.choices.isNotEmpty()) prompt.choices else emptyList(),
                    freeForm = if (multi) false else prompt.choices.isEmpty() && prompt.freeForm,
                    multiSelect = multi,
                )
            }
        }
        return HermesMascotPrompt(session.id, session.profile, prompt, pairs, direct)
    }

    /**
     * 吉祥物卡片提交的答案。与通知/应用内共用同一校验与回执路由：
     * - 授权只能选择当前 `actions()` 中的动作（`open` 由应用导航另处理）；
     * - 澄清单题按 [HermesInteraction.mascotClarifyAnswer] 校验并生成 `desktop.answer`。
     */
    fun answerMascotPrompt(
        sessionId: String,
        promptId: String,
        kind: String,
        actionId: String? = null,
        answer: String? = null,
    ): BridgeCall? {
        val session = shown ?: return null
        if (session.id != sessionId) return null
        val prompt = session.state.prompt ?: return null
        if (prompt.promptId != promptId || prompt.kind != kind) return null
        val epoch = session.state.epoch ?: return null
        if (prompt.kind == "approval") {
            val id = actionId ?: return null
            if (id == "open" || actions(session, phoneView).none { it["id"] == id }) return null
            return respond(id)
        }
        val raw = answer ?: return null
        val normalized = prompt.mascotClarifyAnswer(raw) ?: return null
        return "desktop.answer" to linkedMapOf(
            "session_id" to sessionId,
            "execution_generation" to prompt.generation,
            "prompt_id" to prompt.promptId,
            "requestId" to prompt.requestId,
            "kind" to prompt.kind,
            "answer" to normalized,
            "profile" to session.profile,
            "epoch" to epoch,
        )
    }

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
        if (existing.state.epoch != epoch || version <= existing.state.version) return StateChange.Ignored
        if (baseVersion == 0L) {
            initialize(existing, epoch, stored.value, version, patch, messageStart, messageTail)
            return StateChange.Applied(id, profile)
        }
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
            put("promote", state.active && phone == null && (request != null || sessionPhase == "tool") && !state.runningPhoneTool)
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
