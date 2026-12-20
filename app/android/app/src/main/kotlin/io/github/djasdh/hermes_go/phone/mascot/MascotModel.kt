package io.github.djasdh.hermes_go.phone.mascot

import io.github.djasdh.hermes_go.phone.Json

/**
 * 吉祥物的纯 Kotlin 模型：气泡生命周期、工具参数校验、授权/反问的结构与答案规范化。
 *
 * 不依赖 Android，便于在 JVM 单测里验证「新内容覆盖旧内容、最后更新 5 秒后消失、
 * 输入框回看会话最近内容、授权/反问保持到处理或失效、选项/输入/多选校验」这些规则。
 * 真实的窗口、触摸、键盘与回执仍由 [MascotOverlay] 与各宿主负责。
 */
internal object MascotTiming {
    /** 最后一条内容更新后，气泡保留 5 秒；吉祥物本身不消失。 */
    const val BUBBLE_TTL_MS = 5_000L
    const val PROMPT_MIN_MS = 1_000L
    const val PROMPT_MAX_MS = 600_000L
    const val PROMPT_DEFAULT_MS = 120_000L
    const val NOTICE_MAX_CHARS = 4_000
    const val TEXT_MAX_CHARS = 2_000
    const val QUESTION_MAX_CHARS = 500
    const val CHOICE_MAX_CHARS = 120
    const val MAX_CHOICES = 12
    const val ANSWER_MAX_CHARS = 16_384
    const val TITLE_MAX_CHARS = 80
}

internal enum class MascotNoticeKind(val wire: String) {
    LIVE("live"),
    REPLY("reply"),
    TOOL("tool"),
    STATUS("status"),
    ;

    companion object {
        fun of(raw: Any?): MascotNoticeKind? = when (raw) {
            is MascotNoticeKind -> raw
            is String -> entries.firstOrNull { it.wire == raw }
            else -> null
        }
    }
}

/**
 * 自动出现范围的纯规则：仅在「有主屏操控、无后台虚拟屏」时自动出现。
 * 前台临时隐藏由 MascotVisibilityState 处理，不改变用户的隐藏选择；
 * 后台虚拟屏任务、后台预览窗口或没有操控任务时都不自动出现。
 */
internal object MascotVisibilityPolicy {
    fun autoVisible(
        hasMainControl: Boolean,
        hasStatus: Boolean,
        backgroundPreview: Boolean,
        backgroundTask: Boolean,
        backgroundScreenWindow: Boolean,
    ): Boolean = hasMainControl && hasStatus && !backgroundPreview && !backgroundTask && !backgroundScreenWindow
}

/**
 * 小球可见性状态机。
 *
 * 主屏手机操控进入自动范围时自动唤起；任务结束只是离开自动范围，小球继续保留，
 * 直到用户手动隐藏或真正会话移除。之后只有下一次主屏操控自动范围重新进入才再次自动出现；
 * 后台虚拟屏从未进入自动范围，因此不会凭空唤起。授权/反问由宿主单独保持。
 */
internal class MascotVisibilityState {
    var autoVisible = false
        private set

    var manualVisible = false
        private set

    var hiddenByTool = false
        private set

    /** 手机操控曾自动唤起过；与当前是否仍在自动范围分离，用于任务结束后保留小球。 */
    private var autoLatched = false

    fun setAutoVisible(on: Boolean) {
        if (on && !autoVisible) {
            hiddenByTool = false
            autoLatched = true
        }
        autoVisible = on
    }

    fun showManual() {
        manualVisible = true
        hiddenByTool = false
    }

    fun hideManual() {
        manualVisible = false
        hiddenByTool = true
    }

    /** 真正会话移除/断线：清除保留的小球；授权/反问的显隐仍由宿主活动卡片决定。 */
    fun clearForSession() {
        manualVisible = false
        autoLatched = false
        hiddenByTool = true
    }

    fun avatarVisible(promptActive: Boolean, hostVisible: Boolean = false): Boolean =
        promptActive || (!hostVisible && (manualVisible || ((autoVisible || autoLatched) && !hiddenByTool)))
}

internal enum class MascotMood(val wire: String) {
    IDLE("idle"),
    WORKING("working"),
    THINKING("thinking"),
    WAITING("waiting"),
    HAPPY("happy"),
    ;

    companion object {
        fun of(raw: Any?): MascotMood? = when (raw) {
            is MascotMood -> raw
            is String -> entries.firstOrNull { it.wire == raw }
            else -> null
        }
    }
}

/**
 * 显式 mood（show/live 工具传入）与自动表情的纯状态：
 *
 * - 授权/反问卡片存在时自动显示等待（WAITING），压过显式 mood 与工具进度；
 * - 普通气泡为 TOOL 进度时自动显示工作（WORKING）；
 * - 其余情况沿用显式 mood，未设置时由视图按待机播放；
 * - hide 或会话移除必须调用 [clear]，避免旧表情残留到下一次显示。
 */
internal class MascotMoodState {
    var explicit: MascotMood? = null
        private set

    /** 与既有 show/updateLive 一致：传 null 表示不改变当前显式表情。 */
    fun set(mood: MascotMood?) {
        if (mood != null) explicit = mood
    }

    fun clear() {
        explicit = null
    }

    fun effective(promptActive: Boolean, noticeKind: MascotNoticeKind?): MascotMood? = when {
        promptActive -> MascotMood.WAITING
        noticeKind == MascotNoticeKind.TOOL -> MascotMood.WORKING
        else -> explicit
    }

    fun speaking(promptActive: Boolean, noticeKind: MascotNoticeKind?): Boolean =
        !promptActive && (noticeKind == MascotNoticeKind.LIVE || noticeKind == MascotNoticeKind.REPLY)
}

internal data class MascotNotice(
    val seq: Long,
    val text: String,
    val kind: MascotNoticeKind,
    val sticky: Boolean,
    val at: Long,
) {
    /** 非 sticky 的气泡在 [at] 之后 5 秒到期；sticky 仅用于宿主保留的状态，工具不会设置。 */
    fun expiresAt(ttlMs: Long = MascotTiming.BUBBLE_TTL_MS): Long? =
        if (sticky) null else at + ttlMs
}

/** 输入框会话列表中的一条消息；`fromUser` 为 true 表示用户气泡，否则是 Hermes 回复。 */
internal data class MascotMessage(val fromUser: Boolean, val text: String)

/**
 * 气泡状态机。新内容总是覆盖当前内容并重新计时；到期只隐藏气泡，保留 [last] 供输入框预览；
 * [recall] 重新展示最后一条内容，同样在 5 秒后消失。授权/反问是否覆盖气泡由宿主决定。
 */
internal class MascotFeedState(private val ttlMs: Long = MascotTiming.BUBBLE_TTL_MS) {
    var revision = 0L
        private set

    /** 最近一条内容；气泡隐藏后仍保留，供输入框预览或回看。 */
    var last: MascotNotice? = null
        private set

    /** 当前展示的气泡；null 表示气泡收起/到期。 */
    var shown: MascotNotice? = null
        private set

    var expiresAt: Long? = null
        private set

    /** 当前气泡所属会话；null 表示本机工具/手动内容，不区分会话。 */
    var sessionId: String? = null
        private set

    private var nextSeq = 0L

    fun matchesSession(sessionId: String?): Boolean =
        sessionId == null || this.sessionId == null || this.sessionId == sessionId

    fun update(
        text: String,
        kind: MascotNoticeKind,
        now: Long,
        sticky: Boolean = false,
        sessionId: String? = null,
    ): Boolean {
        val cleaned = MascotText.clean(text, MascotTiming.NOTICE_MAX_CHARS) ?: return false
        val notice = MascotNotice(++nextSeq, cleaned, kind, sticky, now)
        last = notice
        shown = notice
        expiresAt = notice.expiresAt(ttlMs)
        this.sessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        revision++
        return true
    }

    /** 到期隐藏气泡；返回是否改变。到期后 [last] 仍在，可回看。 */
    fun expire(now: Long): Boolean {
        val at = expiresAt ?: return false
        if (now < at) return false
        shown = null
        expiresAt = null
        revision++
        return true
    }

    /** 重新展示最近一条内容并重新计时 5 秒；供宿主按需回看。 */
    fun recall(now: Long): Boolean {
        val notice = last ?: return false
        shown = notice
        expiresAt = notice.expiresAt(ttlMs)?.let { now + ttlMs }
        revision++
        return true
    }

    /** 收起当前气泡（保留 [last]）；用于「收起」动作或授权卡片关闭后的状态。 */
    fun clearShown(): Boolean {
        if (shown == null && expiresAt == null) return false
        shown = null
        expiresAt = null
        revision++
        return true
    }

    /** 只有同一会话的移除才能清掉当前内容；旧任务迟到的清理不能抹掉新回复。 */
    fun clearSession(sessionId: String?): Boolean {
        if (!matchesSession(sessionId)) return false
        reset()
        return true
    }

    fun clearFeed(sessionId: String?): Boolean {
        if (!matchesSession(sessionId)) return false
        // 会话暂无新内容/切走时只收气泡，保留最近正文供回看与输入框预览；
        // 归属解绑后，真正会话移除仍能收掉这份无气泡历史。
        val changed = clearShown()
        this.sessionId = null
        return changed
    }

    fun reset() {
        last = null
        shown = null
        expiresAt = null
        sessionId = null
        nextSeq = 0L
        revision++
    }
}

/**
 * 宿主可见性与气泡的组合状态，供 [MascotOverlay] 与 JVM 回归测试共用：
 * 自动唤起保留、用户隐藏、真正会话移除、会话内新回复重计时和旧任务晚到清理互不串扰。
 */
internal class MascotState(private val ttlMs: Long = MascotTiming.BUBBLE_TTL_MS) {
    val visibility = MascotVisibilityState()
    val feed = MascotFeedState(ttlMs)
    val mood = MascotMoodState()

    /** 返回是否刚进入自动显示范围（用于重新展示仍有效的旧气泡）。 */
    fun setAutoVisible(on: Boolean): Boolean {
        val was = visibility.autoVisible
        visibility.setAutoVisible(on)
        return on && !was
    }

    fun showManual() = visibility.showManual()

    fun hideManual(): Boolean {
        visibility.hideManual()
        feed.clearShown()
        mood.clear()
        return true
    }

    /** 真正会话移除/断线：只清理匹配会话的气泡，并收掉保留的小球与显式表情。 */
    fun clearSession(sessionId: String?): Boolean {
        val matched = feed.clearSession(sessionId)
        if (matched) {
            visibility.clearForSession()
            mood.clear()
        }
        return matched
    }

    fun clearFeed(sessionId: String?): Boolean = feed.clearFeed(sessionId)

    fun collapse(): Boolean = feed.clearShown()

    fun recall(now: Long): Boolean = feed.recall(now)

    fun expire(now: Long): Boolean = feed.expire(now)

    fun avatarVisible(promptActive: Boolean = false): Boolean =
        visibility.avatarVisible(promptActive)
}

internal object MascotText {
    /**
     * 清理可展示文本：去掉 NUL 与除换行/制表符外的 C0 控制符，去掉首尾空白并按 UTF-16
     * 上限截断，截断时不留孤立高代理项。空白文本返回 null。
     */
    fun clean(raw: String?, maxChars: Int = MascotTiming.NOTICE_MAX_CHARS): String? {
        if (raw == null) return null
        val out = StringBuilder(minOf(raw.length, maxChars + 1))
        var lastWasCr = false
        for (ch in raw) {
            if (ch == '\u0000') continue
            if (ch == '\r') {
                out.append('\n')
                lastWasCr = true
                continue
            }
            if (ch == '\n') {
                if (!lastWasCr) out.append('\n')
                lastWasCr = false
                continue
            }
            lastWasCr = false
            if (ch == '\t') {
                out.append('\t')
                continue
            }
            if (ch.isISOControl()) continue
            out.append(ch)
        }
        val trimmed = out.toString().trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= maxChars) return trimmed
        return trimmed.take(maxChars).dropLastWhile { it.isHighSurrogate() }
    }

    fun singleLine(raw: String?, maxChars: Int): String? {
        val value = clean(raw, maxChars) ?: return null
        return value.replace(Regex("\\s+"), " ").trim().ifEmpty { null }
    }
}

internal class MascotArgumentException(message: String) : IllegalArgumentException(message)

internal enum class MascotToolAction(val wire: String) {
    SHOW("show"),
    HIDE("hide"),
    LIVE("live"),
    ASK("ask"),
    STATUS("status"),
    COLLAPSE("collapse"),
    ;

    companion object {
        fun of(raw: Any?): MascotToolAction? = when (raw) {
            is MascotToolAction -> raw
            is String -> entries.firstOrNull { it.wire == raw }
            else -> null
        }
    }
}

internal data class MascotAskSpec(
    val qid: String = QID,
    val question: String,
    val choices: List<String>,
    val freeForm: Boolean,
    val multiSelect: Boolean,
    val timeoutMs: Long,
) {
    companion object {
        const val QID = "mascot"

        fun parse(args: Map<String, Any?>): MascotAskSpec {
            val question = MascotText.clean(args["question"] as? String, MascotTiming.QUESTION_MAX_CHARS)
                ?: throw MascotArgumentException("ask 需要非空 question（最多 500 字）")
            val rawChoices = args["choices"]
            val choices = when (rawChoices) {
                null -> emptyList()
                is List<*> -> {
                    if (rawChoices.isEmpty() || rawChoices.size > MascotTiming.MAX_CHOICES) {
                        throw MascotArgumentException("choices 需要 1–${MascotTiming.MAX_CHOICES} 个选项")
                    }
                    val out = ArrayList<String>(rawChoices.size)
                    for (item in rawChoices) {
                        val choice = MascotText.singleLine(item as? String, MascotTiming.CHOICE_MAX_CHARS)
                            ?: throw MascotArgumentException("choices 的每一项必须是非空字符串（最多 120 字）")
                        if (out.contains(choice)) throw MascotArgumentException("choices 不能有重复选项")
                        out.add(choice)
                    }
                    out
                }
                else -> throw MascotArgumentException("choices 必须是字符串数组")
            }
            val multiRaw = args["multi_select"]
            if (multiRaw != null && multiRaw !is Boolean) throw MascotArgumentException("multi_select 必须是布尔值")
            val multiSelect = multiRaw as? Boolean ?: false
            val freeRaw = args["free_form"]
            if (freeRaw != null && freeRaw !is Boolean) throw MascotArgumentException("free_form 必须是布尔值")
            val freeForm = freeRaw as? Boolean ?: choices.isEmpty()
            if (choices.isEmpty() && !freeForm) {
                throw MascotArgumentException("没有选项时必须允许输入（free_form 不能为 false）")
            }
            if (multiSelect && choices.isEmpty()) {
                throw MascotArgumentException("multi_select 需要 choices")
            }
            if (multiSelect && freeForm) {
                throw MascotArgumentException("multi_select 不能与 free_form 同时开启")
            }
            val timeout = when (val raw = args["timeout_ms"]) {
                null -> MascotTiming.PROMPT_DEFAULT_MS
                is Int -> raw.toLong()
                is Long -> raw
                else -> throw MascotArgumentException("timeout_ms 必须是整数")
            }
            if (timeout < MascotTiming.PROMPT_MIN_MS || timeout > MascotTiming.PROMPT_MAX_MS) {
                throw MascotArgumentException("timeout_ms 必须在 1000–600000 之间")
            }
            return MascotAskSpec(question = question, choices = choices, freeForm = freeForm,
                multiSelect = multiSelect, timeoutMs = timeout)
        }
    }
}

internal sealed interface MascotToolRequest {
    data class Show(val mood: MascotMood?, val text: String?) : MascotToolRequest
    data object Hide : MascotToolRequest
    data class Live(val mood: MascotMood?, val text: String, val percent: Int?) : MascotToolRequest
    data class Ask(val spec: MascotAskSpec) : MascotToolRequest
    data object Status : MascotToolRequest
    data object Collapse : MascotToolRequest
}

/**
 * `phone_mascot` 的严格参数解析，与 `tools/hermes_mcp/phone.py` 的 schema 保持一致。
 * 每个 action 只接受自己声明的字段，拒绝未知键、跨动作字段和非法类型。
 */
internal object MascotToolCodec {
    private val allowed = mapOf(
        MascotToolAction.SHOW to setOf("action", "mood", "text"),
        MascotToolAction.HIDE to setOf("action"),
        MascotToolAction.LIVE to setOf("action", "mood", "text", "percent"),
        MascotToolAction.ASK to setOf("action", "question", "choices", "free_form", "multi_select", "timeout_ms"),
        MascotToolAction.STATUS to setOf("action"),
        MascotToolAction.COLLAPSE to setOf("action"),
    )

    fun parse(args: Map<String, Any?>): MascotToolRequest {
        val action = MascotToolAction.of(args["action"])
            ?: throw MascotArgumentException("mascot 需要 action：show / hide / live / ask / status / collapse")
        val extra = args.keys.filter { it !in allowed.getValue(action) }
        if (extra.isNotEmpty()) {
            throw MascotArgumentException("${action.wire} 不接受字段：${extra.sorted().joinToString("、")}")
        }
        fun mood(): MascotMood? {
            val raw = args["mood"] ?: return null
            return MascotMood.of(raw) ?: throw MascotArgumentException("mood 只能是 idle/working/thinking/waiting/happy")
        }
        fun requiredText(): String =
            MascotText.clean(args["text"] as? String, MascotTiming.TEXT_MAX_CHARS)
                ?: throw MascotArgumentException("${action.wire} 需要非空 text（最多 2000 字）")
        return when (action) {
            MascotToolAction.SHOW -> {
                val showText = if (!args.containsKey("text")) null else {
                    val raw = args["text"] as? String ?: throw MascotArgumentException("text 必须是字符串")
                    MascotText.clean(raw, MascotTiming.TEXT_MAX_CHARS)
                        ?: throw MascotArgumentException("text 不能为空")
                }
                MascotToolRequest.Show(mood(), showText)
            }
            MascotToolAction.HIDE -> MascotToolRequest.Hide
            MascotToolAction.LIVE -> {
                val rawPercent = args["percent"]
                val percent = if (rawPercent == null) null else {
                    val value = when (rawPercent) {
                        is Int -> rawPercent.toLong()
                        is Long -> rawPercent
                        else -> throw MascotArgumentException("percent 必须是 0–100 的整数")
                    }
                    if (value !in 0L..100L) throw MascotArgumentException("percent 必须是 0–100 的整数")
                    value.toInt()
                }
                MascotToolRequest.Live(mood(), requiredText(), percent)
            }
            MascotToolAction.ASK -> MascotToolRequest.Ask(MascotAskSpec.parse(args))
            MascotToolAction.STATUS -> MascotToolRequest.Status
            MascotToolAction.COLLAPSE -> MascotToolRequest.Collapse
        }
    }
}

internal enum class MascotPromptPriority(val rank: Int) {
    /** 授权、确认、接手：优先于普通气泡与反问。 */
    AUTHORIZATION(2),

    /** Agent 反问：保持到用户处理或失效；同样压过普通气泡。 */
    QUESTION(1),
}

internal data class MascotPromptChoice(val value: String, val label: String)

internal data class MascotPromptQuestion(
    val qid: String,
    val text: String,
    val choices: List<MascotPromptChoice> = emptyList(),
    val freeForm: Boolean = false,
    val multiSelect: Boolean = false,
)

/**
 * 通用授权/反问卡片的内容。二选一：
 * - [actions]：只有按钮（授权、接手、确认）；回调收到所选 value。
 * - [questions]：问题（带头像的提问卡片），支持选项、自由输入与多选；回调收到 qid → 规范化答案。
 */
internal data class MascotPromptRequest(
    val key: String,
    val title: String,
    val body: String,
    val priority: MascotPromptPriority,
    val actions: List<MascotPromptChoice> = emptyList(),
    val questions: List<MascotPromptQuestion> = emptyList(),
    val timeoutMs: Long = MascotTiming.PROMPT_DEFAULT_MS,
    /** 来源会话；会话断开/切换时仅撤回该会话的授权/反问，工具反问为 null。 */
    val sessionId: String? = null,
    /** 供界面提示，不参与校验；失效或超时后宿主必须放弃结果。 */
    val expiresAt: Long? = null,
) {
    init {
        require(key.isNotBlank() && key.length <= 512) { "prompt key" }
        require(timeoutMs in 1..MascotTiming.PROMPT_MAX_MS) { "prompt timeout" }
        require(actions.isEmpty() != questions.isEmpty()) { "prompt needs actions or questions" }
        if (actions.isNotEmpty()) {
            require(actions.size <= 6 && actions.map { it.value }.distinct().size == actions.size)
            require(actions.all { it.value.isNotBlank() && it.label.isNotBlank() })
        }
        if (questions.isNotEmpty()) {
            require(questions.size <= 4)
            require(questions.map { it.qid }.distinct().size == questions.size)
            require(questions.all { it.qid.isNotBlank() && it.text.isNotBlank() })
        }
    }

    val isQuestion: Boolean get() = questions.isNotEmpty()

    fun normalizedAnswers(raw: Map<String, String?>): Map<String, String>? {
        if (!isQuestion) return null
        val out = LinkedHashMap<String, String>()
        for (question in questions) {
            if (!raw.containsKey(question.qid)) return null
            val answer = MascotAnswerRules.normalize(question, raw[question.qid]) ?: return null
            out[question.qid] = answer
        }
        return out
    }
}

internal sealed interface MascotPromptResponse {
    data class Action(val value: String) : MascotPromptResponse
    data class Answers(val answers: Map<String, String>) : MascotPromptResponse
    data class Cancelled(val reason: String) : MascotPromptResponse
}

internal object MascotAnswerRules {
    /**
     * 规范化单个问题的答案；非法返回 null。
     * - 多选：JSON 字符串数组，元素必须全部在选项内且不重复；规范为选项原顺序的 JSON。
     * - 单选：必须是选项原值；开启 freeForm 时可填自定义文本。
     * - 无选项：freeForm 文本，自动去掉首尾空白。
     */
    fun normalize(question: MascotPromptQuestion, raw: String?): String? {
        if (raw == null || raw.indexOf('\u0000') >= 0 || raw.length > MascotTiming.ANSWER_MAX_CHARS) return null
        if (question.multiSelect) {
            if (question.choices.isEmpty() || question.freeForm) return null
            val parsed = parseStringArray(raw) ?: return null
            if (parsed.isEmpty()) return null
            val byValue = question.choices.associateBy { it.value }
            val selected = LinkedHashSet<String>()
            for (value in parsed) {
                if (value !in byValue || !selected.add(value)) return null
            }
            return Json.write(question.choices.map { it.value }.filter { it in selected })
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (question.choices.isNotEmpty()) {
            val exact = question.choices.firstOrNull { it.value == raw }?.value
                ?: question.choices.firstOrNull { it.value == trimmed }?.value
            if (exact != null) return exact
            return if (question.freeForm) trimmed else null
        }
        return if (question.freeForm) trimmed else null
    }

    fun parseStringArray(raw: String): List<String>? {
        val parsed = try {
            Json.parse(raw) as? List<*>
        } catch (_: Exception) {
            null
        } ?: return null
        val out = ArrayList<String>(parsed.size)
        for (item in parsed) {
            val value = item as? String ?: return null
            if (value.isEmpty() || value.length > SESSION_CHOICE_MAX_CHARS || value.indexOf('\u0000') >= 0) return null
            out.add(value)
        }
        return out
    }

    /** 会话澄清的选项上限沿用 Node/Desktop 的 8000 字符；工具反问另有 120 字符上限。 */
    private const val SESSION_CHOICE_MAX_CHARS = 8_000

}
