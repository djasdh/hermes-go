package io.github.djasdh.hermes_go.hermes.activity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesActivityTest {
    private fun frame(
        type: String,
        payload: Map<String, Any?> = emptyMap(),
        session: String? = "chat",
        seq: Long? = null,
        replayEpoch: String? = null,
        authorityEpoch: Long? = null,
        generation: Long? = null,
    ): Map<String, Any?> = buildMap {
        put("type", type)
        if (session != null) put("session_id", session)
        put("payload", payload)
        if (seq != null) put("seq", seq)
        if (replayEpoch != null) put("replay_epoch", replayEpoch)
        if (authorityEpoch != null) put("authority_epoch", authorityEpoch)
        if (generation != null) put("execution_generation", generation)
    }

    private fun start(
        activity: HermesActivity,
        turnId: String? = "t",
        seq: Long? = null,
        replayEpoch: String? = null,
        authorityEpoch: Long? = 2,
        generation: Long? = 1,
    ): Boolean = activity.accept(
        frame(
            "message.start",
            payload = if (turnId == null) emptyMap() else mapOf("turn_id" to turnId),
            seq = seq,
            replayEpoch = replayEpoch,
            authorityEpoch = authorityEpoch,
            generation = generation,
        ),
    )

    @Test
    fun lifecycleUpdatesPhaseBodyAndTools() {
        val activity = HermesActivity()
        assertFalse(activity.running)
        assertEquals("idle", activity.phase)
        assertEquals("", activity.body)
        assertNull(activity.toolName)
        assertNull(activity.percent)
        assertNull(activity.generation)
        assertNull(activity.authorityEpoch)

        assertTrue(activity.accept(frame("message.start", mapOf("turn_id" to "t"), seq = 1, replayEpoch = "r", authorityEpoch = 2, generation = 1)))
        assertTrue(activity.running)
        assertEquals("thinking", activity.phase)
        assertEquals(1L, activity.generation)
        assertEquals(2L, activity.authorityEpoch)

        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "Hello "), seq = 2, replayEpoch = "r", authorityEpoch = 2, generation = 1)))
        assertEquals("streaming", activity.phase)
        assertEquals("Hello", activity.body)

        assertTrue(
            activity.accept(
                frame(
                    "tool.start",
                    mapOf("tool_id" to "tool-1", "name" to "terminal", "args" to mapOf("command" to "secret")),
                    seq = 3,
                    replayEpoch = "r",
                ),
            ),
        )
        assertEquals("tool", activity.phase)
        assertEquals("terminal", activity.toolName)
        assertNull(activity.percent)
        assertEquals("Hello", activity.body)

        assertTrue(
            activity.accept(
                frame(
                    "tool.progress",
                    mapOf("tool_id" to "tool-1", "name" to "terminal", "percent" to 42, "message" to "working"),
                    seq = 4,
                    replayEpoch = "r",
                ),
            ),
        )
        assertEquals(42, activity.percent)
        assertEquals("tool", activity.phase)

        assertTrue(
            activity.accept(
                frame(
                    "tool.complete",
                    mapOf("tool_id" to "tool-1", "name" to "terminal", "result" to mapOf("output" to "raw result")),
                    seq = 5,
                    replayEpoch = "r",
                ),
            ),
        )
        assertNull(activity.toolName)
        assertNull(activity.percent)
        assertEquals("thinking", activity.phase)
        assertEquals("Hello", activity.body)

        assertTrue(
            activity.accept(
                frame(
                    "message.complete",
                    mapOf("status" to "complete", "text" to "Final answer."),
                    seq = 6,
                    replayEpoch = "r",
                    authorityEpoch = 2,
                    generation = 1,
                ),
            ),
        )
        assertFalse(activity.running)
        assertEquals("completed", activity.phase)
        assertEquals("Final answer.", activity.body)
    }

    @Test
    fun terminalStatusesMapToInterruptedPausedAndFailed() {
        val interrupted = HermesActivity()
        assertTrue(start(interrupted))
        assertTrue(interrupted.accept(frame("message.complete", mapOf("status" to "interrupted", "text" to "partial"), authorityEpoch = 2, generation = 1)))
        assertFalse(interrupted.running)
        assertEquals("interrupted", interrupted.phase)
        assertEquals("partial", interrupted.body)

        val paused = HermesActivity()
        assertTrue(start(paused))
        assertTrue(paused.accept(frame("message.complete", mapOf("status" to "interrupted", "paused" to true, "text" to "partial"), authorityEpoch = 2, generation = 1)))
        assertFalse(paused.running)
        assertEquals("paused", paused.phase)
        assertEquals("partial", paused.body)

        val failed = HermesActivity()
        assertTrue(start(failed))
        assertTrue(failed.accept(frame("message.complete", mapOf("status" to "error", "error" to "boom"), authorityEpoch = 2, generation = 1)))
        assertFalse(failed.running)
        assertEquals("failed", failed.phase)
        assertEquals("", failed.body)

        val bareError = HermesActivity()
        assertTrue(start(bareError))
        assertTrue(bareError.accept(frame("message.delta", mapOf("text" to "partial answer"))))
        assertTrue(bareError.accept(frame("error", mapOf("message" to "boom"))))
        assertFalse(bareError.running)
        assertEquals("failed", bareError.phase)
        assertEquals("partial answer", bareError.body)
    }

    @Test
    fun authorityFenceRejectsStaleEpochAndGeneration() {
        val activity = HermesActivity()
        assertTrue(start(activity, authorityEpoch = 2, generation = 1))

        assertFalse(activity.accept(frame("message.complete", mapOf("text" to "STALE"), authorityEpoch = 1, generation = 1)))
        assertTrue(activity.running)
        assertEquals("thinking", activity.phase)
        assertEquals("", activity.body)

        assertTrue(activity.accept(frame("message.complete", mapOf("status" to "complete", "text" to "Correct"), authorityEpoch = 2, generation = 1)))
        assertFalse(activity.running)
        assertEquals("Correct", activity.body)

        val idle = HermesActivity()
        assertTrue(start(idle, authorityEpoch = 2, generation = 1))
        assertFalse(idle.accept(frame("session.info", mapOf("running" to false, "execution_generation" to 0))))
        assertTrue(idle.running)
        assertTrue(idle.accept(frame("session.info", mapOf("running" to false, "execution_generation" to 1))))
        assertFalse(idle.running)
    }

    @Test
    fun admissionOnlyAndUnstampedOutputFollowsOfficialFence() {
        val activity = HermesActivity()
        assertTrue(start(activity, authorityEpoch = 2, generation = 1))

        // 只有准入标识而无执行代数，不能建立新回合。
        assertFalse(
            activity.accept(
                mapOf(
                    "type" to "session.info",
                    "session_id" to "chat",
                    "admission_id" to "a",
                    "authority_epoch" to null,
                    "payload" to mapOf("running" to false, "execution_generation" to 1),
                ),
            ),
        )
        assertTrue(activity.running)

        // 兼容无印记的普通输出。
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "Hello "))))
        assertEquals("Hello", activity.body)

        // 已绑定执行者后，生命周期帧必须带印记。
        assertFalse(activity.accept(frame("message.start", mapOf("turn_id" to "t2"))))
    }

    @Test
    fun newAuthorityAfterTerminalResetsAndOldGenerationCompletionIsRejected() {
        val activity = HermesActivity()
        assertTrue(start(activity, authorityEpoch = 2, generation = 1))
        assertTrue(activity.accept(frame("message.error", mapOf("message" to "boom"), authorityEpoch = 2, generation = 1)))
        assertEquals("failed", activity.phase)
        assertTrue(activity.accept(frame("message.start", mapOf("turn_id" to "t2"), authorityEpoch = 3, generation = 2)))
        assertEquals("thinking", activity.phase)
        assertTrue(activity.running)
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "Fresh"), authorityEpoch = 3, generation = 2)))
        assertEquals("Fresh", activity.body)

        val oldCompletion = HermesActivity()
        assertTrue(start(oldCompletion, authorityEpoch = 2, generation = 1))
        assertFalse(oldCompletion.accept(frame("message.complete", mapOf("text" to "OLD"), generation = 0)))
        assertTrue(oldCompletion.running)
        assertEquals("", oldCompletion.body)
    }

    @Test
    fun replayOrderingRejectsDuplicateOutOfOrderAndRetiredEpoch() {
        val activity = HermesActivity()
        assertTrue(activity.accept(frame("message.start", seq = 5, replayEpoch = "r1", authorityEpoch = 2, generation = 1)))
        assertFalse(activity.accept(frame("message.delta", mapOf("text" to "dup"), seq = 5, replayEpoch = "r1")))
        assertFalse(activity.accept(frame("message.delta", mapOf("text" to "old"), seq = 4, replayEpoch = "r1")))
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "ok"), seq = 6, replayEpoch = "r1")))
        assertEquals("ok", activity.body)

        assertTrue(activity.accept(frame("message.start", mapOf("turn_id" to "t2"), seq = 1, replayEpoch = "r2", authorityEpoch = 3, generation = 2)))
        assertFalse(activity.accept(frame("message.delta", mapOf("text" to "stale"), seq = 99, replayEpoch = "r1")))
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "fresh"), seq = 2, replayEpoch = "r2")))
        assertEquals("fresh", activity.body)
    }

    @Test
    fun deltaUtf16OffsetAndSegmentDedupe() {
        val activity = HermesActivity()
        assertTrue(start(activity, turnId = "t", seq = 1, replayEpoch = "r"))

        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 0, "text" to "Hello. "), seq = 2, replayEpoch = "r")))
        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 4, "text" to "lo World. "), seq = 3, replayEpoch = "r")))
        assertEquals("Hello. World.", activity.body)

        // 同一片段以新序号重发也要去重。
        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 0, "text" to "Hello. "), seq = 4, replayEpoch = "r")))
        assertEquals("Hello. World.", activity.body)

        // 新片段另起一段。
        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 1, "offset" to 0, "text" to "Second."), seq = 5, replayEpoch = "r")))
        assertEquals("Hello. World. \n\nSecond.", activity.body)

        // 以最终正文替换增量文本。
        assertTrue(activity.accept(frame("message.complete", mapOf("status" to "complete", "text" to "Final."), seq = 6, replayEpoch = "r", authorityEpoch = 2, generation = 1)))
        assertEquals("Final.", activity.body)
    }

    @Test
    fun utf16SurrogateOffsetsAndInterimSeals() {
        val activity = HermesActivity()
        assertTrue(start(activity, turnId = "t"))
        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 0, "text" to "Go 🚀 now. "))))
        assertTrue(activity.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 3, "text" to "🚀 now. Fast. "))))
        assertEquals("Go 🚀 now. Fast.", activity.body)

        val commentary = HermesActivity()
        assertTrue(start(commentary, turnId = "t"))
        assertTrue(commentary.accept(frame("message.delta", mapOf("turn_id" to "t", "segment" to 0, "offset" to 0, "text" to "First. "))))
        assertTrue(
            commentary.accept(
                frame(
                    "message.interim",
                    mapOf("turn_id" to "t", "segment" to 0, "text" to "Interim. ", "already_streamed" to false),
                ),
            ),
        )
        assertEquals("First. \n\nInterim.", commentary.body)
        // 已封闭片段的回放不能重复追加。
        assertTrue(
            commentary.accept(
                frame(
                    "message.interim",
                    mapOf("turn_id" to "t", "segment" to 0, "text" to "Interim. ", "already_streamed" to false),
                ),
            ),
        )
        assertEquals("First. \n\nInterim.", commentary.body)
    }

    @Test
    fun bodyStaysSafeAndLimitedTo140Utf16Units() {
        val activity = HermesActivity()
        assertTrue(start(activity))
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "answer"))))
        assertTrue(activity.accept(frame("reasoning.delta", mapOf("text" to "SECRET REASONING"))))
        assertTrue(activity.accept(frame("tool.start", mapOf("tool_id" to "x", "name" to "terminal", "args" to mapOf("command" to "SECRET TOOL ARGS")))))
        assertTrue(activity.accept(frame("tool.complete", mapOf("tool_id" to "x", "name" to "terminal", "result" to "SECRET TOOL RESULT"))))
        assertTrue(activity.accept(frame("tool.output_risk", mapOf("text" to "SECRET RISK"))))
        assertTrue(activity.accept(frame("approval.request", mapOf("prompt_id" to "p", "command" to "SECRET COMMAND"))))
        assertEquals("answer", activity.body)

        val long = HermesActivity()
        assertTrue(start(long))
        assertTrue(long.accept(frame("message.delta", mapOf("text" to "a".repeat(200)))))
        assertEquals(140, long.body.length)
        assertEquals("a".repeat(140), long.body)
    }

    @Test
    fun restoreReadsCanonicalSnapshotAndOrdering() {
        val activity = HermesActivity()
        activity.restore(
            mapOf(
                "session_id" to "chat",
                "running" to true,
                "authority_epoch" to 4L,
                "execution_generation" to 7L,
                "replay_epoch" to "r",
                "last_sequence" to 10L,
                "display_messages" to listOf(
                    mapOf("role" to "user", "text" to "hello"),
                    mapOf("role" to "assistant", "text" to "old answer"),
                    mapOf(
                        "role" to "assistant",
                        "content" to listOf(
                            mapOf("type" to "text", "text" to "Latest answer"),
                            mapOf("type" to "reasoning", "text" to "SECRET"),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(activity.running)
        assertEquals("thinking", activity.phase)
        assertEquals("Latest answer", activity.body)
        assertEquals(7L, activity.generation)
        assertEquals(4L, activity.authorityEpoch)
        assertFalse(activity.accept(frame("message.delta", mapOf("text" to "dup"), seq = 10, replayEpoch = "r")))
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to " next"), seq = 11, replayEpoch = "r")))
        assertEquals("Latest answer next", activity.body)
        assertFalse(activity.accept(frame("message.delta", mapOf("text" to "wrong"), session = "other", seq = 12, replayEpoch = "r")))

        val idle = HermesActivity()
        idle.restore(
            mapOf(
                "session_id" to "chat",
                "running" to false,
                "authority_epoch" to 1,
                "execution_generation" to 2,
                "messages" to listOf(
                    mapOf("role" to "assistant", "content" to "Completed reply"),
                ),
            ),
        )
        assertFalse(idle.running)
        assertEquals("idle", idle.phase)
        assertEquals("Completed reply", idle.body)

        val paused = HermesActivity()
        paused.restore(
            mapOf(
                "session_id" to "chat",
                "running" to true,
                "authority_epoch" to 2,
                "execution_generation" to 1,
                "prompts" to listOf(mapOf("kind" to "approval", "prompt_id" to "p")),
            ),
        )
        assertTrue(paused.running)
        assertEquals("paused", paused.phase)
    }

    @Test
    fun promptEventsAndUnknownEventsAreAcceptedForRouting() {
        val activity = HermesActivity()
        assertTrue(start(activity))
        assertTrue(
            activity.accept(
                frame("approval.request", mapOf("prompt_id" to "p", "command" to "ls")),
            ),
        )
        assertTrue(activity.running)
        assertEquals("paused", activity.phase)

        assertTrue(activity.accept(frame("approval.settled", mapOf("prompt_id" to "p"))))
        assertTrue(activity.running)
        assertEquals("thinking", activity.phase)

        assertTrue(activity.accept(frame("clarify.request", mapOf("prompt_id" to "c", "question" to "Which?"))))
        assertEquals("paused", activity.phase)
        assertTrue(activity.accept(frame("clarify.settled", mapOf("prompt_id" to "c"))))
        assertEquals("thinking", activity.phase)

        val before = activity.phase
        assertTrue(activity.accept(frame("dashboard.new_session_requested", mapOf("reason" to "ui"))))
        assertEquals(before, activity.phase)
    }

    @Test
    fun resetClearsAllState() {
        val activity = HermesActivity()
        assertTrue(start(activity, turnId = "t", seq = 1, replayEpoch = "r"))
        assertTrue(activity.accept(frame("message.delta", mapOf("text" to "Hello"), seq = 2, replayEpoch = "r")))
        assertTrue(activity.accept(frame("tool.start", mapOf("tool_id" to "x", "name" to "terminal"), seq = 3, replayEpoch = "r")))

        activity.reset()
        assertFalse(activity.running)
        assertEquals("idle", activity.phase)
        assertEquals("", activity.body)
        assertNull(activity.toolName)
        assertNull(activity.percent)
        assertNull(activity.generation)
        assertNull(activity.authorityEpoch)

        // 重置后允许从新会话的第一个序号开始。
        assertTrue(activity.accept(frame("message.start", session = "another", seq = 1, replayEpoch = "r1", authorityEpoch = 1, generation = 0)))
        assertEquals("thinking", activity.phase)
    }

    @Test
    fun malformedInputsNeverThrow() {
        val activity = HermesActivity()
        assertFalse(activity.accept(emptyMap()))
        assertFalse(activity.accept(mapOf("type" to 3)))
        assertFalse(activity.accept(mapOf("type" to "message.delta", "session_id" to 7)))
        assertTrue(activity.accept(mapOf("type" to "message.start", "payload" to "not-a-map")))
        assertTrue(activity.accept(mapOf("type" to "message.delta", "payload" to listOf(1, 2, 3), "seq" to "bad")))
        assertTrue(activity.accept(mapOf("type" to "message.delta", "payload" to mapOf("text" to mapOf("secret" to "x")))))
        assertTrue(activity.accept(mapOf("type" to "message.delta", "payload" to mapOf("text" to listOf(mapOf("type" to "tool_call", "text" to "SECRET"))))))
        assertEquals("", activity.body)
        assertTrue(activity.accept(mapOf("type" to "unknown.event", "payload" to mapOf("x" to listOf(1, 2)))))
        activity.restore(mapOf())
        assertFalse(activity.running)
        assertEquals("idle", activity.phase)
        assertEquals("", activity.body)
        assertNull(activity.generation)
        assertNull(activity.authorityEpoch)
    }
}
