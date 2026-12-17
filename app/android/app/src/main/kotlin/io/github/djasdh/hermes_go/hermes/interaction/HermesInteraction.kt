package io.github.djasdh.hermes_go.hermes.interaction

import org.json.JSONArray
import kotlin.math.floor

/**
 * 一条等待用户处理的 Hermes 交互（审批或澄清）的展示投影。
 *
 * 输入是 Node Bridge 会话状态 `prompts` 中的单条投影：
 * `{kind, approvalKind, prompt_id, requestId, execution_generation, choices, session_id, ...}`。
 * 回复统一走 `desktop.answer`，参数沿用旧 `respondInteraction` 字段并附带 `profile` 与 `epoch`。
 * 实例只保存安全字段；原始 command/description/path/host 等敏感内容不会进入 [text]。
 */
internal class HermesInteraction private constructor(
    val sessionId: String,
    val generation: Long?,
    val promptId: String,
    val requestId: String?,
    /** `approval` 或 `clarify`。 */
    val kind: String,
    /** 可展示的通知摘要；审批不会包含原始 command/敏感文本。 */
    val text: String,
    /** 协议给出的原始选项值（不裁剪、不改写，例如保留 `(Recommended)` 后缀）。 */
    val choices: List<String>,
    /** 是否允许任意文本回答（无选项的 clarify 为 true；审批恒为 false）。 */
    val freeForm: Boolean,
    /** 复杂/批量/多选/长期授权等必须进入应用查看并处理的交互。 */
    val needsReview: Boolean,
    /** 结构化 UI 数据；审批为空，澄清按问题顺序给出。 */
    val questions: List<Question>,
    /** 单题多选时与 [choices] 对应；结构化多题请看 [questions]。 */
    val multiSelect: Boolean,
    /** 重连回放里服务端已经锁定的答案（qid → 原值或 null=跳过）。 */
    val lockedAnswers: Map<String, String?>,
    /** 审批的展示分类（command/access/network）；非审批为空。 */
    val approvalKind: String?,
    /** 审批带编辑内容时必须进入应用查看，不在通知里给一次性按钮。 */
    val edited: Boolean,
    private val origin: Origin,
) {
    data class Question(
        val qid: String,
        val question: String,
        val choices: List<String>,
        val freeForm: Boolean,
        val multiSelect: Boolean,
    )

    private enum class Origin { EVENT, SERVER }

    /**
     * 校验并构造统一 `desktop.answer` 参数。
     *
     * - 审批：answer 必须是协议实际提供的选项之一；绝不自行补出 `always` 等权限。
     * - 澄清单题：有选项时限定在选项内；开放题允许任意文本（空串表示跳过）。
     * - 结构化 `answers`：批量澄清必须覆盖全部问题；canonical 单题只接受对应 qid。
     */
    fun answerParams(
        answer: String,
        answers: Map<String, String?>? = null,
        reason: String? = null,
        profile: String = "default",
        epoch: Any? = null,
    ): Map<String, Any?>? {
        if (answer.length > MAX_ANSWER_CHARS || answer.indexOf('\u0000') >= 0) return null
        if (answers != null) {
            if (kind != KIND_CLARIFY || answers.isEmpty()) return null
            return when (origin) {
                Origin.EVENT -> {
                    if (questions.size != 1 || answers.size != 1) return null
                    val question = questions.first()
                    val entry = answers.entries.first()
                    if (entry.key != question.qid && entry.key != promptId) return null
                    val value = entry.value ?: return null
                    if (!validAnswer(question, value, allowEmptySkip = true)) return null
                    baseParams(answer, profile, epoch) + mapOf("answers" to linkedMapOf(entry.key to value))
                }
                Origin.SERVER -> {
                    if (requestId == null || questions.isEmpty()) return null
                    if (answers.size != questions.size) return null
                    val byId = questions.associateBy { it.qid }
                    val result = LinkedHashMap<String, String>()
                    for ((qid, rawValue) in answers) {
                        val value = rawValue ?: return null
                        val question = byId[qid] ?: return null
                        if (!validAnswer(question, value, allowEmptySkip = true)) return null
                        result[qid] = value
                    }
                    baseParams(answer, profile, epoch) + mapOf("answers" to result)
                }
            }
        }

        val reasonOut: String? = when (kind) {
            KIND_APPROVAL -> {
                if (answer.isEmpty() || answer !in choices) return null
                if (origin == Origin.SERVER && answer == "deny" && !reason.isNullOrBlank()) reason.trim() else null
            }
            KIND_CLARIFY -> {
                if (questions.size != 1) return null
                val question = questions.first()
                if (!validAnswer(question, answer, allowEmptySkip = true)) return null
                null
            }
            else -> return null
        }
        val params = baseParams(answer, profile, epoch)
        if (reasonOut != null) params["reason"] = reasonOut
        return params
    }

    private fun baseParams(answer: String, profile: String, epoch: Any?): LinkedHashMap<String, Any?> =
        linkedMapOf(
            "session_id" to sessionId,
            "execution_generation" to generation,
            "prompt_id" to promptId,
            "requestId" to requestId,
            "kind" to kind,
            "answer" to answer,
            "profile" to profile,
            "epoch" to epoch,
        )

    override fun toString(): String =
        "HermesInteraction(kind=$kind, sessionId=$sessionId, promptId=$promptId, requestId=$requestId, generation=$generation)"

    companion object {
        private const val KIND_APPROVAL = "approval"
        private const val KIND_CLARIFY = "clarify"
        private const val MAX_ID_CHARS = 512
        private const val MAX_CHOICE_CHARS = 8000
        private const val MAX_QUESTION_CHARS = 32768
        private const val MAX_TEXT_CHARS = 240
        private const val MAX_ANSWER_CHARS = 16384
        private const val MAX_CHOICES = 64
        private const val MAX_QUESTIONS = 16

        private val APPROVAL_CHOICES = setOf("once", "session", "always", "deny")

        /**
         * 解析 Node 会话状态 `prompts` 中的单条投影。
         *
         * `requestId` 非空表示真实传输层 server request；为空表示 canonical 交互。
         * 两种来源都保持各自的校验边界，不把传输层编号当作 canonical prompt id。
         */
        fun fromPrompt(raw: Map<String, Any?>): HermesInteraction? {
            val kind = when (val value = raw["kind"]) {
                KIND_APPROVAL, KIND_CLARIFY -> value
                else -> return null
            }
            val sessionId = (raw["session_id"] as? String)?.takeIf(::validId) ?: return null
            val promptId = (raw["prompt_id"] as? String)?.takeIf(::validId) ?: return null
            val requestId = when (val value = raw["requestId"]) {
                null -> null
                is String -> value.takeIf(::validId) ?: return null
                else -> return null
            }
            val generation = when (val value = raw["execution_generation"]) {
                null -> null
                else -> asLong(value)?.takeIf { it >= 0 } ?: return null
            }

            val payload = linkedMapOf<String, Any?>()
            for ((key, value) in raw) if (key is String) payload[key] = value
            payload["session_id"] = sessionId
            payload["prompt_id"] = promptId
            payload["execution_generation"] = generation

            return when (kind) {
                KIND_APPROVAL -> if (requestId == null) {
                    if (generation == null) return null
                    val approvalKind = raw["approvalKind"] as? String
                    parseCanonicalApproval(sessionId, generation, promptId, payload, approvalKind)
                } else {
                    val rawApprovalKind = raw["approvalKind"]
                    if (rawApprovalKind != null && rawApprovalKind !is String) return null
                    if (rawApprovalKind is String) payload["kind"] = rawApprovalKind else payload.remove("kind")
                    payload["request_id"] = promptId
                    parseServerApproval(sessionId, requestId, payload)
                }
                else -> if (requestId == null) {
                    if (generation == null) return null
                    parseCanonicalClarify(sessionId, generation, promptId, payload)
                } else {
                    payload.remove("kind")
                    payload["request_id"] = promptId
                    parseServerClarify(sessionId, requestId, payload)
                }
            }
        }

        private fun parseCanonicalApproval(
            sessionId: String,
            generation: Long,
            promptId: String,
            payload: Map<String, Any?>,
            approvalKind: String?,
        ): HermesInteraction? {
            val choices = parseApprovalChoices(payload) ?: return null
            val hasEdit = payload["edit"] != null
            val needsReview = choices.any { it != "once" && it != "deny" } || hasEdit
            return HermesInteraction(
                sessionId = sessionId,
                generation = generation,
                promptId = promptId,
                requestId = null,
                kind = KIND_APPROVAL,
                text = "请求授权执行敏感操作",
                choices = choices,
                freeForm = false,
                needsReview = needsReview,
                questions = emptyList(),
                multiSelect = false,
                lockedAnswers = emptyMap(),
                approvalKind = approvalKind,
                edited = hasEdit,
                origin = Origin.EVENT,
            )
        }

        private fun parseCanonicalClarify(
            sessionId: String,
            generation: Long,
            promptId: String,
            payload: Map<String, Any?>,
        ): HermesInteraction? {
            val rawQuestions = payload["questions"]
            val questions = if (rawQuestions != null) {
                parseQuestions(rawQuestions) ?: return null
            } else {
                listOf(parseCanonicalQuestion(payload, promptId) ?: return null)
            }
            val locked = parseLockedAnswers(payload["answers"], questions) ?: return null
            val first = questions.first()
            val needsReview = questions.size > 1 || questions.any { it.multiSelect }
            return HermesInteraction(
                sessionId = sessionId,
                generation = generation,
                promptId = promptId,
                requestId = null,
                kind = KIND_CLARIFY,
                text = summarize(questions.joinToString(" · ") { it.question.trim() }),
                choices = first.choices,
                freeForm = first.freeForm,
                needsReview = needsReview,
                questions = questions,
                multiSelect = first.multiSelect,
                lockedAnswers = locked,
                approvalKind = null,
                edited = false,
                origin = Origin.EVENT,
            )
        }

        private fun parseCanonicalQuestion(payload: Map<String, Any?>, promptId: String): Question? {
            val question = payload["question"] as? String ?: return null
            if (!validQuestionText(question)) return null
            val choices = when (val rawChoices = payload["choices"]) {
                null -> emptyList()
                else -> parseChoices(rawChoices) ?: return null
            }
            val multi = when (val rawMulti = payload["multi_select"]) {
                null -> false
                is Boolean -> rawMulti
                else -> return null
            }
            return Question(
                qid = promptId,
                question = question,
                choices = choices,
                freeForm = choices.isEmpty(),
                multiSelect = multi && choices.isNotEmpty(),
            )
        }

        private fun parseServerApproval(
            sessionId: String,
            requestId: String,
            params: Map<String, Any?>,
        ): HermesInteraction? {
            val promptId = (params["request_id"] as? String)?.takeIf(::validId) ?: return null
            val choices = parseApprovalChoices(params) ?: return null
            val cardKind = when (val rawKind = params["kind"]) {
                null -> "command"
                is String -> when (rawKind) {
                    "command", "access", "network" -> rawKind
                    else -> return null
                }
                else -> return null
            }
            when (cardKind) {
                "access" -> {
                    val path = params["path"] as? String ?: return null
                    if (path.isBlank() || path.length > MAX_QUESTION_CHARS) return null
                }
                "network" -> {
                    val host = params["host"] as? String ?: return null
                    if (host.isBlank() || host.length > MAX_QUESTION_CHARS) return null
                }
            }
            val hasEdit = params["edit"] != null
            val needsReview = choices.any { it != "once" && it != "deny" } ||
                cardKind != "command" || hasEdit
            val summary = when (cardKind) {
                "access" -> "请求访问文件夹"
                "network" -> "请求访问网络"
                else -> "请求授权执行敏感操作"
            }
            return HermesInteraction(
                sessionId = sessionId,
                generation = null,
                promptId = promptId,
                requestId = requestId,
                kind = KIND_APPROVAL,
                text = summary,
                choices = choices,
                freeForm = false,
                needsReview = needsReview,
                questions = emptyList(),
                multiSelect = false,
                lockedAnswers = emptyMap(),
                approvalKind = cardKind,
                edited = hasEdit,
                origin = Origin.SERVER,
            )
        }

        private fun parseServerClarify(
            sessionId: String,
            requestId: String,
            params: Map<String, Any?>,
        ): HermesInteraction? {
            val questions = parseQuestions(params["questions"]) ?: return null
            val locked = parseLockedAnswers(params["answers"], questions) ?: return null
            val rawPromptId = params["prompt_id"] ?: params["request_id"]
            val promptId = when (rawPromptId) {
                null -> requestId
                is String -> rawPromptId.takeIf(::validId) ?: return null
                else -> return null
            }
            val first = questions.first()
            val needsReview = questions.size > 1 || questions.any { it.multiSelect }
            return HermesInteraction(
                sessionId = sessionId,
                generation = null,
                promptId = promptId,
                requestId = requestId,
                kind = KIND_CLARIFY,
                text = summarize(questions.joinToString(" · ") { it.question.trim() }),
                choices = first.choices,
                freeForm = first.freeForm,
                needsReview = needsReview,
                questions = questions,
                multiSelect = first.multiSelect,
                lockedAnswers = locked,
                approvalKind = null,
                edited = false,
                origin = Origin.SERVER,
            )
        }

        private fun parseQuestions(raw: Any?): List<Question>? {
            val list = raw as? List<*> ?: return null
            if (list.isEmpty() || list.size > MAX_QUESTIONS) return null
            val out = ArrayList<Question>(list.size)
            val seen = HashSet<String>()
            for (entry in list) {
                val map = fields(entry) ?: return null
                val qid = map["qid"] as? String ?: return null
                if (!validId(qid) || !seen.add(qid)) return null
                val question = map["question"] as? String ?: return null
                if (!validQuestionText(question)) return null
                val choices = when (val rawChoices = map["choices"]) {
                    null -> emptyList()
                    else -> parseChoices(rawChoices) ?: return null
                }
                val multi = when (val rawMulti = map["multi_select"]) {
                    null -> false
                    is Boolean -> rawMulti
                    else -> return null
                }
                out.add(
                    Question(
                        qid = qid,
                        question = question,
                        choices = choices,
                        freeForm = choices.isEmpty(),
                        multiSelect = multi && choices.isNotEmpty(),
                    ),
                )
            }
            return out
        }

        private fun parseLockedAnswers(
            raw: Any?,
            questions: List<Question>,
        ): Map<String, String?>? {
            if (raw == null) return emptyMap()
            val map = fields(raw) ?: return null
            val known = questions.mapTo(HashSet()) { it.qid }
            val out = LinkedHashMap<String, String?>()
            for ((qid, value) in map) {
                if (qid !in known) return null
                when (value) {
                    null -> out[qid] = null
                    is String -> {
                        if (value.length > MAX_ANSWER_CHARS || value.indexOf('\u0000') >= 0) return null
                        out[qid] = value
                    }
                    else -> return null
                }
            }
            return out
        }

        private fun parseApprovalChoices(data: Map<String, Any?>): List<String>? {
            val choices = parseChoices(data["choices"]) ?: return null
            if (choices.any { it !in APPROVAL_CHOICES }) return null
            val unrestricted = data["edit"] == null && (data["smart_denied"] ?: false) == false
            return choices.distinct().filter {
                when (it) {
                    "session" -> unrestricted && (data["allow_session"] ?: true) == true
                    "always" -> unrestricted && (data["allow_permanent"] ?: true) == true
                    else -> true
                }
            }.ifEmpty { null }
        }

        private fun parseChoices(raw: Any?): List<String>? {
            val list = raw as? List<*> ?: return null
            if (list.size > MAX_CHOICES) return null
            val out = ArrayList<String>(list.size)
            for (entry in list) {
                if (entry !is String) return null
                if (entry.isBlank() || entry.length > MAX_CHOICE_CHARS) return null
                if (entry.indexOf('\u0000') >= 0) return null
                out.add(entry)
            }
            return out
        }

        private fun validAnswer(question: Question, answer: String, allowEmptySkip: Boolean): Boolean {
            if (answer.length > MAX_ANSWER_CHARS || answer.indexOf('\u0000') >= 0) return false
            if (answer.isEmpty()) return allowEmptySkip
            if (answer.isBlank()) return false
            if (question.multiSelect) {
                if (question.choices.isNotEmpty() && answer in question.choices) return true
                val parsed = parseJsonStringArray(answer) ?: return false
                if (parsed.size != parsed.toSet().size) return false
                if (question.choices.isNotEmpty() && parsed.any { it !in question.choices }) return false
                return true
            }
            if (question.choices.isNotEmpty()) return answer in question.choices
            return question.freeForm
        }

        private fun parseJsonStringArray(raw: String): List<String>? {
            return try {
                val array = JSONArray(raw)
                val out = ArrayList<String>(array.length())
                for (index in 0 until array.length()) {
                    val value = array.get(index)
                    if (value !is String) return null
                    if (value.isEmpty() || value.length > MAX_CHOICE_CHARS || value.indexOf('\u0000') >= 0) return null
                    out.add(value)
                }
                out
            } catch (_: Exception) {
                null
            }
        }

        private fun validQuestionText(question: String): Boolean =
            question.isNotBlank() && question.length <= MAX_QUESTION_CHARS && question.indexOf('\u0000') < 0

        private fun validId(value: String): Boolean =
            value.isNotBlank() && value.length <= MAX_ID_CHARS && value.indexOf('\u0000') < 0

        private fun summarize(value: String): String {
            if (value.length <= MAX_TEXT_CHARS) return value
            var end = MAX_TEXT_CHARS - 1
            if (end > 0 && value[end - 1].isHighSurrogate()) end -= 1
            return value.substring(0, end) + "…"
        }

        private fun asLong(value: Any?): Long? = when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            is Float -> integralLong(value.toDouble())
            is Double -> integralLong(value)
            else -> null
        }

        private fun integralLong(value: Double): Long? {
            if (!value.isFinite() || value != floor(value)) return null
            if (value < Long.MIN_VALUE.toDouble() || value > Long.MAX_VALUE.toDouble()) return null
            return value.toLong()
        }

        private fun fields(value: Any?): Map<String, Any?>? {
            val map = value as? Map<*, *> ?: return null
            val out = LinkedHashMap<String, Any?>(map.size)
            for ((key, entry) in map) {
                if (key !is String) return null
                out[key] = entry
            }
            return out
        }
    }
}
