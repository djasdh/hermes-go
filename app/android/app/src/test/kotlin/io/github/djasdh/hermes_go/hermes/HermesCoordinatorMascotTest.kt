package io.github.djasdh.hermes_go.hermes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 吉祥物会话投影：最近回复/流式文本/工具进度覆盖，以及授权/反问的初始投影与回执校验。 */
class HermesCoordinatorMascotTest {
    private val epoch = "33333333-3333-4333-8333-333333333333"

    private fun coordinator(state: Map<String, Any?>, version: Long = 1L, session: String = "sess-1"): HermesCoordinator {
        val c = HermesCoordinator()
        assertTrue(c.bindConnectionEpoch(epoch))
        assertTrue(c.applyState(mapOf(
            "epoch" to epoch,
            "profile" to "default",
            "session_id" to session,
            "version" to version,
            "state" to state,
        )))
        return c
    }

    private fun update(c: HermesCoordinator, version: Long, state: Map<String, Any?>, session: String = "sess-1") {
        assertTrue(c.applyState(mapOf(
            "epoch" to epoch,
            "profile" to "default",
            "session_id" to session,
            "version" to version,
            "state" to state,
        )))
    }

    private fun assistant(text: String?, pending: Boolean = false) = mapOf(
        "id" to "m1", "role" to "assistant", "pending" to pending,
        "parts" to listOf(mapOf("type" to "text", "text" to text.orEmpty())),
    )

    private fun clarify(
        promptId: String,
        question: String,
        choices: List<String> = emptyList(),
        freeForm: Boolean = choices.isEmpty(),
        multiSelect: Boolean = false,
        needsReview: Boolean = multiSelect,
        extraQuestions: List<Map<String, Any?>> = emptyList(),
        approvalKind: Any? = null,
    ): Map<String, Any?> {
        val questions = if (extraQuestions.isNotEmpty()) extraQuestions else listOf(
            linkedMapOf(
                "qid" to "q1", "question" to question, "choices" to choices,
                "freeForm" to freeForm, "multiSelect" to multiSelect,
            ),
        )
        return linkedMapOf(
            "kind" to "clarify",
            "prompt_id" to promptId,
            "execution_generation" to 7L,
            "session_id" to "sess-1",
            "choices" to choices,
            "needsReview" to needsReview,
            "freeForm" to freeForm,
            "multiSelect" to multiSelect,
            "questions" to questions,
        )
    }

    @Test fun feedPrefersStreamingThenToolProgressThenLatestReplyAndChangesSignatureOnlyWithContent() {
        val c = coordinator(mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "messages" to listOf(assistant("正在写", pending = true)),
        ))
        val streaming = c.mascotFeed()!!
        assertEquals("正在写", streaming.text)
        assertEquals("reply", streaming.kind)
        assertEquals("sess-1", streaming.sessionId)

        // 相同文本的版本更新签名不变（宿主可据此不重置 5 秒计时）。
        update(c, 2L, mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "messages" to listOf(assistant("正在写", pending = true)),
        ))
        assertEquals(streaming.signature, c.mascotFeed()?.signature)

        // 工具进度覆盖流式气泡；百分比进入文本，不伪造进度条。
        update(c, 3L, mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "toolProgress" to mapOf("call-1" to mapOf("percent" to 42)),
            "messages" to listOf(assistant("正在写", pending = false)),
        ))
        val tool = c.mascotFeed()!!
        assertEquals("正在执行工具 · 42%", tool.text)
        assertEquals("tool", tool.kind)

        // 回复完成后显示最近一句 Agent 回复。
        update(c, 4L, mapOf(
            "busy" to false, "executionGeneration" to 7L,
            "messages" to listOf(assistant("已经完成")),
        ))
        val reply = c.mascotFeed()!!
        assertEquals("已经完成", reply.text)
        assertEquals("reply", reply.kind)
        assertFalse(streaming.signature == reply.signature)
    }

    @Test fun approvalPromptOnlyExposesActionsFromExistingValidationAndRejectsStaleAnswers() {
        val approval = mapOf(
            "kind" to "approval", "approvalKind" to "command", "prompt_id" to "p-approval",
            "execution_generation" to 7L, "session_id" to "sess-1",
            "choices" to listOf("once", "deny"), "needsReview" to false,
            "freeForm" to false, "multiSelect" to false, "questions" to emptyList<Any?>(),
        )
        val c = coordinator(mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(approval)))
        val port = c.mascotPrompt()!!
        assertEquals("approval", port.prompt.kind)
        assertNull(port.directQuestion)
        assertEquals(listOf("approve:p-approval", "reject:p-approval", "open"), port.actions.map { it.first })

        val allow = c.answerMascotPrompt("sess-1", "p-approval", "approval", actionId = "approve:p-approval")
        assertNotNull(allow)
        assertEquals("desktop.answer", allow!!.first)
        assertEquals("once", allow.second["answer"])
        assertNull(c.answerMascotPrompt("sess-2", "p-approval", "approval", actionId = "approve:p-approval"))
        assertNull(c.answerMascotPrompt("sess-1", "p-other", "approval", actionId = "approve:p-approval"))
        assertNull(c.answerMascotPrompt("sess-1", "p-approval", "approval", actionId = "session"))
        assertNull(c.answerMascotPrompt("sess-1", "p-approval", "approval", actionId = "open"))
        assertNull(c.answerMascotPrompt("sess-1", "p-approval", "approval", answer = "once"))

        // 访问/网络类授权不提供「允许一次」，只能拒绝或去查看。
        val access = approval + mapOf("approvalKind" to "access")
        val restricted = coordinator(mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(access)))
        val restrictedPort = restricted.mascotPrompt()!!
        assertEquals(listOf("reject:p-approval", "open"), restrictedPort.actions.map { it.first })
        assertNull(restricted.answerMascotPrompt("sess-1", "p-approval", "approval", actionId = "approve:p-approval"))
    }

    @Test fun clarifySupportsChoiceFreeTextAndSingleMultiSelectWithStrictReceipts() {
        val single = coordinator(mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "prompts" to listOf(clarify("p-single", "部署到哪？", listOf("staging", "production"))),
        ))
        val direct = single.mascotPrompt()!!.directQuestion!!
        assertEquals("部署到哪？", direct.text)
        assertEquals(listOf("staging", "production"), direct.choices)
        assertFalse(direct.freeForm || direct.multiSelect)
        val receipt = single.answerMascotPrompt("sess-1", "p-single", "clarify", answer = "production")!!
        assertEquals("production", receipt.second["answer"])
        assertEquals("p-single", receipt.second["prompt_id"])
        assertNull(single.answerMascotPrompt("sess-1", "p-single", "clarify", answer = "unknown"))

        val free = coordinator(mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "prompts" to listOf(clarify("p-free", "你的称呼？")),
        ))
        assertTrue(free.mascotPrompt()!!.directQuestion!!.freeForm)
        assertEquals("小明", free.answerMascotPrompt("sess-1", "p-free", "clarify", answer = "小明")!!.second["answer"])
        assertNull(free.answerMascotPrompt("sess-1", "p-free", "clarify", answer = "   "))

        val multi = coordinator(mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "prompts" to listOf(clarify("p-multi", "选哪些？", listOf("A", "B", "C"), multiSelect = true)),
        ))
        val multiDirect = multi.mascotPrompt()!!.directQuestion!!
        assertTrue(multiDirect.multiSelect)
        assertFalse(multiDirect.freeForm)
        val multiReceipt = multi.answerMascotPrompt("sess-1", "p-multi", "clarify", answer = "[\"C\",\"A\"]")!!
        assertEquals("[\"A\",\"C\"]", multiReceipt.second["answer"])
        assertNull(multi.answerMascotPrompt("sess-1", "p-multi", "clarify", answer = "[\"A\",\"A\"]"))
        assertNull(multi.answerMascotPrompt("sess-1", "p-multi", "clarify", answer = "A"))

        // 多问题复杂反问不直接作答，只保留「去查看」入口，回执返回 null。
        val batch = coordinator(mapOf(
            "busy" to true, "executionGeneration" to 7L,
            "prompts" to listOf(clarify(
                "p-batch", "第一个问题", needsReview = true,
                extraQuestions = listOf(
                    mapOf("qid" to "q1", "question" to "第一个问题", "choices" to listOf("A"), "freeForm" to false, "multiSelect" to false),
                    mapOf("qid" to "q2", "question" to "第二个问题", "choices" to listOf("B"), "freeForm" to false, "multiSelect" to false),
                ),
            )),
        ))
        val batchPort = batch.mascotPrompt()!!
        assertNull(batchPort.directQuestion)
        assertEquals(listOf("open"), batchPort.actions.map { it.first })
        assertNull(batch.answerMascotPrompt("sess-1", "p-batch", "clarify", answer = "A"))
    }
}
