package io.github.djasdh.hermes_go.hermes.interaction

import org.json.JSONArray
import kotlin.math.floor

/**
 * 一条等待用户处理的 Hermes 交互（审批或澄清）。
 *
 * 兼容官方 Gateway 的两条真实路径：
 * - canonical 事件流：`gateway.event` 中的 `approval.request` / `clarify.request`，
 *   通过 `gateway.request` 调用 `approval.respond` / `clarify.respond` 回复；
 * - server→client 请求：`gateway.server_request` 中的
 *   `{requestId, method:"approval"|"clarify", params}`，通过 `gateway.respond` 回复。
 *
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
     * 校验并构造一次回复。
     *
     * - 审批：answer 必须是协议实际提供的选项之一；绝不自行补出 `always` 等权限。
     * - 澄清单题：有选项时限定在选项内；开放题允许任意文本（空串表示跳过）。
     * - 批量澄清（多题）：单字符串无法可靠映射到多个 qid，返回 null；
     *   请使用 [respondAnswers] 或逐题 [respondLock]。
     */
    fun respond(answer: String, reason: String? = null): Pair<String, Map<String, Any?>>? {
        if (answer.length > MAX_ANSWER_CHARS || answer.indexOf('\u0000') >= 0) return null
        return when (kind) {
            KIND_APPROVAL -> respondApproval(answer, reason)
            KIND_CLARIFY -> respondClarify(answer)
            else -> null
        }
    }

    /**
     * 复杂反问的结构化一次性回执：`qid -> 答案`，值为 null 表示跳过该题。
     *
     * server 路径会构造 `gateway.respond` 的 `{answers: {qid: value}}`；
     * canonical 单题可传 `{qid 或 promptId: 答案}`。未知 qid、非法选项、超长答案均拒绝。
     */
    fun respondAnswers(answers: Map<String, String?>): Pair<String, Map<String, Any?>>? {
        if (kind != KIND_CLARIFY || answers.isEmpty()) return null
        if (origin == Origin.EVENT) {
            if (questions.size != 1) return null
            val question = questions.first()
            if (answers.size != 1) return null
            val entry = answers.entries.first()
            if (entry.key != question.qid && entry.key != promptId) return null
            return respond(entry.value ?: "")
        }

        val request = requestId ?: return null
        val byId = questions.associateBy { it.qid }
        val result = LinkedHashMap<String, Any?>()
        for ((qid, raw) in answers) {
            val question = byId[qid] ?: return null
            if (raw != null && !validAnswer(question, raw, allowEmptySkip = true)) return null
            result[qid] = raw
        }
        return "gateway.respond" to mapOf(
            "requestId" to request,
            "result" to mapOf("answers" to result),
        )
    }

    /**
     * 结构化多选回执：仅适用于单题澄清。多选会序列化为协议要求的 JSON 字符串数组；
     * 单选传入 0/1 个值。所有值都必须是题目实际给出的选项。
     */
    fun respondSelection(selected: List<String>): Pair<String, Map<String, Any?>>? {
        if (kind != KIND_CLARIFY) return null
        val question = questions.singleOrNull() ?: return null
        if (!question.multiSelect) {
            if (selected.isEmpty()) return respond("")
            if (selected.size != 1) return null
            return respond(selected[0])
        }
        if (selected.size > question.choices.size) return null
        if (selected.toSet().size != selected.size) return null
        if (question.choices.isNotEmpty() && selected.any { it !in question.choices }) return null
        if (selected.any { it.isEmpty() || it.length > MAX_CHOICE_CHARS || it.indexOf('\u0000') >= 0 }) return null
        return respond(encodeStringArray(selected))
    }

    /**
     * 批量澄清逐题锁定（官方 `clarify.lock`），answer 为 null 表示跳过该题。
     * 仅支持 server→client 的批量澄清；最后一题锁定后由服务端自行结算。
     */
    fun respondLock(questionId: String, answer: String?): Pair<String, Map<String, Any?>>? {
        if (kind != KIND_CLARIFY || origin != Origin.SERVER) return null
        val request = requestId ?: return null
        val question = questions.firstOrNull { it.qid == questionId } ?: return null
        if (answer != null && !validAnswer(question, answer, allowEmptySkip = true)) return null
        return "gateway.request" to mapOf(
            "method" to "clarify.lock",
            "params" to mapOf(
                "request_id" to request,
                "question_id" to questionId,
                "answer" to answer,
            ),
        )
    }

    /** 是否被对应的 `approval.settled` / `clarify.settled` 事件结算。 */
    fun matchesSettled(event: Map<String, Any?>): Boolean {
        val type = event["type"] as? String ?: return false
        val expectedType = when (kind) {
            KIND_APPROVAL -> "approval.settled"
            KIND_CLARIFY -> "clarify.settled"
            else -> return false
        }
        if (type != expectedType) return false
        val payload = fields(event["payload"]) ?: return false
        val settledPrompt = payload["prompt_id"] as? String ?: return false
        if (settledPrompt != promptId || !validId(settledPrompt)) return false

        val envelopeSession = event["session_id"]
        val payloadSession = payload["session_id"]
        if (envelopeSession == null && payloadSession == null) return false
        if (envelopeSession != null) {
            if (envelopeSession !is String || envelopeSession != sessionId) return false
        }
        if (payloadSession != null) {
            if (payloadSession !is String || payloadSession != sessionId) return false
        }

        val envelopeGen = when (val raw = event["execution_generation"]) {
            null -> null
            else -> asLong(raw) ?: return false
        }
        val payloadGen = when (val raw = payload["execution_generation"]) {
            null -> null
            else -> asLong(raw) ?: return false
        }
        if (envelopeGen != null && payloadGen != null && envelopeGen != payloadGen) return false
        val eventGen = envelopeGen ?: payloadGen
        if (generation != null && (eventGen == null || eventGen != generation)) return false
        return true
    }

    override fun toString(): String =
        "HermesInteraction(kind=$kind, sessionId=$sessionId, promptId=$promptId, requestId=$requestId, generation=$generation)"

    private fun respondApproval(answer: String, reason: String?): Pair<String, Map<String, Any?>>? {
        if (answer.isEmpty() || answer !in choices) return null
        return when (origin) {
            Origin.EVENT -> {
                val expectedGeneration = generation ?: return null
                "gateway.request" to mapOf(
                    "method" to "approval.respond",
                    "params" to mapOf(
                        "session_id" to sessionId,
                        "execution_generation" to expectedGeneration,
                        "prompt_id" to promptId,
                        "choice" to answer,
                    ),
                )
            }
            Origin.SERVER -> {
                val request = requestId ?: return null
                "gateway.respond" to mapOf(
                    "requestId" to request,
                    "result" to buildMap {
                        put("choice", answer)
                        if (answer == "deny" && !reason.isNullOrBlank()) put("reason", reason.trim())
                    },
                )
            }
        }
    }

    private fun respondClarify(answer: String): Pair<String, Map<String, Any?>>? {
        return when (origin) {
            Origin.EVENT -> {
                // canonical 事件一次只承载一个 clarify 问题，协议只接受单字符串答案。
                if (questions.size != 1) return null
                val question = questions.first()
                if (!validAnswer(question, answer, allowEmptySkip = true)) return null
                val expectedGeneration = generation ?: return null
                "gateway.request" to mapOf(
                    "method" to "clarify.respond",
                    "params" to mapOf(
                        "session_id" to sessionId,
                        "execution_generation" to expectedGeneration,
                        "prompt_id" to promptId,
                        "answer" to answer,
                    ),
                )
            }
            Origin.SERVER -> {
                // 批量的多个 qid 不能由一个字符串安全推断，必须走结构化回执。
                if (questions.size != 1) return null
                val question = questions.first()
                if (!validAnswer(question, answer, allowEmptySkip = true)) return null
                val request = requestId ?: return null
                "gateway.respond" to mapOf(
                    "requestId" to request,
                    "result" to mapOf("answers" to mapOf(question.qid to answer)),
                )
            }
        }
    }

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
         * 解析整条 GatewayEvent（`gateway.event` 的 data）。
         * 只接受官方 canonical 的 `approval.request` / `clarify.request`。
         */
        fun fromEvent(event: Map<String, Any?>): HermesInteraction? {
            val type = event["type"] as? String ?: return null
            val expectedKind = when (type) {
                "approval.request" -> KIND_APPROVAL
                "clarify.request" -> KIND_CLARIFY
                else -> return null
            }
            val payload = fields(event["payload"]) ?: return null
            when (val payloadKind = payload["kind"]) {
                null -> Unit
                is String -> if (payloadKind != expectedKind) return null
                else -> return null
            }

            val envelopeSession = event["session_id"]
            val payloadSession = payload["session_id"]
            val sessionId = when {
                envelopeSession != null -> envelopeSession as? String ?: return null
                payloadSession != null -> payloadSession as? String ?: return null
                else -> return null
            }
            if (!validId(sessionId)) return null
            if (payloadSession != null) {
                val nested = payloadSession as? String ?: return null
                if (nested != sessionId) return null
            }

            val envelopeGen = when (val raw = event["execution_generation"]) {
                null -> null
                else -> asLong(raw) ?: return null
            }
            val payloadGen = when (val raw = payload["execution_generation"]) {
                null -> null
                else -> asLong(raw) ?: return null
            }
            if (envelopeGen != null && payloadGen != null && envelopeGen != payloadGen) return null
            val generation = envelopeGen ?: payloadGen ?: return null
            if (generation < 0) return null

            val promptId = (payload["prompt_id"] as? String)?.takeIf(::validId) ?: return null

            // canonical 事件不是 server→client 请求帧：即使信封/载荷带了 request_id，
            // 回复也必须走 gateway.request 的 approval.respond / clarify.respond，
            // 所以 requestId 只用于 server 路径，canonical 一律为 null。
            when (val rawRequestId = payload["request_id"] ?: event["request_id"]) {
                null -> Unit
                is String -> if (!validId(rawRequestId)) return null
                else -> return null
            }

            return when (expectedKind) {
                KIND_APPROVAL -> parseCanonicalApproval(sessionId, generation, promptId, payload)
                else -> parseCanonicalClarify(sessionId, generation, promptId, payload)
            }
        }

        /**
         * 解析 `gateway.server_request` 的 data：`{requestId, method, params}`。
         *
         * 官方 ServerRequestMap 的真实方法是 `approval` / `clarify`（不是事件名
         * `approval.request` / `clarify.request`）；未知方法（sudo、secret、设备请求等）安全忽略。
         */
        fun fromServer(data: Map<String, Any?>): HermesInteraction? {
            val requestId = (data["requestId"] as? String)?.takeIf(::validId) ?: return null
            val method = data["method"] as? String ?: return null
            val kind = when (method) {
                "approval" -> KIND_APPROVAL
                "clarify" -> KIND_CLARIFY
                else -> return null
            }
            val params = fields(data["params"]) ?: return null
            val sessionId = (params["session_id"] as? String)?.takeIf(::validId) ?: return null
            return when (kind) {
                KIND_APPROVAL -> parseServerApproval(sessionId, requestId, params)
                else -> parseServerClarify(sessionId, requestId, params)
            }
        }

        private fun parseCanonicalApproval(
            sessionId: String,
            generation: Long,
            promptId: String,
            payload: Map<String, Any?>,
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

        private fun encodeStringArray(values: List<String>): String {
            val array = JSONArray()
            for (value in values) array.put(value)
            return array.toString()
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
