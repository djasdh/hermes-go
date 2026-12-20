package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.HermesCoordinator
import io.github.djasdh.hermes_go.hermes.StateChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesCoordinatorContractTest {
    private companion object {
        const val EPOCH = "11111111-1111-4111-8111-111111111111"
        const val EPOCH_B = "22222222-2222-4222-8222-222222222222"
    }

    private val epoch = EPOCH
    private val epochB = EPOCH_B

    private fun assistantMessage(
        text: String? = null,
        pending: Boolean? = null,
        hidden: Boolean? = null,
        error: String? = null,
        interrupted: Boolean? = null,
        continued: Boolean? = null,
        parts: List<Map<String, Any?>>? = null,
        role: String = "assistant",
    ): Map<String, Any?> = buildMap {
        put("id", "m-${text.hashCode()}-${role.hashCode()}")
        put("role", role)
        put("parts", parts ?: listOfNotNull(text?.let { mapOf("type" to "text", "text" to it) }))
        if (pending != null) put("pending", pending)
        if (hidden != null) put("hidden", hidden)
        if (error != null) put("error", error)
        if (interrupted != null) put("interrupted", interrupted)
        if (continued != null) put("continued", continued)
    }

    private fun approvalPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 7L,
        choices: List<String> = listOf("once", "deny"),
        approvalKind: Any? = if (requestId == null) "approval" else null,
        needsReview: Boolean = choices.any { it != "once" && it != "deny" },
        freeForm: Boolean = false,
        multiSelect: Boolean = false,
        questions: List<Map<String, Any?>> = emptyList(),
        session: String = "sess-1",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "approval",
        "approvalKind" to approvalKind,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "session_id" to session,
        "choices" to choices,
        "needsReview" to needsReview,
        "freeForm" to freeForm,
        "multiSelect" to multiSelect,
        "questions" to questions,
        "command" to "echo SYNTHETIC-SECRET-COMMAND",
        "description" to "私密描述 SYNTHETIC-SECRET-DESCRIPTION",
    ) + extra

    private fun clarifyPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 8L,
        choices: List<String> = listOf("staging", "production"),
        question: String = "部署到哪个环境？",
        questions: List<Map<String, Any?>>? = null,
        freeForm: Boolean = choices.isEmpty(),
        multiSelect: Boolean = false,
        needsReview: Boolean = (questions?.size ?: 1) > 1 || multiSelect,
        session: String = "sess-1",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> {
        val questionMaps = questions ?: listOf(
            linkedMapOf(
                "qid" to promptId,
                "question" to question,
                "choices" to choices,
                "freeForm" to freeForm,
                "multiSelect" to multiSelect,
            ),
        )
        return linkedMapOf(
            "kind" to "clarify",
            "approvalKind" to null,
            "prompt_id" to promptId,
            "requestId" to requestId,
            "execution_generation" to generation,
            "session_id" to session,
            "choices" to choices,
            "needsReview" to needsReview,
            "freeForm" to freeForm,
            "multiSelect" to multiSelect,
            "questions" to questionMaps,
        ) + extra
    }

    private fun changed(
        session: String = "sess-1",
        profile: String = "default",
        epoch: Any? = EPOCH,
        version: Long,
        baseVersion: Long,
        patch: Map<String, Any?> = emptyMap(),
        messageStart: Long? = null,
        messageTail: List<Any?>? = null,
    ): Map<String, Any?> = buildMap {
        put("epoch", epoch)
        put("profile", profile)
        put("session_id", session)
        put("stored_session_id", null)
        put("version", version)
        put("baseVersion", baseVersion)
        put("patch", patch)
        if (messageStart != null || messageTail != null) {
            put("messageStart", messageStart ?: 0L)
            put("messageTail", messageTail ?: emptyList<Any?>())
        }
    }

    private fun initialState(
        state: Map<String, Any?> = emptyMap(),
        session: String = "sess-1",
        profile: String = "default",
        epoch: Any = EPOCH,
        version: Long = 1,
    ): Map<String, Any?> {
        val patch = LinkedHashMap<String, Any?>()
        var messages: List<Any?>? = null
        for ((key, value) in state) {
            if (key == "messages") {
                messages = value as? List<Any?>
            } else {
                patch[key] = value
            }
        }
        return if (messages != null) {
            changed(session, profile, epoch, version, 0, patch, 0L, messages)
        } else {
            changed(session, profile, epoch, version, 0, patch)
        }
    }

    private fun snapshot(
        state: Map<String, Any?>,
        session: String = "sess-1",
        profile: String = "default",
        epoch: Any = EPOCH,
        version: Long = 1,
    ): Map<String, Any?> = mapOf(
        "epoch" to epoch,
        "profile" to profile,
        "session_id" to session,
        "stored_session_id" to null,
        "version" to version,
        "state" to state,
    )

    private fun newCoordinator(epoch: String = EPOCH): HermesCoordinator =
        HermesCoordinator().also { assertTrue(it.bindConnectionEpoch(epoch)) }

    private inner class Flow(
        val coordinator: HermesCoordinator,
        val session: String = "sess-1",
        val profile: String = "default",
        val epoch: String = EPOCH,
    ) {
        var version = 0L

        fun start(state: Map<String, Any?> = emptyMap()): StateChange {
            if (coordinator.connectionEpoch != epoch) {
                assertTrue(coordinator.bindConnectionEpoch(epoch))
            }
            version = 1L
            return coordinator.applyChanged(
                initialState(state, session, profile, epoch, version),
            )
        }

        fun emit(
            patch: Map<String, Any?> = emptyMap(),
            messageStart: Long? = null,
            messageTail: List<Any?>? = null,
        ): StateChange {
            val base = version
            version += 1
            return coordinator.applyChanged(
                changed(session, profile, epoch, version, base, patch, messageStart, messageTail),
            )
        }
    }

    private fun cardOf(coordinator: HermesCoordinator): Map<String, Any?> {
        val card = coordinator.card
        assertNotNull("应有通知卡片", card)
        CardInvariants.validate(card, "contract")
        return card!!
    }

    private fun phoneData(card: Map<String, Any?>): Map<*, *>? {
        val extensions = card["extensions"] as? Map<*, *> ?: return null
        val entry = extensions[CardInvariants.PHONE] as? Map<*, *> ?: return null
        return entry["data"] as? Map<*, *>
    }

    private fun answerParams(call: Pair<String, Map<String, Any?>>): Map<String, Any?> = call.second

    private fun interruptParams(call: Pair<String, Map<String, Any?>>): Map<String, Any?> =
        call.second["params"] as Map<String, Any?>

    @Test
    fun versionedStateDismissalLastsOneTurnAndStaleSnapshotCannotReviveOldTurn() {
        val c = newCoordinator()
        val flow = Flow(c)
        val prompt = approvalPrompt("prompt-approval-simple")
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(prompt)))
        assertNotNull(c.respond("approve:prompt-approval-simple"))
        val ticket = c.turn!!
        c.dismiss(ticket)
        assertNull(c.card)
        assertNull(c.respond("approve:prompt-approval-simple"))

        // 同版本完整快照不应让已关闭的当前回合重新弹出。
        val same = snapshot(
            mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(prompt)),
            version = 1,
        )
        assertFalse(c.applyState(same))
        assertNull(c.card)

        flow.emit(
            mapOf("busy" to true, "executionGeneration" to 8L, "prompts" to emptyList<Any?>()),
            messageStart = 0,
            messageTail = listOf(assistantMessage("新回合", pending = true)),
        )
        val newTurn = cardOf(c)
        assertEquals("Hermes Go · 回复中", newTurn["title"])
        // 旧回合的关闭票据不影响新回合；旧快照（version=1）也不能回退新状态。
        c.dismiss(ticket)
        assertNotNull(c.card)
        assertFalse(c.applyState(same))
        val interrupt = c.respond("interrupt")!!
        CardInvariants.validateCallShape(interrupt, "new turn interrupt")
        assertEquals("desktop.request", interrupt.first)
        assertEquals(
            mapOf(
                "method" to "session.interrupt",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "execution_generation" to 8L,
                    "profile" to "default",
                ),
                "epoch" to epoch,
            ),
            interrupt.second,
        )
        assertNull(c.respond("approve:prompt-approval-simple"))
    }

    @Test
    fun baseVersionZeroReplacesStateOnlyAboveThePublishedVersion() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        flow.emit(
            patch = mapOf("busy" to true),
            messageStart = 0,
            messageTail = listOf(assistantMessage("第一段", pending = false)),
        )
        assertEquals("第一段", cardOf(c)["body"])

        // 同一连接内，缓存重建的完整帧可以跳过缺失的版本；旧帧不能复活上轮通知。
        for (version in listOf(1L, 2L)) {
            assertEquals(StateChange.Ignored, c.applyChanged(
                changed(version = version, baseVersion = 0, patch = mapOf("busy" to false)),
            ))
        }
        assertEquals("第一段", cardOf(c)["body"])
        val reset = c.applyChanged(
            changed(version = 5, baseVersion = 0, patch = mapOf("busy" to false, "executionGeneration" to 9L),
                messageStart = 0, messageTail = listOf(assistantMessage("重置完成", pending = false))),
        )
        assertEquals(StateChange.Applied("sess-1", "default"), reset)
        assertEquals("重置完成", cardOf(c)["body"])
        assertNull(c.respond("interrupt"))

        val next = c.applyChanged(
            changed(version = 6, baseVersion = 5, patch = mapOf("busy" to true, "executionGeneration" to 10L)),
        )
        assertEquals(StateChange.Applied("sess-1", "default"), next)
        assertEquals(10L, interruptParams(c.respond("interrupt")!!)["execution_generation"])
    }

    @Test
    fun desktopTurnProjectsCardAndLiveUpdateAcrossMessagesAndToolProgress() {
        val c = newCoordinator()
        val flow = Flow(c)
        assertNull(c.card)
        assertNull(c.respond("interrupt"))

        flow.start(mapOf("busy" to true, "executionGeneration" to 7L, "title" to "会话标题"))
        var card = cardOf(c)
        assertEquals("Hermes Go · 思考中", card["title"])
        assertEquals("正在处理任务", card["body"])
        assertEquals("sess-1", card["sessionId"])
        assertNull(card["kind"])
        assertEquals(listOf(mapOf("id" to "interrupt", "text" to "停止任务")), card["actions"])
        val live0 = CardInvariants.liveData(card)
        assertEquals("思考中", live0["shortText"])
        assertEquals(true, live0["ongoing"])
        assertEquals(false, live0["promote"])
        assertFalse(live0.containsKey("percent"))

        val interrupt = c.respond("interrupt")
        assertNotNull(interrupt)
        CardInvariants.validateCallShape(interrupt!!, "interrupt")
        assertEquals("desktop.request", interrupt.first)
        assertEquals(
            mapOf(
                "method" to "session.interrupt",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "execution_generation" to 7L,
                    "profile" to "default",
                ),
                "epoch" to epoch,
            ),
            interrupt.second,
        )
        assertNull(c.respond("open"))
        assertNull(c.respond("once"))
        assertEquals(interrupt, c.respond("interrupt", "ignored"))

        val unicode = "正在分析：中文、emoji 🚀、组合 e\u0301、RTL \u05e9\u05dc\u05d5\u05dd、代理对 \ud83d\udee0\ufe0f。"
        flow.emit(messageStart = 0, messageTail = listOf(assistantMessage(unicode, pending = true)))
        card = cardOf(c)
        assertEquals("Hermes Go · 回复中", card["title"])
        val body = card["body"] as String
        assertTrue(body.contains("中文"))
        assertTrue(body.contains("🚀"))
        assertTrue(body.contains("e\u0301"))
        assertTrue(body.contains("\u05e9\u05dc\u05d5\u05dd"))
        assertTrue(body.length <= 140)
        assertEquals("回复中", CardInvariants.liveData(card)["shortText"])
        assertFalse(CardInvariants.liveData(card).containsKey("percent"))

        flow.emit(mapOf("toolProgress" to mapOf("tool-1" to mapOf("message" to "运行中", "percent" to 50))))
        card = cardOf(c)
        assertEquals("Hermes Go · 执行中", card["title"])
        assertEquals("执行中", CardInvariants.liveData(card)["shortText"])
        assertEquals(true, CardInvariants.liveData(card)["promote"])
        assertEquals(50, CardInvariants.liveData(card)["percent"])
        assertTrue((card["body"] as String).length <= 140)

        val phoneCall = mapOf("type" to "tool-call", "toolName" to "phone_apps")
        flow.emit(messageStart = 0, messageTail = listOf(assistantMessage(parts = listOf(phoneCall))))
        assertEquals(false, CardInvariants.liveData(cardOf(c))["promote"])
        flow.emit(messageStart = 0, messageTail = listOf(assistantMessage(parts = listOf(phoneCall + ("result" to "ok")))))
        assertEquals(true, CardInvariants.liveData(cardOf(c))["promote"])

        // 越界 percent 必须收敛到 0..100，不直接透传。
        flow.emit(mapOf("toolProgress" to mapOf("tool-1" to mapOf("message" to "越界", "percent" to 125))))
        card = cardOf(c)
        assertEquals(100, CardInvariants.liveData(card)["percent"])

        flow.emit(
            mapOf("toolProgress" to emptyMap<String, Any?>()),
            messageStart = 0,
            messageTail = listOf(assistantMessage(unicode, pending = false)),
        )
        card = cardOf(c)
        assertEquals("Hermes Go · 思考中", card["title"])
        assertFalse(CardInvariants.liveData(card).containsKey("percent"))
        assertFalse(CardInvariants.liveData(card)["promote"] as Boolean)

        flow.emit(
            mapOf("busy" to false),
            messageStart = 0,
            messageTail = listOf(assistantMessage("部署完成 ✅", pending = false)),
        )
        card = cardOf(c)
        assertEquals("Hermes Go · 已完成", card["title"])
        assertEquals("部署完成 ✅", card["body"])
        assertEquals("turnDone", card["kind"])
        assertTrue(CardInvariants.actionIds(card).isEmpty())
        val terminal = CardInvariants.liveData(card)
        assertEquals("已完成", terminal["shortText"])
        assertEquals(false, terminal["ongoing"])
        assertEquals(false, terminal["promote"])
        assertFalse(terminal.containsKey("percent"))
        assertNull(c.respond("interrupt"))
        CardInvariants.validateCallShape(interrupt, "interrupt")
    }

    @Test
    fun failureAndInterruptedComeFromLastMessageNotNullStateStatusOrPreviousTurn() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        flow.emit(
            mapOf("busy" to false, "status" to "completed", "error" to "state-level-error"),
            messageStart = 0,
            messageTail = listOf(assistantMessage("部分回复", pending = false, error = "模型失败")),
        )
        var card = cardOf(c)
        assertEquals("Hermes Go · 失败", card["title"])
        assertEquals("turnError", card["kind"])
        assertEquals("部分回复", card["body"])
        assertFalse(CardInvariants.stableString(card).contains("模型失败"))
        assertFalse(CardInvariants.stableString(card).contains("state-level-error"))

        val c2 = newCoordinator()
        val flow2 = Flow(c2)
        flow2.start(mapOf("busy" to true, "executionGeneration" to 8L))
        flow2.emit(
            mapOf("busy" to false),
            messageStart = 0,
            messageTail = listOf(assistantMessage("被停止前", pending = false, interrupted = true)),
        )
        card = cardOf(c2)
        assertEquals("Hermes Go · 已中断", card["title"])
        assertNull(card["kind"])

        // 上一轮的完成/错误结果不能被新一轮（最后一条是用户消息）捞回来。
        val c3 = newCoordinator()
        val flow3 = Flow(c3)
        flow3.start(mapOf("busy" to true, "executionGeneration" to 1L))
        flow3.emit(
            messageStart = 0,
            messageTail = listOf(assistantMessage("上一轮完成", pending = false, error = "旧错误")),
        )
        flow3.emit(
            mapOf("busy" to true, "executionGeneration" to 2L),
            messageStart = 0,
            messageTail = listOf(
                assistantMessage("上一轮完成", pending = false, error = "旧错误"),
                assistantMessage("新的用户问题", role = "user"),
            ),
        )
        card = cardOf(c3)
        assertEquals("Hermes Go · 思考中", card["title"])
        assertEquals("正在处理任务", card["body"])
        assertNull(card["kind"])
    }

    @Test
    fun longUnicodeBodyIsCappedWithoutSplittingSurrogatePairs() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        val text = "中文🚀e\u0301" + "长文本".repeat(70) + "🔥尾部"
        flow.emit(
            patch = mapOf("busy" to true),
            messageStart = 0,
            messageTail = listOf(assistantMessage(text, pending = true)),
        )
        val card = cardOf(c)
        val body = card["body"] as String
        assertTrue(body.length <= 140)
        assertFalse(body.endsWith("\uD83D"))
        assertTrue(text.startsWith(body))
        assertTrue(CardInvariants.jsonSafe(card))
        assertEquals(card["title"], CardInvariants.liveData(card)["shortText"]?.let { "Hermes Go · $it" })
    }

    @Test
    fun approvalPromptOnlyExposesSafeChoicesAndBuildsDesktopAnswer() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt(
                        "prompt-approval-simple",
                        extra = mapOf(
                            "command" to "echo SYNTHETIC-SECRET-COMMAND",
                            "description" to "私密描述 SYNTHETIC-SECRET-DESCRIPTION",
                        ),
                    ),
                ),
            ),
        )
        var card = cardOf(c)
        assertEquals("Hermes Go · 待授权", card["title"])
        assertEquals("请求授权执行敏感操作", card["body"])
        assertEquals("approval", card["kind"])
        assertEquals("sess-1", card["sessionId"])
        assertEquals(
            listOf(
                mapOf("id" to "approve:prompt-approval-simple", "text" to "允许一次"),
                mapOf("id" to "reject:prompt-approval-simple", "text" to "拒绝"),
                mapOf("id" to "open", "text" to "查看详情"),
            ),
            card["actions"],
        )
        val live = CardInvariants.liveData(card)
        assertEquals("待授权", live["shortText"])
        assertEquals(true, live["ongoing"])
        assertEquals(true, live["promote"])
        assertFalse(live.containsKey("percent"))

        val serialized = CardInvariants.stableString(card)
        assertFalse(serialized.contains("SYNTHETIC-SECRET-COMMAND"))
        assertFalse(serialized.contains("SYNTHETIC-SECRET-DESCRIPTION"))
        assertFalse(serialized.contains("echo "))
        assertFalse(CardInvariants.stableString(card - "actions").contains("prompt-approval-simple"))
        assertNull(c.respond("approve:another-request"))

        val once = c.respond("approve:prompt-approval-simple")
        assertNotNull(once)
        CardInvariants.validateCallShape(once!!, "approval once")
        assertEquals("desktop.answer", once.first)
        assertEquals(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to 7L,
                "prompt_id" to "prompt-approval-simple",
                "requestId" to null,
                "kind" to "approval",
                "answer" to "once",
                "profile" to "default",
                "epoch" to epoch,
            ),
            once.second,
        )
        val deny = c.respond("reject:prompt-approval-simple", "文本参数应被忽略")
        assertEquals("deny", answerParams(deny!!)["answer"])
        assertNull(c.respond("open"))
        assertNull(c.respond("session"))
        assertNull(c.respond("always"))
        assertNull(c.respond("reply", "文本"))
        // 回执构造无副作用，等待 Node 发布新状态前卡片保持不变。
        card = cardOf(c)
        assertEquals(
            listOf("approve:prompt-approval-simple", "reject:prompt-approval-simple", "open"),
            CardInvariants.actionIds(card),
        )

        // 通知只展示请求实际提供的短决策：长期/会话授权与永远授权按钮绝不出现。
        val c2 = newCoordinator()
        val flow2 = Flow(c2)
        flow2.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt(
                        "prompt-approval-1",
                        choices = listOf("once", "deny", "session", "always"),
                        needsReview = true,
                    ),
                ),
            ),
        )
        val restricted = cardOf(c2)
        assertEquals(
            listOf("approve:prompt-approval-1", "reject:prompt-approval-1", "open"),
            CardInvariants.actionIds(restricted),
        )
        assertEquals(
            listOf("允许一次", "拒绝", "查看详情"),
            (restricted["actions"] as List<*>).map { (it as Map<*, *>)["text"] },
        )
        assertNull(c2.respond("session"))
        assertNull(c2.respond("always"))
        val restrictedOnce = c2.respond("approve:prompt-approval-1")
        assertNotNull(restrictedOnce)
        assertEquals("once", answerParams(restrictedOnce!!)["answer"])
        val restrictedDeny = c2.respond("reject:prompt-approval-1")
        assertEquals("deny", answerParams(restrictedDeny!!)["answer"])
    }

    @Test
    fun promptChangesFollowNodeStateAndSettlementRejectsOldPrompt() {
        val c = newCoordinator()
        val flow = Flow(c)
        val first = approvalPrompt("prompt-1")
        val second = approvalPrompt("prompt-2", requestId = "srv-2", generation = null, session = "sess-1")
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(first)))
        assertEquals("approval", cardOf(c)["kind"])

        flow.emit(mapOf("toolProgress" to emptyMap<String, Any?>()))
        assertEquals("approval", cardOf(c)["kind"])

        flow.emit(mapOf("prompts" to listOf(second)))
        val replaced = cardOf(c)
        assertEquals(listOf("approve:prompt-2", "reject:prompt-2", "open"), CardInvariants.actionIds(replaced))
        assertNull(c.respond("approve:prompt-1"))

        flow.emit(mapOf("prompts" to emptyList<Any?>()))
        val after = cardOf(c)
        assertNull(after["kind"])
        assertEquals("思考中", CardInvariants.liveData(after)["shortText"])
        assertNull(c.respond("approve:prompt-2"))
        assertNull(c.respond("reject:prompt-2"))
    }

    @Test
    fun notificationOwnsFirstPromptWhileAnotherIsQueued() {
        val c = newCoordinator()
        val flow = Flow(c)
        val first = approvalPrompt("prompt-approval-simple-1", requestId = "srv-approval-simple-1", generation = null)
        val second = approvalPrompt(
            "prompt-approval-access-1",
            requestId = "srv-approval-access-1",
            generation = null,
            choices = listOf("once", "deny", "always"),
            approvalKind = "access",
            extra = mapOf("path" to "/root/workspace/secrets"),
        )
        flow.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(first, second),
            ),
        )
        assertEquals("prompt-approval-simple-1", c.prompt?.promptId)
        assertNull(c.respond("approve:prompt-approval-access-1"))
        val firstAnswer = c.respond("approve:prompt-approval-simple-1")
        assertNotNull(firstAnswer)
        CardInvariants.validateCallShape(firstAnswer!!, "first answer")
        assertEquals("srv-approval-simple-1", firstAnswer.second["requestId"])
        // 通知仍指向第一张卡；Kotlin 不会偷偷切换或结算队列。
        assertEquals("prompt-approval-simple-1", c.prompt?.promptId)

        flow.emit(mapOf("prompts" to listOf(second)))
        assertEquals("prompt-approval-access-1", c.prompt?.promptId)
        assertEquals(listOf("reject:prompt-approval-access-1", "open"), CardInvariants.actionIds(cardOf(c)))
        val secondAnswer = c.respond("reject:prompt-approval-access-1")
        assertNotNull(secondAnswer)
        assertEquals("deny", answerParams(secondAnswer!!)["answer"])
    }

    @Test
    fun serverApprovalAndAccessPromptsBuildDesktopAnswerReceipts() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt(
                        "prompt-approval-simple-1",
                        requestId = "srv-approval-simple-1",
                        generation = null,
                        extra = mapOf("command" to "echo SYNTHETIC-SECRET-TOKEN"),
                    ),
                ),
            ),
        )
        var card = cardOf(c)
        assertEquals("Hermes Go · 待授权", card["title"])
        assertEquals("请求授权执行敏感操作", card["body"])
        assertEquals(
            listOf("approve:prompt-approval-simple-1", "reject:prompt-approval-simple-1", "open"),
            CardInvariants.actionIds(card),
        )
        val serialized = CardInvariants.stableString(card)
        assertFalse(serialized.contains("SYNTHETIC-SECRET-TOKEN"))
        assertFalse(serialized.contains("srv-approval-simple-1"))

        val once = c.respond("approve:prompt-approval-simple-1")
        assertNotNull(once)
        CardInvariants.validateCallShape(once!!, "server approval")
        assertEquals("desktop.answer", once.first)
        assertEquals(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to null,
                "prompt_id" to "prompt-approval-simple-1",
                "requestId" to "srv-approval-simple-1",
                "kind" to "approval",
                "answer" to "once",
                "profile" to "default",
                "epoch" to epoch,
            ),
            once.second,
        )
        val deny = c.respond("reject:prompt-approval-simple-1")
        assertEquals("deny", answerParams(deny!!)["answer"])
        assertNull(c.respond("open"))

        val c2 = newCoordinator()
        Flow(c2).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt(
                        "prompt-approval-access-1",
                        requestId = "srv-approval-access-1",
                        generation = null,
                        choices = listOf("once", "deny", "always"),
                        approvalKind = "access",
                        extra = mapOf("path" to "/root/workspace/secrets"),
                    ),
                ),
            ),
        )
        card = cardOf(c2)
        assertEquals("请求访问文件夹", card["body"])
        assertEquals(listOf("reject:prompt-approval-access-1", "open"), CardInvariants.actionIds(card))
        assertFalse(CardInvariants.stableString(card).contains("/root/workspace/secrets"))
        assertNull(c2.respond("approve:prompt-approval-access-1"))
        assertNull(c2.respond("always"))
        assertEquals("deny", answerParams(c2.respond("reject:prompt-approval-access-1")!!)["answer"])

        // 缺少 Node 明确判定字段的投影整体忽略，不尝试从旧 request 形状推导。
        val c3 = newCoordinator()
        c3.applyChanged(
            initialState(
                mapOf(
                    "busy" to false,
                    "prompts" to listOf(
                        approvalPrompt("prompt-bad-access", requestId = "srv-bad-access", generation = null) - "needsReview",
                        approvalPrompt("prompt-bad", choices = listOf("once", "root")) + mapOf("choices" to "bad"),
                    ),
                ),
            ),
        )
        assertNull(c3.card)
        assertNull(c3.prompt)
    }

    @Test
    fun clarifyPromptsEnforceLockScreenChoicesAndSendComplexBatchesToApp() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "prompt-clarify-1",
                        choices = listOf("staging", "production", "本地开发环境（仅用于验证）"),
                    ),
                ),
            ),
        )
        var card = cardOf(c)
        assertEquals("Hermes Go · 待回复", card["title"])
        assertEquals("部署到哪个环境？", card["body"])
        assertEquals("input", card["kind"])
        assertEquals(
            listOf(
                mapOf("id" to "choice:0", "text" to "staging"),
                mapOf("id" to "choice:1", "text" to "production"),
                mapOf("id" to "open", "text" to "查看问题"),
            ),
            card["actions"],
        )
        assertEquals("待回复", CardInvariants.liveData(card)["shortText"])
        assertEquals(true, CardInvariants.liveData(card)["promote"])
        assertFalse(CardInvariants.liveData(card).containsKey("percent"))

        val chose = c.respond("choice:0")
        assertNotNull(chose)
        CardInvariants.validateCallShape(chose!!, "clarify choice")
        assertEquals("desktop.answer", chose.first)
        assertEquals(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to 8L,
                "prompt_id" to "prompt-clarify-1",
                "requestId" to null,
                "kind" to "clarify",
                "answer" to "staging",
                "profile" to "default",
                "epoch" to epoch,
            ),
            chose.second,
        )
        assertEquals("production", answerParams(c.respond("choice:1")!!)["answer"])
        assertNull(c.respond("choice:2"))
        assertNull(c.respond("choice:99"))
        assertNull(c.respond("reply", "不在选项内"))
        assertNull(c.respond("open"))

        val cFree = newCoordinator()
        Flow(cFree).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt("prompt-clarify-2", choices = emptyList(), question = "目标目录？"),
                ),
            ),
        )
        card = cardOf(cFree)
        assertEquals("input", card["kind"])
        assertTrue("reply" in CardInvariants.actionIds(card))
        assertNull(cFree.respond("open"))
        assertNull(cFree.respond("reply", "   "))
        assertNull(cFree.respond("reply", "x".repeat(4097)))
        assertNull(cFree.respond("reply", "带\u0000控制字符"))
        val reply = cFree.respond("reply", "目标目录 🚀 中文")
        assertNotNull(reply)
        CardInvariants.validateCallShape(reply!!, "clarify reply")
        assertEquals("目标目录 🚀 中文", reply.second["answer"])
        assertEquals(epoch, reply.second["epoch"])

        val cServer = newCoordinator()
        Flow(cServer).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "srq-clarify-1",
                        requestId = "srv-clarify-1",
                        generation = null,
                        choices = listOf("staging", "production", "本地开发环境（仅用于验证）"),
                        questions = listOf(
                            mapOf(
                                "qid" to "q1",
                                "question" to "部署到哪个环境？",
                                "choices" to listOf("staging", "production", "本地开发环境（仅用于验证）"),
                                "freeForm" to false,
                                "multiSelect" to false,
                            ),
                        ),
                    ),
                ),
            ),
        )
        card = cardOf(cServer)
        assertEquals("部署到哪个环境？", card["body"])
        assertEquals(listOf("choice:0", "choice:1", "open"), CardInvariants.actionIds(card))
        val serverChoice = cServer.respond("choice:1")
        assertNotNull(serverChoice)
        CardInvariants.validateCallShape(serverChoice!!, "server clarify")
        assertEquals("srv-clarify-1", serverChoice.second["requestId"])
        assertEquals("production", serverChoice.second["answer"])
        assertEquals(null, serverChoice.second["execution_generation"])
        assertNull(cServer.respond("reply", "任意文本"))

        val cServerFree = newCoordinator()
        Flow(cServerFree).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "srq-clarify-2",
                        requestId = "srv-clarify-2",
                        generation = null,
                        choices = emptyList(),
                        questions = listOf(
                            mapOf(
                                "qid" to "q1",
                                "question" to "请补充目标目录名称",
                                "choices" to emptyList<String>(),
                                "freeForm" to true,
                                "multiSelect" to false,
                            ),
                        ),
                    ),
                ),
            ),
        )
        card = cardOf(cServerFree)
        assertTrue("reply" in CardInvariants.actionIds(card))
        val serverReply = cServerFree.respond("reply", "自定义答案 ✅")
        assertNotNull(serverReply)
        CardInvariants.validateCallShape(serverReply!!, "server clarify reply")
        assertEquals("srv-clarify-2", serverReply.second["requestId"])
        assertEquals("自定义答案 ✅", serverReply.second["answer"])
        assertNull(cServerFree.respond("reply", " "))

        // 多问题/多选/显式 needsReview 都只提供打开应用。
        val cMulti = newCoordinator()
        Flow(cMulti).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "srq-clarify-multi-1",
                        requestId = "srv-clarify-multi-1",
                        generation = null,
                        questions = listOf(
                            mapOf(
                                "qid" to "q1",
                                "question" to "选择数据库",
                                "choices" to listOf("SQLite", "PostgreSQL"),
                                "freeForm" to false,
                                "multiSelect" to false,
                            ),
                            mapOf(
                                "qid" to "q2",
                                "question" to "是否启用迁移？",
                                "choices" to listOf("是", "否"),
                                "freeForm" to false,
                                "multiSelect" to false,
                            ),
                        ),
                    ),
                ),
            ),
        )
        card = cardOf(cMulti)
        assertEquals(listOf("open"), CardInvariants.actionIds(card))
        assertTrue((card["body"] as String).contains("选择数据库"))
        assertTrue((card["body"] as String).contains("是否启用迁移？"))
        assertNull(cMulti.respond("choice:0"))
        assertNull(cMulti.respond("reply", "x"))
        assertNull(cMulti.respond("open"))

        val cReviewed = newCoordinator()
        Flow(cReviewed).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(clarifyPrompt("prompt-reviewed", needsReview = true)),
            ),
        )
        card = cardOf(cReviewed)
        assertEquals(listOf("open"), CardInvariants.actionIds(card))
        assertNull(cReviewed.respond("choice:0"))
        assertNull(cReviewed.respond("reply", "A"))

        val cReplayed = newCoordinator()
        Flow(cReplayed).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "srq-clarify-replayed-1",
                        requestId = "srv-clarify-replayed-1",
                        generation = null,
                        choices = listOf("A", "B"),
                        questions = listOf(
                            mapOf(
                                "qid" to "q1",
                                "question" to "已锁定的问题",
                                "choices" to listOf("A", "B"),
                                "freeForm" to false,
                                "multiSelect" to false,
                            ),
                        ),
                        extra = mapOf("answers" to mapOf("q1" to "A")),
                    ),
                ),
            ),
        )
        card = cardOf(cReplayed)
        assertEquals(listOf("choice:0", "choice:1"), CardInvariants.actionIds(card))
        assertEquals("A", answerParams(cReplayed.respond("choice:0")!!)["answer"])

        val cIgnored = newCoordinator()
        cIgnored.applyChanged(
            initialState(
                mapOf(
                    "busy" to false,
                    "prompts" to listOf(
                        mapOf("kind" to "approval", "prompt_id" to "secret", "request_id" to "srv-secret"),
                        clarifyPrompt("prompt-no-review") - "needsReview",
                    ),
                ),
            ),
        )
        assertNull(cIgnored.card)
        assertNull(cIgnored.prompt)
    }

    @Test
    fun phoneStatusProjectsSanitizedExtensionAndRejectsStaleOrForeignTasks() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        c.phone(HermesFixtures.phoneSnapshot("main_screen_running"))
        var card = cardOf(c)
        assertEquals("Hermes Go · 操控中 · 主屏 · 微信", card["title"])
        assertEquals("正在处理任务", card["body"])
        assertEquals(listOf("pause", "stop"), CardInvariants.actionIds(card))
        assertEquals(listOf("暂停", "停止操作"), (card["actions"] as List<*>).map { (it as Map<*, *>)["text"] })
        val live = CardInvariants.liveData(card)
        assertEquals("操控中", live["shortText"])
        assertEquals(true, live["ongoing"])
        assertEquals(false, live["promote"])
        var phone = phoneData(card)!!
        assertEquals(41L, (phone["taskId"] as Number).toLong())
        assertEquals("sess-1", phone["sessionId"])
        assertEquals(10, (phone["statusRevision"] as Number).toInt())
        assertEquals(true, phone["enabled"])
        assertEquals(true, phone["selected"])
        assertEquals(false, phone["backgroundSlot"])
        assertTrue(live["startedAt"] is Long && (live["startedAt"] as Long) >= 0L)

        // 旧版本状态必须被拒绝，不能覆盖新标签。
        val stale = LinkedHashMap(HermesFixtures.phoneSnapshot("main_screen_running"))
        stale["statusRevision"] = 9
        stale["tasks"] = listOf(
            mapOf(
                "id" to 41,
                "sessionId" to "sess-1",
                "active" to true,
                "paused" to false,
                "app" to "旧状态不应显示",
                "backgroundSlot" to false,
            ),
        )
        c.phone(stale)
        card = cardOf(c)
        assertEquals("Hermes Go · 操控中 · 主屏 · 微信", card["title"])
        assertEquals(10, ((phoneData(card)!!["statusRevision"]) as Number).toInt())

        // 会话结束后实时活动不再挂手机任务，通知转为终态。
        flow.emit(
            mapOf("busy" to false),
            messageStart = 0,
            messageTail = listOf(assistantMessage("完成", pending = false)),
        )
        card = cardOf(c)
        assertNull(phoneData(card))
        val terminal = CardInvariants.liveData(card)
        assertEquals("已完成", terminal["shortText"])
        assertEquals(false, terminal["ongoing"])
        assertEquals(false, terminal["promote"])
        assertTrue(CardInvariants.actionIds(card).isEmpty())

        // reset 清空会话、连接 epoch 与手机版本水位；之后重新连接并应用同一版本。
        c.reset()
        assertNull(c.card)
        Flow(c).start(mapOf("busy" to true, "executionGeneration" to 7L))
        c.phone(HermesFixtures.phoneSnapshot("main_screen_running"))
        assertEquals("Hermes Go · 操控中 · 主屏 · 微信", cardOf(c)["title"])
    }

    @Test
    fun phoneBackgroundPausedAndMalformedStatusSamples() {
        val c = newCoordinator()
        Flow(c, session = "sess-2").start(mapOf("busy" to true, "executionGeneration" to 3L))
        c.phone(HermesFixtures.phoneSnapshot("paused_background_task"))
        var card = cardOf(c)
        assertEquals("Hermes Go · 已暂停 · 后台屏 · Chrome 浏览器", card["title"])
        assertFalse(card["title"].toString().contains("\n"))
        assertFalse(card["title"].toString().contains("\t"))
        assertEquals(listOf("resume", "stop", "takeover"), CardInvariants.actionIds(card))
        assertEquals(listOf("恢复", "停止操作", "接管"), (card["actions"] as List<*>).map { (it as Map<*, *>)["text"] })
        assertEquals("已暂停", CardInvariants.liveData(card)["shortText"])
        var phone = phoneData(card)!!
        assertEquals(42L, (phone["taskId"] as Number).toLong())
        assertEquals("sess-2", phone["sessionId"])
        assertEquals(false, phone["selected"])
        assertEquals(true, phone["backgroundSlot"])
        assertEquals(true, phone["paused"])

        val cRetiring = newCoordinator()
        Flow(cRetiring).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cRetiring.phone(HermesFixtures.phoneSnapshot("retiring_and_stopped_ignored"))
        card = cardOf(cRetiring)
        assertNull(phoneData(card))
        assertNull(card["kind"])

        val cLegacy = newCoordinator()
        Flow(cLegacy).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cLegacy.phone(HermesFixtures.phoneSnapshot("legacy_protocol_ignored"))
        card = cardOf(cLegacy)
        assertNull(phoneData(card))

        val cLong = newCoordinator()
        Flow(cLong).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cLong.phone(HermesFixtures.phoneSnapshot("long_and_control_app_label"))
        card = cardOf(cLong)
        val title = card["title"] as String
        assertTrue(title.contains("超长应用名 包含控制字符 和换行"))
        assertTrue(title.endsWith("…"))
        assertFalse(title.any { it.isISOControl() })
        assertTrue(title.length < 220)
        phone = phoneData(card)!!
        assertEquals(50L, (phone["taskId"] as Number).toLong())

        val cTwo = newCoordinator()
        Flow(cTwo).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cTwo.phone(HermesFixtures.phoneSnapshot("two_active_tasks_same_session_highest_id"))
        card = cardOf(cTwo)
        phone = phoneData(card)!!
        assertEquals(61L, (phone["taskId"] as Number).toLong())
        assertEquals("已暂停", CardInvariants.liveData(card)["shortText"])
        assertTrue(card["title"].toString().contains("任务六十一"))
        assertEquals(false, phone["selected"])
    }

    @Test
    fun missedFramesRequestSnapshotAndVersionFencesRejectStaleDuplicates() {
        val c = newCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L, "title" to "初始"))
        flow.emit(
            patch = mapOf("busy" to true),
            messageStart = 0,
            messageTail = listOf(assistantMessage("可见正文", pending = false)),
        )
        assertEquals("可见正文", cardOf(c)["body"])

        // 重复版本与倒退版本被拒绝，正文不变。
        assertEquals(
            StateChange.Ignored,
            c.applyChanged(changed(version = 2, baseVersion = 1, patch = mapOf("busy" to false))),
        )
        assertEquals(
            StateChange.Ignored,
            c.applyChanged(changed(version = 1, baseVersion = 5, patch = mapOf("busy" to false))),
        )
        assertEquals("可见正文", cardOf(c)["body"])

        // 漏帧：baseVersion 与本地版本不一致，返回 NeedState 且不应用脏补丁。
        assertEquals(
            StateChange.NeedState("sess-1", "default"),
            c.applyChanged(changed(version = 6, baseVersion = 5, patch = mapOf("busy" to false))),
        )
        assertEquals("可见正文", cardOf(c)["body"])

        // desktop.state 完整快照恢复并推进版本水位。
        val resumed = mapOf(
            "busy" to false,
            "executionGeneration" to 7L,
            "messages" to listOf(assistantMessage("恢复后的正文", pending = false)),
        )
        assertTrue(c.applyState(snapshot(resumed, version = 8)))
        assertEquals("恢复后的正文", cardOf(c)["body"])
        assertEquals("Hermes Go · 已完成", cardOf(c)["title"])

        // 迟到的旧版本完整快照不能回退新状态。
        assertFalse(c.applyState(snapshot(resumed - "messages", version = 7)))
        assertEquals("恢复后的正文", cardOf(c)["body"])
    }

    @Test
    fun connectionEpochComesFromConnectedUuidAndRejectsLateInitAndFullSnapshots() {
        val c = HermesCoordinator()
        assertFalse(c.bindConnectionEpoch("not-a-uuid"))
        assertNull(c.connectionEpoch)
        assertTrue(c.bindConnectionEpoch(epoch))
        assertEquals(epoch, c.connectionEpoch)

        val initial = initialState(mapOf("busy" to true, "executionGeneration" to 7L), epoch = epoch)
        assertEquals(StateChange.Applied("sess-1", "default"), c.applyChanged(initial))
        assertTrue(c.shownKey != null)

        // 非当前连接 epoch 的初始化与全量快照都拒绝。
        assertEquals(
            StateChange.Ignored,
            c.applyChanged(
                changed(epoch = epochB, version = 1, baseVersion = 0, patch = mapOf("busy" to false)),
            ),
        )
        assertFalse(
            c.applyState(snapshot(mapOf("busy" to false), epoch = epochB, version = 2)),
        )
        assertEquals("sess-1", c.sessionId)

        // 新连接 epoch 清空旧会话；旧 epoch 的迟到初始化/全量仍被拒绝。
        assertTrue(c.bindConnectionEpoch(epochB))
        assertNull(c.card)
        assertNull(c.sessionId)
        assertEquals(
            StateChange.Ignored,
            c.applyChanged(initialState(mapOf("busy" to true), epoch = epoch, version = 1)),
        )
        assertFalse(c.applyState(snapshot(mapOf("busy" to true), epoch = epoch, version = 2)))
        assertNull(c.card)

        // 当前连接 epoch 的新初始化正常应用。
        assertEquals(
            StateChange.Applied("sess-1", "default"),
            c.applyChanged(initialState(mapOf("busy" to true, "executionGeneration" to 8L), epoch = epochB, version = 1)),
        )
        assertNotNull(c.card)
        assertEquals(epochB, c.respond("interrupt")!!.second["epoch"])
    }

    @Test
    fun snapshotCanInitializeWithoutPriorChangedFrameAndPreservesProfiles() {
        val c = newCoordinator()
        val workPrompt = approvalPrompt("p-work", session = "shared", generation = 2L)
        assertTrue(
            c.applyState(
                snapshot(
                    mapOf("busy" to true, "executionGeneration" to 2L, "prompts" to listOf(workPrompt)),
                    session = "shared",
                    profile = "work",
                    epoch = epoch,
                    version = 4,
                ),
            ),
        )
        assertEquals("p-work", c.prompt?.promptId)
        val workAnswer = c.respond("approve:p-work")!!
        CardInvariants.validateCallShape(workAnswer, "work answer")
        assertEquals("work", workAnswer.second["profile"])
        assertEquals(epoch, workAnswer.second["epoch"])

        // 同会话另一 Profile 的非活动快照不抢当前通知，激活后成为最新卡片。
        assertTrue(
            c.applyState(
                snapshot(
                    mapOf("busy" to false, "executionGeneration" to 3L, "messages" to emptyList<Any?>()),
                    session = "shared",
                    profile = "personal",
                    epoch = epoch,
                    version = 1,
                ),
            ),
        )
        assertEquals("p-work", c.prompt?.promptId)

        val personalPrompt = approvalPrompt("p-personal", session = "shared", generation = 3L)
        assertTrue(
            c.applyState(
                snapshot(
                    mapOf("busy" to true, "executionGeneration" to 3L, "prompts" to listOf(personalPrompt)),
                    session = "shared",
                    profile = "personal",
                    epoch = epoch,
                    version = 2,
                ),
            ),
        )
        assertEquals("p-personal", c.prompt?.promptId)
        val personal = c.respond("approve:p-personal")!!
        CardInvariants.validateCallShape(personal, "personal answer")
        assertEquals("personal", personal.second["profile"])
        assertEquals(epoch, personal.second["epoch"])
    }

    @Test
    fun malformedFramesAndPromptProjectionsDoNotProduceCards() {
        val c = newCoordinator()
        val invalid = listOf(
            emptyMap(),
            mapOf("epoch" to epoch, "profile" to "default", "session_id" to "sess-1"),
            changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true)) + mapOf("version" to "bad"),
            changed(version = 1, baseVersion = 0).toMutableMap().apply { put("patch", "not-map") },
            changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true)) + mapOf("messageStart" to 0L),
            changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true),
                messageStart = -1, messageTail = listOf(assistantMessage("x"))),
            changed(session = "   ", version = 1, baseVersion = 0),
            changed(session = "x".repeat(600), version = 1, baseVersion = 0),
            changed(profile = "", version = 1, baseVersion = 0),
            changed(epoch = null, version = 1, baseVersion = 0),
            changed(epoch = "epoch-1", version = 1, baseVersion = 0),
        )
        for (frame in invalid) assertEquals(StateChange.Ignored, c.applyChanged(frame))
        assertNull(c.card)

        // 畸形 prompt 投影忽略；非法 generation/缺少 Node 显式字段不得生成可执行卡片。
        val g = newCoordinator()
        Flow(g).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt("prompt-stale", generation = -1L),
                    clarifyPrompt("prompt-stale-2", generation = 6L, question = " "),
                    approvalPrompt("prompt-old-shape") - "freeForm",
                ),
            ),
        )
        val card = cardOf(g)
        assertNull(card["kind"])
        assertNull(g.prompt)
        assertNull(g.respond("once"))
    }
}
