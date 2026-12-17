package io.github.djasdh.hermes_go.hermes.interaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesInteractionTest {
    @Test fun explicitRestrictionsOverrideBroaderChoices() {
        val data = approvalEvent(listOf("once", "deny", "session", "always"))
        for (flags in listOf(mapOf("allow_session" to false, "allow_permanent" to false), mapOf("smart_denied" to true))) {
            val raw = (data["payload"] as Map<*, *>) + flags
            val prompt = HermesInteraction.fromEvent(data + ("payload" to raw))!!
            assertEquals(listOf("once", "deny"), prompt.choices)
            assertNull(prompt.respond("session"))
            assertNull(prompt.respond("always"))
        }
    }

    private fun approvalEvent(choices: List<String> = listOf("once", "deny")) = mapOf(
        "type" to "approval.request",
        "session_id" to "s1",
        "execution_generation" to 3,
        "payload" to mapOf(
            "kind" to "approval",
            "prompt_id" to "p1",
            "request_id" to "p1",
            "execution_generation" to 3,
            "command" to "curl -H 'Authorization: Bearer secret' https://example.invalid",
            "description" to "secret-token-description",
            "choices" to choices,
        ),
    )

    private fun clarifyEvent(
        choices: List<String> = listOf("A", "B"),
        multiSelect: Boolean = false,
        question: String = "Choose target?",
    ) = mapOf(
        "type" to "clarify.request",
        "session_id" to "s1",
        "execution_generation" to 4,
        "payload" to mapOf(
            "kind" to "clarify",
            "prompt_id" to "c1",
            "execution_generation" to 4,
            "question" to question,
            "choices" to choices,
            "multi_select" to multiSelect,
        ),
    )

    @Test
    fun parsesCanonicalApprovalWithoutLeakingCommandAndRespondsWithExactRpc() {
        val request = HermesInteraction.fromEvent(approvalEvent())!!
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

        val call = request.respond("once")!!
        assertEquals("gateway.request", call.first)
        assertEquals("approval.respond", call.second["method"])
        assertEquals(
            mapOf(
                "session_id" to "s1",
                "execution_generation" to 3L,
                "prompt_id" to "p1",
                "choice" to "once",
            ),
            call.second["params"],
        )
        assertNull(request.respond("always"))
        assertNull(request.respond("once "))
        assertNull(request.respond(""))
    }

    @Test
    fun approvalNeedsReviewForLongLivedOrExtraChoicesAndEdit() {
        val longLived = HermesInteraction.fromEvent(
            approvalEvent(listOf("once", "deny", "session", "always")),
        )!!
        assertTrue(longLived.needsReview)
        assertNull(longLived.respond("root"))

        val edited = approvalEvent().toMutableMap()
        edited["payload"] = (edited["payload"] as Map<*, *>) + mapOf("edit" to mapOf("text" to "x"))
        assertTrue(HermesInteraction.fromEvent(edited)!!.needsReview)
    }

    @Test
    fun parsesCanonicalClarifyAndValidatesChoicesOrFreeText() {
        val chosen = HermesInteraction.fromEvent(clarifyEvent())!!
        assertEquals("clarify", chosen.kind)
        assertEquals(4L, chosen.generation)
        assertEquals(listOf("A", "B"), chosen.choices)
        assertFalse(chosen.freeForm)
        assertFalse(chosen.needsReview)
        assertTrue(chosen.text.contains("Choose target?"))
        assertEquals(1, chosen.questions.size)
        assertEquals("qid should default to prompt id", "c1", chosen.questions[0].qid)

        val reply = chosen.respond("B")!!
        assertEquals("gateway.request", reply.first)
        assertEquals("clarify.respond", reply.second["method"])
        assertEquals(
            mapOf(
                "session_id" to "s1",
                "execution_generation" to 4L,
                "prompt_id" to "c1",
                "answer" to "B",
            ),
            reply.second["params"],
        )
        assertNull(chosen.respond("C"))
        assertEquals(
            "B",
            (chosen.respondAnswers(mapOf("c1" to "B"))!!.second["params"] as Map<*, *>)["answer"],
        )

        val open = HermesInteraction.fromEvent(clarifyEvent(choices = emptyList()))!!
        assertTrue(open.freeForm)
        assertEquals(emptyList<String>(), open.choices)
        assertEquals("任意文本", (open.respond("任意文本")!!.second["params"] as Map<*, *>)["answer"])
        assertEquals("", (open.respond("")!!.second["params"] as Map<*, *>)["answer"])
    }

    @Test
    fun canonicalMultiSelectIsStructuredAndNeedsReview() {
        val request = HermesInteraction.fromEvent(clarifyEvent(listOf("A", "B"), multiSelect = true))!!
        assertTrue(request.needsReview)
        assertTrue(request.multiSelect)
        val selection = request.respondSelection(listOf("A", "B"))!!
        val params = selection.second["params"] as Map<*, *>
        assertEquals("[\"A\",\"B\"]", params["answer"])
        assertNull(request.respondSelection(listOf("A", "C")))
        assertNull(request.respondSelection(listOf("A", "A")))
        assertNull(request.respond("[\"A\",\"C\"]"))
    }

    @Test
    fun canonicalBatchQuestionsAreExposedForStructuredUi() {
        val event = mapOf(
            "type" to "clarify.request",
            "session_id" to "s1",
            "payload" to mapOf(
                "kind" to "clarify",
                "prompt_id" to "batch-1",
                "execution_generation" to 9,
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
            ),
        )
        val request = HermesInteraction.fromEvent(event)!!
        assertEquals(9L, request.generation)
        assertTrue(request.needsReview)
        assertEquals(3, request.questions.size)
        assertEquals("q0", request.questions[0].qid)
        assertFalse(request.questions[0].freeForm)
        assertTrue(request.questions[1].multiSelect)
        assertTrue(request.questions[2].freeForm)
        assertTrue(request.text.contains("环境？"))
        assertTrue(request.text.contains("备注？"))
        assertNull(request.respond("staging"))
    }

    @Test
    fun parsesRealServerApprovalPathAndAnswersThroughGatewayRespond() {
        val data = mapOf(
            "requestId" to "srq-1",
            "method" to "approval",
            "params" to mapOf(
                "session_id" to "s1",
                "request_id" to "req-1",
                "command" to "rm -rf /secret",
                "description" to "sensitive description",
                "choices" to listOf("once", "session", "always", "deny"),
                "allow_permanent" to true,
            ),
        )
        val request = HermesInteraction.fromServer(data)!!
        assertEquals("s1", request.sessionId)
        assertNull(request.generation)
        assertEquals("req-1", request.promptId)
        assertEquals("srq-1", request.requestId)
        assertEquals("approval", request.kind)
        assertTrue(request.needsReview)
        assertTrue(request.text.isNotBlank())
        assertFalse(request.text.contains("rm -rf"))
        assertFalse(request.text.contains("sensitive"))
        assertEquals(listOf("once", "session", "always", "deny"), request.choices)

        val call = request.respond("session")!!
        assertEquals("gateway.respond", call.first)
        assertEquals("srq-1", call.second["requestId"])
        assertEquals(mapOf("choice" to "session"), call.second["result"])
        assertNull(request.respond("root"))

        val simple = HermesInteraction.fromServer(
            mapOf(
                "requestId" to "srq-2",
                "method" to "approval",
                "params" to mapOf(
                    "session_id" to "s1",
                    "request_id" to "req-2",
                    "choices" to listOf("once", "deny"),
                ),
            ),
        )!!
        assertFalse(simple.needsReview)
        assertEquals(mapOf("choice" to "deny"), simple.respond("deny")!!.second["result"])
    }

    @Test
    fun rejectsMalformedOrPrivilegeExpandingApprovals() {
        assertNull(
            HermesInteraction.fromServer(
                mapOf(
                    "requestId" to "srq-3",
                    "method" to "approval",
                    "params" to mapOf("session_id" to "s1", "request_id" to "req-3"),
                ),
            ),
        )
        assertNull(
            HermesInteraction.fromServer(
                mapOf(
                    "requestId" to "srq-3",
                    "method" to "approval",
                    "params" to mapOf(
                        "session_id" to "s1",
                        "request_id" to "req-3",
                        "choices" to listOf("once", "always", "root"),
                    ),
                ),
            ),
        )
        assertNull(
            HermesInteraction.fromServer(
                mapOf(
                    "requestId" to "srq-4",
                    "method" to "approval",
                    "params" to mapOf(
                        "session_id" to "s1",
                        "request_id" to "req-4",
                        "kind" to "access",
                        "choices" to listOf("once", "deny"),
                    ),
                ),
            ),
        )
        assertNull(
            HermesInteraction.fromServer(
                mapOf(
                    "requestId" to "srq-5",
                    "method" to "approval",
                    "params" to mapOf(
                        "session_id" to "s1",
                        "request_id" to "req-5",
                        "kind" to "network",
                        "choices" to listOf("once", "deny"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun parsesServerClarifySingleQuestionAndBatchStructure() {
        val single = HermesInteraction.fromServer(
            mapOf(
                "requestId" to "srq-c1",
                "method" to "clarify",
                "params" to mapOf(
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
            ),
        )!!
        assertEquals("srq-c1", single.requestId)
        assertEquals("srq-c1", single.promptId)
        assertEquals("clarify", single.kind)
        assertFalse(single.needsReview)
        assertFalse(single.freeForm)
        assertEquals(listOf("staging", "prod"), single.choices)
        val reply = single.respond("prod")!!
        assertEquals("gateway.respond", reply.first)
        assertEquals("srq-c1", reply.second["requestId"])
        assertEquals(mapOf("answers" to mapOf("q0" to "prod")), reply.second["result"])
        assertNull(single.respond("dev"))

        val batch = HermesInteraction.fromServer(
            mapOf(
                "requestId" to "srq-c2",
                "method" to "clarify",
                "params" to mapOf(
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
            ),
        )!!
        assertTrue(batch.needsReview)
        assertEquals(3, batch.questions.size)
        assertTrue(batch.questions[1].multiSelect)
        assertTrue(batch.questions[2].freeForm)
        assertNull(batch.respond("staging"))

        val structured = batch.respondAnswers(
            mapOf("q0" to "staging", "q1" to "[\"lint\",\"tests\"]", "q2" to null),
        )!!
        assertEquals("gateway.respond", structured.first)
        assertEquals(
            mapOf(
                "answers" to mapOf(
                    "q0" to "staging",
                    "q1" to "[\"lint\",\"tests\"]",
                    "q2" to null,
                ),
            ),
            structured.second["result"],
        )
        assertNull(batch.respondAnswers(mapOf("q0" to "staging", "q1" to "[\"docs\"]")))
        assertNull(batch.respondAnswers(mapOf("unknown" to "x")))
        assertNull(batch.respondAnswers(emptyMap()))

        val lock = batch.respondLock("q1", "[\"tests\"]")!!
        assertEquals("gateway.request", lock.first)
        assertEquals("clarify.lock", lock.second["method"])
        assertEquals(
            mapOf("request_id" to "srq-c2", "question_id" to "q1", "answer" to "[\"tests\"]"),
            lock.second["params"],
        )
        assertNull(batch.respondLock("q9", "x"))
    }

    @Test
    fun serverClarifyMultiSelectValidatesBothArrayAndSingleChoice() {
        val request = HermesInteraction.fromServer(
            mapOf(
                "requestId" to "srq-c3",
                "method" to "clarify",
                "params" to mapOf(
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
            ),
        )!!
        assertTrue(request.needsReview)
        assertEquals(
            mapOf("answers" to mapOf("q0" to "lint")),
            request.respond("lint")!!.second["result"],
        )
        assertEquals(
            mapOf("answers" to mapOf("q0" to "[\"lint\",\"tests\"]")),
            request.respond("[\"lint\",\"tests\"]")!!.second["result"],
        )
        assertNull(request.respond("[\"lint\",\"docs\"]"))
        assertNull(request.respond("docs"))
        assertEquals(
            mapOf("answers" to mapOf("q0" to "[\"lint\"]")),
            request.respondSelection(listOf("lint"))!!.second["result"],
        )
        assertNull(request.respondSelection(listOf("lint", "lint")))
    }

    @Test
    fun serverPathRejectsUnknownOrEventStyleMethodsAndUnsafeInput() {
        val base = mapOf(
            "requestId" to "srq-x",
            "params" to mapOf("session_id" to "s1"),
        )
        for (method in listOf("approval.request", "clarify.request", "sudo", "secret", "approval.respond", "")) {
            assertNull(HermesInteraction.fromServer(base + mapOf("method" to method)))
        }
        assertNull(HermesInteraction.fromServer(mapOf("requestId" to "", "method" to "approval", "params" to emptyMap<String, Any?>())))
        assertNull(HermesInteraction.fromServer(mapOf("requestId" to "srq", "method" to "clarify", "params" to mapOf(
            "session_id" to "s1",
            "questions" to emptyList<Any>(),
        ))))
        assertNull(HermesInteraction.fromServer(mapOf("requestId" to "srq", "method" to "clarify", "params" to mapOf(
            "session_id" to "s1",
            "questions" to listOf(mapOf("question" to "缺少 qid")),
        ))))
        assertNull(HermesInteraction.fromServer(mapOf("requestId" to "srq", "method" to "clarify", "params" to mapOf(
            "session_id" to "s1",
            "questions" to listOf(
                mapOf("qid" to "q0", "question" to "Q1"),
                mapOf("qid" to "q0", "question" to "Q2"),
            ),
        ))))
    }

    @Test
    fun fromEventRejectsMalformedEvents() {
        assertNull(HermesInteraction.fromEvent(emptyMap()))
        assertNull(HermesInteraction.fromEvent(approvalEvent() - "type"))
        assertNull(HermesInteraction.fromEvent(approvalEvent() - "session_id"))
        assertNull(HermesInteraction.fromEvent(approvalEvent() - "payload"))
        assertNull(HermesInteraction.fromEvent(approvalEvent().toMutableMap().also {
            it["type"] = "approval.settled"
        }))
        assertNull(HermesInteraction.fromEvent(approvalEvent().toMutableMap().also {
            it["execution_generation"] = "3"
        }))
        assertNull(HermesInteraction.fromEvent(approvalEvent().toMutableMap().also {
            it["type"] = "clarify.request"
        }))
        assertNull(HermesInteraction.fromEvent(mapOf(
            "type" to "approval.request",
            "session_id" to "s1",
            "payload" to mapOf(
                "kind" to "approval",
                "prompt_id" to "p1",
                "execution_generation" to -1,
                "choices" to listOf("once", "deny"),
            ),
        )))
        assertNull(HermesInteraction.fromEvent(mapOf(
            "type" to "approval.request",
            "session_id" to "s1",
            "payload" to mapOf(
                "kind" to "approval",
                "prompt_id" to "p1",
                "execution_generation" to 1,
                "choices" to listOf("once", "admin"),
            ),
        )))
        assertNull(HermesInteraction.fromEvent(mapOf(
            "type" to "clarify.request",
            "session_id" to "s1",
            "payload" to mapOf(
                "kind" to "clarify",
                "prompt_id" to "c1",
                "execution_generation" to 1,
                "question" to " ",
            ),
        )))
    }

    @Test
    fun matchesSettledChecksKindSessionGenerationAndPrompt() {
        val approval = HermesInteraction.fromEvent(approvalEvent())!!
        val clarify = HermesInteraction.fromEvent(clarifyEvent())!!

        val good = mapOf(
            "type" to "approval.settled",
            "session_id" to "s1",
            "payload" to mapOf("prompt_id" to "p1", "execution_generation" to 3),
        )
        assertTrue(approval.matchesSettled(good))
        assertFalse(approval.matchesSettled(good + mapOf("type" to "clarify.settled")))
        assertFalse(approval.matchesSettled(good + mapOf("session_id" to "s2")))
        assertFalse(approval.matchesSettled(good + mapOf("payload" to mapOf("prompt_id" to "p1", "execution_generation" to 2))))
        assertFalse(approval.matchesSettled(good + mapOf("payload" to mapOf("prompt_id" to "p2", "execution_generation" to 3))))
        assertFalse(approval.matchesSettled(good - "payload"))
        assertFalse(approval.matchesSettled(mapOf(
            "type" to "approval.settled",
            "session_id" to "s1",
            "payload" to mapOf("prompt_id" to "p1"),
        )))

        val goodClarify = mapOf(
            "type" to "clarify.settled",
            "session_id" to "s1",
            "execution_generation" to 4,
            "payload" to mapOf("prompt_id" to "c1", "execution_generation" to 4),
        )
        assertTrue(clarify.matchesSettled(goodClarify))
        assertFalse(clarify.matchesSettled(goodClarify + mapOf("session_id" to "other")))
    }
}
