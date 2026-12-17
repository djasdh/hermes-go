package io.github.djasdh.hermes_go.hermes.interaction

import kotlin.math.floor

/**
 * 一条等待用户处理的交互的锁屏展示投影。
 *
 * Node 会话状态已经给出业务判定：`needsReview/freeForm/multiSelect/choices/questions`。
 * Kotlin 只校验锁屏按钮可发送的单条决定并生成统一 `desktop.answer` 参数；
 * 复杂批量交互一律只提供“打开应用”。
 */
internal class HermesInteraction private constructor(
    val sessionId: String,
    val generation: Long?,
    val promptId: String,
    val requestId: String?,
    /** `approval` 或 `clarify`。 */
    val kind: String,
    /** 可展示的通知摘要；不包含原始 command/description/path/host 等敏感内容。 */
    val text: String,
    /** Node 已整理好的可选项；锁屏只使用其中实际提供的选项。 */
    val choices: List<String>,
    /** Node 给出的开放文本标记。 */
    val freeForm: Boolean,
    /** Node 给出的“必须进入应用处理”标记。 */
    val needsReview: Boolean,
    /** Node 给出的多选标记。 */
    val multiSelect: Boolean,
    /** Node 给出的问题文本（仅用于展示摘要）。 */
    val questions: List<String>,
    /** 审批展示分类（command/access/network 等）；非审批为空。 */
    val approvalKind: String?,
    /** 审批带编辑内容时不在通知里给一次性按钮。 */
    val edited: Boolean,
) {
    /**
     * 校验锁屏按钮产生的一条简单决定，并构造 `desktop.answer` 参数。
     *
     * 审批只接受 Node choices 中真实存在的选项；澄清只接受非批量单题，
     * 有选项时限定在选项内，开放题才接受文本。批量答案由应用直接发给 Node。
     */
    fun answerParams(answer: String, profile: String, epoch: String): Map<String, Any?>? {
        if (answer.length > MAX_ANSWER_CHARS || answer.indexOf('\u0000') >= 0) return null
        when (kind) {
            KIND_APPROVAL -> {
                if (answer.isEmpty() || answer !in choices) return null
            }
            KIND_CLARIFY -> {
                if (needsReview || multiSelect || questions.size != 1) return null
                if (answer.isEmpty()) {
                    if (!freeForm) return null
                } else if (answer.isBlank()) {
                    return null
                } else if (choices.isNotEmpty()) {
                    if (answer !in choices) return null
                } else if (!freeForm) {
                    return null
                }
            }
            else -> return null
        }
        return linkedMapOf(
            "session_id" to sessionId,
            "execution_generation" to generation,
            "prompt_id" to promptId,
            "requestId" to requestId,
            "kind" to kind,
            "answer" to answer,
            "profile" to profile,
            "epoch" to epoch,
        )
    }

    /**
     * 吉祥物反问卡片使用的答案规范化：仅允许单题（含单选多选），复用既有授权边界，
     * 不改变通知/应用内 `answerParams` 的保守规则。多选返回选项原顺序的 JSON 字符串数组。
     */
    fun mascotClarifyAnswer(raw: String): String? {
        if (kind != KIND_CLARIFY) return null
        if (raw.length > MAX_ANSWER_CHARS || raw.indexOf('\u0000') >= 0) return null
        if (multiSelect) {
            if (questions.size != 1 || choices.isEmpty() || freeForm) return null
            val parsed = try {
                io.github.djasdh.hermes_go.phone.Json.parse(raw) as? List<*>
            } catch (_: Exception) {
                null
            } ?: return null
            if (parsed.isEmpty() || parsed.size > choices.size) return null
            val selected = LinkedHashSet<String>()
            for (item in parsed) {
                val value = item as? String ?: return null
                if (value !in choices || !selected.add(value)) return null
            }
            return io.github.djasdh.hermes_go.phone.Json.write(choices.filter { it in selected })
        }
        if (needsReview || questions.size != 1) return null
        if (raw.isEmpty()) return if (freeForm) raw else null
        if (raw.isBlank()) return null
        if (choices.isNotEmpty()) return raw.takeIf { it in choices }
        return raw.takeIf { freeForm }
    }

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

        /**
         * 解析 Node 会话状态 `prompts` 中的一条投影。
         *
         * 只接受 Node 明确给出的展示与锁屏判定字段，不再从原始 request/event 形状推导
         * 批量、多选或锁定答案。
         */
        fun fromPrompt(raw: Map<String, Any?>): HermesInteraction? {
            val kind = raw["kind"] as? String ?: return null
            if (kind != KIND_APPROVAL && kind != KIND_CLARIFY) return null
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
            if (requestId == null && generation == null) return null

            val approvalKind = when (val value = raw["approvalKind"]) {
                null -> null
                is String -> value.takeIf { it.isNotBlank() && it.length <= MAX_ID_CHARS } ?: return null
                else -> return null
            }
            val needsReview = raw["needsReview"] as? Boolean ?: return null
            val freeForm = raw["freeForm"] as? Boolean ?: return null
            val multiSelect = raw["multiSelect"] as? Boolean ?: return null
            val choices = parseChoices(raw["choices"]) ?: return null
            val questions = parseQuestionTexts(raw["questions"]) ?: return null
            if (kind == KIND_CLARIFY && questions.isEmpty()) return null

            val text = when (kind) {
                KIND_APPROVAL -> when (approvalKind) {
                    "access" -> "请求访问文件夹"
                    "network" -> "请求访问网络"
                    else -> "请求授权执行敏感操作"
                }
                else -> summarize(questions.joinToString(" · "))
            }
            return HermesInteraction(
                sessionId = sessionId,
                generation = generation,
                promptId = promptId,
                requestId = requestId,
                kind = kind,
                text = text,
                choices = choices,
                freeForm = freeForm,
                needsReview = needsReview,
                multiSelect = multiSelect,
                questions = questions,
                approvalKind = approvalKind,
                edited = raw["edit"] != null,
            )
        }

        private fun parseChoices(raw: Any?): List<String>? {
            val list = raw as? List<*> ?: return null
            val out = ArrayList<String>(list.size)
            for (entry in list) {
                if (entry !is String) return null
                if (entry.isBlank() || entry.length > MAX_CHOICE_CHARS) return null
                if (entry.indexOf('\u0000') >= 0) return null
                out.add(entry)
            }
            return out
        }

        private fun parseQuestionTexts(raw: Any?): List<String>? {
            val list = raw as? List<*> ?: return null
            val out = ArrayList<String>(list.size)
            for (entry in list) {
                val map = entry as? Map<*, *> ?: return null
                val question = map["question"] as? String ?: return null
                if (!validQuestionText(question)) return null
                out.add(question.trim())
            }
            return out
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
    }
}
