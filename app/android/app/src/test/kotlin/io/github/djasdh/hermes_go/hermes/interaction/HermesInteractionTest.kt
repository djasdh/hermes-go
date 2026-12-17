package io.github.djasdh.hermes_go.hermes.interaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesInteractionTest {
    private val epoch = "11111111-1111-4111-8111-111111111111"

    private fun questions(vararg texts: String): List<Map<String, Any?>> =
        texts.mapIndexed { index, text ->
            mapOf(
                "qid" to "q$index",
                "question" to text,
                "choices" to listOf("A", "B"),
                "freeForm" to false,
                "multiSelect" to false,
            )
        }

    private fun approvalPrompt(
        choices: List<String> = listOf("once", "deny"),
        promptId: String = "p1",
        generation: Long? = 3L,
        requestId: String? = "srv-1",
        approvalKind: Any? = null,
        needsReview: Boolean = false,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "approval",
        "approvalKind" to approvalKind,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "session_id" to "s1",
        "choices" to choices,
        "needsReview" to needsReview,
        "freeForm" to false,
        "multiSelect" to false,
        "questions" to emptyList<Any?>(),
        "command" to "curl -H 'Authorization: Bearer secret' https://example.invalid",
        "description" to "secret-token-description",
    ) + extra

    private fun clarifyPrompt(
        choices: List<String> = listOf("A", "B"),
        promptId: String = "c1",
        generation: Long? = 4L,
        requestId: String? = null,
        question: String = "Choose target?",
        questions: List<Map<String, Any?>>? = null,
        freeForm: Boolean = choices.isEmpty(),
        needsReview: Boolean = false,
        multiSelect: Boolean = false,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "clarify",
        "approvalKind" to null,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "session_id" to "s1",
        "choices" to choices,
        "freeForm" to freeForm,
        "needsReview" to needsReview,
        "multiSelect" to multiSelect,
        "questions" to (questions ?: listOf(
            mapOf(
                "qid" to promptId,
                "question" to question,
                "choices" to choices,
                "freeForm" to freeForm,
                "multiSelect" to multiSelect,
            ),
        )),
    ) + extra

    @Test
    fun parsesExplicitApprovalAndBuildsDesktopAnswerForLockScreen() {
        val request = HermesInteraction.fromPrompt(approvalPrompt())!!
        assertEquals("s1", request.sessionId)
        assertEquals(3L, request.generation)
        assertEquals("p1", request.promptId)
        assertEquals("srv-1", request.requestId)
        assertEquals("approval", request.kind)
        assertEquals(listOf("once", "deny"), request.choices)
        assertFalse(request.freeForm)
        assertFalse(request.needsReview)
        assertTrue(request.text.isNotBlank())
        assertFalse(request.text.contains("curl"))
        assertFalse(request.text.contains("secret"))
        assertFalse(request.toString().contains("secret"))

        val params = request.answerParams("once", profile = "work", epoch = epoch)!!
        assertEquals(
            mapOf(
                "session_id" to "s1",
                "execution_generation" to 3L,
                "prompt_id" to "p1",
                "requestId" to "srv-1",
                "kind" to "approval",
                "answer" to "once",
                "profile" to "work",
                "epoch" to epoch,
            ),
            params,
        )
        assertNull(request.answerParams("always", profile = "work", epoch = epoch))
        assertNull(request.answerParams("once ", profile = "work", epoch = epoch))
        assertNull(request.answerParams("", profile = "work", epoch = epoch))
        assertNull(request.answerParams("x".repeat(16385), profile = "work", epoch = epoch))
    }

    @Test
    fun approvalUsesNodeReviewAndKindFlagsWithoutRevalidatingRawEvents() {
        val longLived = HermesInteraction.fromPrompt(
            approvalPrompt(choices = listOf("once", "deny", "session", "always"), needsReview = true),
        )!!
        assertTrue(longLived.needsReview)
        assertEquals("once", longLived.answerParams("once", profile = "work", epoch = epoch)!!["answer"])
        assertNull(longLived.answerParams("root", profile = "work", epoch = epoch))

        val access = HermesInteraction.fromPrompt(
            approvalPrompt(approvalKind = "access", choices = listOf("deny"), needsReview = true),
        )!!
        assertEquals("请求访问文件夹", access.text)
        assertEquals("access", access.approvalKind)
        assertEquals("deny", access.answerParams("deny", profile = "work", epoch = epoch)!!["answer"])

        val network = HermesInteraction.fromPrompt(
            approvalPrompt(approvalKind = "network", choices = listOf("deny"), needsReview = true),
        )!!
        assertEquals("请求访问网络", network.text)
        assertEquals("network", network.approvalKind)

        val edited = HermesInteraction.fromPrompt(
            approvalPrompt(extra = mapOf("edit" to mapOf("text" to "x"))),
        )!!
        assertTrue(edited.edited)
    }

    @Test
    fun simpleClarifyUsesExplicitChoicesFreeFormAndQuestions() {
        val chosen = HermesInteraction.fromPrompt(clarifyPrompt())!!
        assertEquals("clarify", chosen.kind)
        assertEquals(4L, chosen.generation)
        assertEquals(listOf("A", "B"), chosen.choices)
        assertFalse(chosen.freeForm)
        assertFalse(chosen.needsReview)
        assertTrue(chosen.text.contains("Choose target?"))
        assertEquals(1, chosen.questions.size)

        val reply = chosen.answerParams("B", profile = "work", epoch = epoch)!!
        assertEquals("B", reply["answer"])
        assertEquals("clarify", reply["kind"])
        assertEquals("c1", reply["prompt_id"])
        assertEquals(null, reply["requestId"])
        assertEquals("work", reply["profile"])
        assertEquals(epoch, reply["epoch"])
        assertNull(chosen.answerParams("C", profile = "work", epoch = epoch))

        val open = HermesInteraction.fromPrompt(clarifyPrompt(choices = emptyList()))!!
        assertTrue(open.freeForm)
        assertEquals(emptyList<String>(), open.choices)
        assertEquals("任意文本", open.answerParams("任意文本", profile = "work", epoch = epoch)!!["answer"])
        assertEquals("", open.answerParams("", profile = "work", epoch = epoch)!!["answer"])
        assertNull(open.answerParams("   ", profile = "work", epoch = epoch))
    }

    @Test
    fun complexClarifyNeverProducesLockScreenAnswer() {
        val reviewed = HermesInteraction.fromPrompt(
            clarifyPrompt(needsReview = true),
        )!!
        assertTrue(reviewed.needsReview)
        assertNull(reviewed.answerParams("A", profile = "work", epoch = epoch))

        val multi = HermesInteraction.fromPrompt(
            clarifyPrompt(multiSelect = true),
        )!!
        assertTrue(multi.multiSelect)
        assertNull(multi.answerParams("A", profile = "work", epoch = epoch))
        assertNull(multi.answerParams("[\"A\",\"B\"]", profile = "work", epoch = epoch))

        val multiQuestion = HermesInteraction.fromPrompt(
            clarifyPrompt(questions = questions("第一题？", "第二题？")),
        )!!
        assertTrue(multiQuestion.text.contains("第一题？"))
        assertTrue(multiQuestion.text.contains("第二题？"))
        assertNull(multiQuestion.answerParams("A", profile = "work", epoch = epoch))
    }

    @Test
    fun fromPromptRequiresExplicitNodeFieldsAndRejectsMalformedProjections() {
        assertNull(HermesInteraction.fromPrompt(emptyMap()))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "needsReview"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "freeForm"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "multiSelect"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "questions"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "choices"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "kind"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "session_id"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("kind" to "approval.settled")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("execution_generation" to "3")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("execution_generation" to -1)))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("requestId" to "")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("prompt_id" to 123)))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("choices" to listOf("once", 1))))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("approvalKind" to 42)))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("needsReview" to "false")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("requestId" to null, "execution_generation" to null)))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt(question = " ")))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt(question = "问题\u0000")))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt(questions = emptyList())))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt(questions = listOf(mapOf("qid" to "q1")))))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt() + mapOf("prompt_id" to "x".repeat(513))))
    }
}
