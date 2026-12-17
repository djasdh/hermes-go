package io.github.djasdh.hermes_go.hermes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesSessionStateTest {
    private fun textMessage(
        id: String,
        text: String? = null,
        role: String = "assistant",
        pending: Boolean? = null,
        hidden: Boolean? = null,
        parts: List<Map<String, Any?>>? = null,
    ): Map<String, Any?> = buildMap {
        put("id", id)
        put("role", role)
        put("parts", parts ?: listOfNotNull(text?.let { mapOf("type" to "text", "text" to it) }))
        if (pending != null) put("pending", pending)
        if (hidden != null) put("hidden", hidden)
    }

    private fun approvalPrompt(
        promptId: String = "p1",
        requestId: String? = null,
        generation: Long? = 3L,
        choices: List<String> = listOf("once", "deny"),
    ): Map<String, Any?> = mapOf(
        "kind" to "approval",
        "approvalKind" to "approval",
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to "chat",
        "command" to "rm -rf secret",
        "description" to "secret description",
    )

    @Test
    fun patchReplacesTopLevelFieldsAndRebuildsMessagesFromPrefixAndTail() {
        val state = HermesSessionState("default", "chat")
        val m0 = textMessage("m0", "first")
        val m1 = textMessage("m1", "old second")
        val m2 = textMessage("m2", "old third")
        state.applyPatch(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7,
                "title" to "旧标题",
                "toolProgress" to mapOf("t1" to mapOf("percent" to 100)),
                "messages" to listOf(m0, m1, m2),
            ),
        )
        assertTrue(state.busy)
        assertEquals(7L, state.generation)
        assertEquals("old third", state.latestAssistantText)

        val replacement = textMessage("m1b", "new second")
        val tail = textMessage("m3", "new fourth")
        state.applyPatch(
            mapOf("title" to "新标题", "busy" to false, "toolProgress" to emptyMap<String, Any?>()),
            messageStart = 1,
            messageTail = listOf(replacement, tail),
        )
        assertEquals("新标题", state.title)
        assertFalse(state.busy)
        assertFalse(state.toolActive)
        assertNull(state.toolPercent)
        assertEquals("new fourth", state.latestAssistantText)

        // start 不含：start=0 丢掉旧前缀；start 大于旧长度时保留全部旧消息。
        state.applyPatch(emptyMap(), messageStart = 0, messageTail = listOf(textMessage("x", "only")))
        assertEquals("only", state.latestAssistantText)
        state.applyPatch(emptyMap(), messageStart = 99, messageTail = listOf(textMessage("y", "appended")))
        assertEquals("appended", state.latestAssistantText)
    }

    @Test
    fun bodyComesFromLatestVisibleAssistantPartsWithoutReasoningToolSecretsOrLocalConcat() {
        val state = HermesSessionState("default", "chat")
        state.replace(
            mapOf(
                "busy" to true,
                "executionGeneration" to 4,
                "messages" to listOf(
                    textMessage("u1", "用户消息", role = "user"),
                    mapOf(
                        "id" to "a1",
                        "role" to "assistant",
                        "hidden" to true,
                        "parts" to listOf(mapOf("type" to "text", "text" to "隐藏回复")),
                    ),
                    mapOf(
                        "id" to "a2",
                        "role" to "assistant",
                        "pending" to true,
                        "parts" to listOf(
                            mapOf("type" to "reasoning", "text" to "SECRET-REASONING"),
                            mapOf("type" to "tool-call", "toolName" to "terminal",
                                "args" to "SECRET-ARGS", "result" to "SECRET-RESULT"),
                            mapOf("type" to "text", "text" to "第一段"),
                            mapOf("type" to "text", "text" to "第二段 🚀"),
                        ),
                    ),
                ),
                "toolProgress" to mapOf(
                    "call-1" to mapOf("message" to "progress", "percent" to 150),
                ),
            ),
        )
        assertEquals("第一段\n第二段 🚀", state.latestAssistantText)
        assertTrue(state.streaming)
        assertTrue(state.toolActive)
        assertEquals(100, state.toolPercent)
        assertFalse(state.latestAssistantText.contains("SECRET"))
        assertFalse(state.latestAssistantText.contains("隐藏回复"))

        state.replace(
            mapOf(
                "busy" to false,
                "toolProgress" to mapOf("t1" to mapOf("percent" to -3.2)),
                "messages" to listOf(
                    textMessage("a3", "答案".repeat(100), pending = false),
                ),
            ),
        )
        assertFalse(state.streaming)
        assertFalse(state.busy)
        assertEquals(0, state.toolPercent)
        assertEquals(140, state.latestAssistantText.length)
        assertFalse(state.latestAssistantText.last().isHighSurrogate())
    }

    @Test
    fun promptProjectionIsParsedStrictlyAndPreservesRawNodeShape() {
        val state = HermesSessionState("default", "chat")
        val rawApproval = approvalPrompt()
        val rawClarify = mapOf(
            "kind" to "clarify",
            "approvalKind" to null,
            "prompt_id" to "c1",
            "requestId" to "srv-1",
            "execution_generation" to null,
            "choices" to listOf("A", "B"),
            "session_id" to "chat",
            "questions" to listOf(
                mapOf("qid" to "q1", "question" to "环境？", "choices" to listOf("A", "B"), "multi_select" to false),
            ),
        )
        val malformed = listOf(
            rawApproval - "kind",
            rawApproval + mapOf("prompt_id" to 123),
            rawClarify + mapOf("requestId" to ""),
        )
        state.replace(
            mapOf(
                "prompts" to listOf(rawApproval, rawClarify) + malformed,
                "messages" to emptyList<Any?>(),
            ),
        )
        assertEquals(2, state.interactions.size)
        assertEquals(listOf("p1", "c1"), state.interactions.map { it.promptId })
        assertEquals(listOf(rawApproval, rawClarify), state.rawPrompts)
        assertEquals("approval", state.prompt?.kind)
        assertEquals(3L, state.prompt?.generation)
        val processed = state.prompt
        val rawProcessed = state.rawPrompts

        // 未改动的 prompts 保留同一交互对象，避免无关流式 patch 让通知动作票据抖动。
        state.applyPatch(mapOf("busy" to true))
        assertSame(processed, state.prompt)
        assertEquals(rawProcessed, state.rawPrompts)

        state.applyPatch(mapOf("prompts" to emptyList<Any?>()))
        assertTrue(state.interactions.isEmpty())
        assertTrue(state.rawPrompts.isEmpty())
    }

    @Test
    fun replaceDropsOldFieldsAndResetClearsEverything() {
        val state = HermesSessionState("default", "chat")
        state.replace(
            mapOf(
                "busy" to true,
                "executionGeneration" to 9,
                "turnStartedAt" to 1234,
                "title" to "工作",
                "error" to "boom",
                "interrupted" to true,
                "messages" to listOf(textMessage("a", "partial")),
                "prompts" to listOf(approvalPrompt()),
            ),
        )
        assertEquals("工作", state.title)
        assertTrue(state.failed)
        assertTrue(state.interrupted)
        assertTrue(state.active)
        assertEquals(1234L, state.turnStartedAt)

        state.replace(mapOf("busy" to false, "messages" to listOf(textMessage("b", "done"))))
        assertNull(state.title)
        assertFalse(state.failed)
        assertFalse(state.interrupted)
        assertNull(state.generation)
        assertNull(state.turnStartedAt)
        assertTrue(state.interactions.isEmpty())
        assertEquals("done", state.latestAssistantText)
        assertFalse(state.active)

        state.reset()
        assertFalse(state.busy)
        assertEquals("", state.latestAssistantText)
        assertTrue(state.rawPrompts.isEmpty())
        assertEquals(-1L, state.version)
    }

    @Test
    fun malformedValuesNeverThrowAndYieldEmptyDerivedView() {
        val state = HermesSessionState("default", "chat")
        state.replace(
            mapOf(
                "busy" to "yes",
                "executionGeneration" to -1,
                "turnStartedAt" to "yesterday",
                "messages" to "not-a-list",
                "prompts" to listOf("bad", 4, mapOf("kind" to "approval", "prompt_id" to "p")),
                "toolProgress" to "bad",
            ),
        )
        assertFalse(state.busy)
        assertNull(state.generation)
        assertNull(state.turnStartedAt)
        assertEquals("", state.latestAssistantText)
        assertFalse(state.streaming)
        assertTrue(state.interactions.isEmpty())
        assertFalse(state.toolActive)
        assertNull(state.toolPercent)
        assertNull(state.title)
        assertFalse(state.failed)
        assertFalse(state.interrupted)
    }
}
