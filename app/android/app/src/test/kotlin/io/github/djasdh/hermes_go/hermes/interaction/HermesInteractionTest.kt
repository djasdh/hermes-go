package io.github.djasdh.hermes_go.hermes.interaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesInteractionTest {
    private fun approvalPrompt(
        choices: List<String> = listOf("once", "deny"),
        promptId: String = "p1",
        generation: Long? = 3L,
        requestId: String? = null,
    ): Map<String, Any?> = mapOf(
        "kind" to "approval",
        "approvalKind" to if (requestId == null) "approval" else null,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to "s1",
        "command" to "curl -H 'Authorization: Bearer secret' https://example.invalid",
        "description" to "secret-token-description",
    )

    private fun clarifyPrompt(
        choices: List<String> = listOf("A", "B"),
        multiSelect: Boolean = false,
        question: String = "Choose target?",
        promptId: String = "c1",
        generation: Long? = 4L,
        requestId: String? = null,
    ): Map<String, Any?> = mapOf(
        "kind" to "clarify",
        "approvalKind" to null,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to "s1",
        "question" to question,
        "multi_select" to multiSelect,
    )

    private fun params(call: Map<String, Any?>): Map<String, Any?> = call

    @Test fun explicitRestrictionsOverrideBroaderChoices() {
        val data = approvalPrompt(listOf("once", "deny", "session", "always"))
        for (flags in listOf(mapOf("allow_session" to false, "allow_permanent" to false), mapOf("smart_denied" to true))) {
            val prompt = HermesInteraction.fromPrompt(data + flags)!!
            assertEquals(listOf("once", "deny"), prompt.choices)
            assertNull(prompt.answerParams("session", profile = "work", epoch = "e1"))
            assertNull(prompt.answerParams("always", profile = "work", epoch = "e1"))
        }
    }

    @Test
    fun parsesCanonicalApprovalWithoutLeakingCommandAndBuildsDesktopAnswerParams() {
        val request = HermesInteraction.fromPrompt(approvalPrompt())!!
        assertEquals("s1", request.sessionId)
        assertEquals(3L, request.generation)
        assertEquals("p1", request.promptId)
        assertNull(request.requestId)
        assertEquals("approval", request.kind)
        assertEquals(listOf("once", "deny"), request.choices)
        assertFalse(request.freeForm)
        assertFalse(request.needsReview)
        assertTrue(request.text.isNotBlank())
        assertFalse(request.text.contains("curl"))
        assertFalse(request.text.contains("secret"))
        assertFalse(request.text.contains("example.invalid"))
        assertFalse(request.toString().contains("secret"))

        val params = request.answerParams("once", profile = "work", epoch = 7L)!!
        assertEquals(
            mapOf(
                "session_id" to "s1",
                "execution_generation" to 3L,
                "prompt_id" to "p1",
                "requestId" to null,
                "kind" to "approval",
                "answer" to "once",
                "profile" to "work",
                "epoch" to 7L,
            ),
            params(params),
        )
        assertNull(request.answerParams("always", profile = "work", epoch = 7L))
        assertNull(request.answerParams("once ", profile = "work", epoch = 7L))
        assertNull(request.answerParams("", profile = "work", epoch = 7L))
        assertNull(request.answerParams("once", answers = mapOf("p1" to "once"), profile = "work", epoch = 7L))
        assertNull(request.answerParams("x".repeat(16385), profile = "work", epoch = 7L))
    }

    @Test
    fun approvalNeedsReviewForLongLivedOrExtraChoicesAndEdit() {
        val longLived = HermesInteraction.fromPrompt(
            approvalPrompt(listOf("once", "deny", "session", "always")),
        )!!
        assertTrue(longLived.needsReview)
        assertNull(longLived.answerParams("root", profile = "work", epoch = "e"))

        val edited = HermesInteraction.fromPrompt(approvalPrompt() + mapOf("edit" to mapOf("text" to "x")))!!
        assertTrue(edited.needsReview)
        assertTrue(edited.edited)
    }

    @Test
    fun parsesCanonicalClarifyAndValidatesChoicesOrFreeText() {
        val chosen = HermesInteraction.fromPrompt(clarifyPrompt())!!
        assertEquals("clarify", chosen.kind)
        assertEquals(4L, chosen.generation)
        assertEquals(listOf("A", "B"), chosen.choices)
        assertFalse(chosen.freeForm)
        assertFalse(chosen.needsReview)
        assertTrue(chosen.text.contains("Choose target?"))
        assertEquals(1, chosen.questions.size)
        assertEquals("qid should default to prompt id", "c1", chosen.questions[0].qid)

        val reply = chosen.answerParams("B", profile = "work", epoch = "e1")!!
        assertEquals("B", reply["answer"])
        assertEquals("clarify", reply["kind"])
        assertEquals("c1", reply["prompt_id"])
        assertEquals(null, reply["requestId"])
        assertEquals("work", reply["profile"])
        assertEquals("e1", reply["epoch"])
        assertNull(chosen.answerParams("C", profile = "work", epoch = "e1"))
        assertEquals(
            "B",
            chosen.answerParams("B", answers = mapOf("c1" to "B"), profile = "work", epoch = "e1")!!["answer"],
        )
        assertEquals(
            mapOf("c1" to "B"),
            chosen.answerParams("B", answers = mapOf("c1" to "B"), profile = "work", epoch = "e1")!!["answers"],
        )
        assertNull(chosen.answerParams("B", answers = mapOf("q1" to "B"), profile = "work", epoch = "e1"))

        val open = HermesInteraction.fromPrompt(clarifyPrompt(choices = emptyList()))!!
        assertTrue(open.freeForm)
        assertEquals(emptyList<String>(), open.choices)
        assertEquals("任意文本", open.answerParams("任意文本", profile = "work", epoch = "e1")!!["answer"])
        assertEquals("", open.answerParams("", profile = "work", epoch = "e1")!!["answer"])
    }

    @Test
    fun canonicalMultiSelectIsStructuredAndNeedsReview() {
        val request = HermesInteraction.fromPrompt(clarifyPrompt(listOf("A", "B"), multiSelect = true))!!
        assertTrue(request.needsReview)
        assertTrue(request.multiSelect)
        val selection = request.answerParams("[\"A\",\"B\"]", profile = "work", epoch = "e1")!!
        assertEquals("[\"A\",\"B\"]", selection["answer"])
        assertNull(request.answerParams("[\"A\",\"C\"]", profile = "work", epoch = "e1"))
        assertNull(request.answerParams("[\"A\",\"A\"]", profile = "work", epoch = "e1"))
        assertNull(request.answerParams("[\"A\",\"C\"]", profile = "work", epoch = "e1"))
    }

    @Test
    fun canonicalBatchQuestionsAreExposedForStructuredUi() {
        val event = clarifyPrompt(question = "unused") + mapOf(
            "questions" to listOf(
                mapOf(
                    "qid" to "q0",
                    "question" to "环境？",
                    "choices" to listOf("staging", "prod"),
                    "multi_select" to false,
                ),
                mapOf(
                    "qid" to "q1",
                    "question" to "需要哪些检查？",
                    "choices" to listOf("lint", "tests"),
                    "multi_select" to true,
                ),
                mapOf("qid" to "q2", "question" to "备注？", "choices" to emptyList<String>()),
            ),
        ) + mapOf("prompt_id" to "batch-1", "execution_generation" to 9L)
        val request = HermesInteraction.fromPrompt(event)!!
        assertEquals(9L, request.generation)
        assertTrue(request.needsReview)
        assertEquals(3, request.questions.size)
        assertEquals("q0", request.questions[0].qid)
        assertFalse(request.questions[0].freeForm)
        assertTrue(request.questions[1].multiSelect)
        assertTrue(request.questions[2].freeForm)
        assertTrue(request.text.contains("环境？"))
        assertTrue(request.text.contains("备注？"))
        assertNull(request.answerParams("staging", profile = "work", epoch = "e"))
        assertNull(request.answerParams("[\"lint\"]", answers = mapOf("q1" to "[\"lint\"]"), profile = "work", epoch = "e"))
    }

    @Test
    fun parsesRealServerApprovalPathAndBuildsDesktopAnswerWithReason() {
        val data = approvalPrompt(
            choices = listOf("once", "session", "always", "deny"),
            promptId = "req-1",
            requestId = "srq-1",
            generation = null,
        ) + mapOf("allow_permanent" to true)
        val request = HermesInteraction.fromPrompt(data)!!
        assertEquals("s1", request.sessionId)
        assertNull(request.generation)
        assertEquals("req-1", request.promptId)
        assertEquals("srq-1", request.requestId)
        assertEquals("approval", request.kind)
        assertTrue(request.needsReview)
        assertTrue(request.text.isNotBlank())
        assertFalse(request.text.contains("curl"))
        assertFalse(request.text.contains("secret"))
        assertEquals(listOf("once", "session", "always", "deny"), request.choices)

        val allow = request.answerParams("session", profile = "work", epoch = 2L)!!
        assertEquals("srq-1", allow["requestId"])
        assertEquals("session", allow["answer"])
        assertFalse(allow.containsKey("reason"))
        assertNull(request.answerParams("root", profile = "work", epoch = 2L))

        val deny = request.answerParams("deny", reason = " 目录不匹配 ", profile = "work", epoch = 2L)!!
        assertEquals("目录不匹配", deny["reason"])
        val denyWithoutReason = request.answerParams("deny", reason = "   ", profile = "work", epoch = 2L)!!
        assertFalse(denyWithoutReason.containsKey("reason"))

        val simple = HermesInteraction.fromPrompt(
            approvalPrompt(promptId = "req-2", requestId = "srq-2", generation = null),
        )!!
        assertFalse(simple.needsReview)
        assertEquals("deny", simple.answerParams("deny", profile = "work", epoch = 2L)!!["answer"])
    }

    @Test
    fun rejectsMalformedOrPrivilegeExpandingApprovals() {
        val base = mapOf(
            "kind" to "approval",
            "prompt_id" to "req-3",
            "requestId" to "srq-3",
            "execution_generation" to null,
            "session_id" to "s1",
        )
        assertNull(HermesInteraction.fromPrompt(base))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "command",
            "choices" to listOf("once", "always", "root"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "access",
            "choices" to listOf("once", "deny"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "network",
            "choices" to listOf("once", "deny"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "approval",
            "choices" to listOf("once", "deny"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to 42,
            "choices" to listOf("once", "deny"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "access",
            "path" to " ", "choices" to listOf("once", "deny"))))
        assertNull(HermesInteraction.fromPrompt(base + mapOf("approvalKind" to "network",
            "host" to "", "choices" to listOf("once", "deny"))))
    }

    @Test
    fun serverClarifySingleAndBatchQuestionsUseUnifiedAnswers() {
        val single = HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "approvalKind" to null,
                "prompt_id" to "srq-c1",
                "requestId" to "srq-c1",
                "execution_generation" to null,
                "choices" to listOf("staging", "prod"),
                "session_id" to "s1",
                "questions" to listOf(
                    mapOf(
                        "qid" to "q0",
                        "question" to "Which environment?",
                        "choices" to listOf("staging", "prod"),
                        "multi_select" to false,
                    ),
                ),
            ),
        )!!
        assertEquals("srq-c1", single.requestId)
        assertEquals("srq-c1", single.promptId)
        assertEquals("clarify", single.kind)
        assertFalse(single.needsReview)
        assertFalse(single.freeForm)
        assertEquals(listOf("staging", "prod"), single.choices)
        val reply = single.answerParams("prod", profile = "work", epoch = 3L)!!
        assertEquals("srq-c1", reply["requestId"])
        assertEquals("prod", reply["answer"])
        assertNull(single.answerParams("dev", profile = "work", epoch = 3L))

        val batch = HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "approvalKind" to null,
                "prompt_id" to "srq-c2",
                "requestId" to "srq-c2",
                "execution_generation" to null,
                "choices" to listOf("staging", "prod"),
                "session_id" to "s1",
                "questions" to listOf(
                    mapOf(
                        "qid" to "q0",
                        "question" to "Which environment?",
                        "choices" to listOf("staging", "prod"),
                        "multi_select" to false,
                    ),
                    mapOf(
                        "qid" to "q1",
                        "question" to "Which checks?",
                        "choices" to listOf("lint", "tests"),
                        "multi_select" to true,
                    ),
                    mapOf("qid" to "q2", "question" to "Anything else?", "choices" to null),
                ),
            ),
        )!!
        assertTrue(batch.needsReview)
        assertEquals(3, batch.questions.size)
        assertTrue(batch.questions[1].multiSelect)
        assertTrue(batch.questions[2].freeForm)
        assertNull(batch.answerParams("staging", profile = "work", epoch = 3L))

        val structured = batch.answerParams(
            "staging",
            answers = mapOf("q0" to "staging", "q1" to "[\"lint\",\"tests\"]", "q2" to ""),
            profile = "work",
            epoch = 3L,
        )!!
        assertEquals(
            mapOf("q0" to "staging", "q1" to "[\"lint\",\"tests\"]", "q2" to ""),
            structured["answers"],
        )
        assertNull(batch.answerParams("staging", answers = mapOf(
            "q0" to "staging", "q1" to "[\"docs\"]", "q2" to ""), profile = "work", epoch = 3L))
        assertNull(batch.answerParams("staging", answers = mapOf("unknown" to "x"), profile = "work", epoch = 3L))
        assertNull(batch.answerParams("staging", answers = emptyMap(), profile = "work", epoch = 3L))
        assertNull(batch.answerParams("staging", answers = mapOf(
            "q0" to "staging", "q1" to "lint", "q2" to null), profile = "work", epoch = 3L))
    }

    @Test
    fun serverClarifyMultiSelectValidatesArraysAndSingleChoices() {
        val request = HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "approvalKind" to null,
                "prompt_id" to "srq-c3",
                "requestId" to "srq-c3",
                "execution_generation" to null,
                "choices" to listOf("lint", "tests"),
                "session_id" to "s1",
                "questions" to listOf(
                    mapOf(
                        "qid" to "q0",
                        "question" to "Which checks?",
                        "choices" to listOf("lint", "tests"),
                        "multi_select" to true,
                    ),
                ),
            ),
        )!!
        assertTrue(request.needsReview)
        assertEquals(
            mapOf("q0" to "lint"),
            request.answerParams("lint", answers = mapOf("q0" to "lint"), profile = "work", epoch = 3L)!!["answers"],
        )
        assertEquals(
            mapOf("q0" to "[\"lint\",\"tests\"]"),
            request.answerParams(
                "[\"lint\",\"tests\"]",
                answers = mapOf("q0" to "[\"lint\",\"tests\"]"),
                profile = "work",
                epoch = 3L,
            )!!["answers"],
        )
        assertNull(request.answerParams("[\"lint\",\"docs\"]", profile = "work", epoch = 3L))
        assertNull(request.answerParams("docs", profile = "work", epoch = 3L))
        assertNull(request.answerParams("[\"lint\",\"lint\"]", profile = "work", epoch = 3L))
        assertEquals("lint", request.answerParams("lint", profile = "work", epoch = 3L)!!["answer"])
    }

    @Test
    fun fromPromptRejectsMalformedProjectionsAndUnsafeInput() {
        assertNull(HermesInteraction.fromPrompt(emptyMap()))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "kind"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() - "session_id"))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("kind" to "approval.settled")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("execution_generation" to "3")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("execution_generation" to -1)))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("requestId" to "")))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("prompt_id" to 123)))
        assertNull(HermesInteraction.fromPrompt(approvalPrompt() + mapOf("choices" to listOf("once", "admin"))))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt() + mapOf("question" to " ")))
        assertNull(HermesInteraction.fromPrompt(clarifyPrompt() + mapOf("prompt_id" to "x".repeat(513))))
        assertNull(HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "prompt_id" to "srq",
                "requestId" to "srq",
                "execution_generation" to null,
                "session_id" to "s1",
                "questions" to emptyList<Any>(),
            ),
        ))
        assertNull(HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "prompt_id" to "srq",
                "requestId" to "srq",
                "execution_generation" to null,
                "session_id" to "s1",
                "questions" to listOf(mapOf("question" to "缺少 qid")),
            ),
        ))
        assertNull(HermesInteraction.fromPrompt(
            mapOf(
                "kind" to "clarify",
                "prompt_id" to "srq",
                "requestId" to "srq",
                "execution_generation" to null,
                "session_id" to "s1",
                "questions" to listOf(
                    mapOf("qid" to "q0", "question" to "Q1"),
                    mapOf("qid" to "q0", "question" to "Q2"),
                ),
            ),
        ))
    }
}
