package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.AnswerInvocation
import io.github.djasdh.hermes_go.hermes.HermesCoordinator
import io.github.djasdh.hermes_go.hermes.StateChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesCoordinatorContractTest {
    private fun assistantMessage(
        text: String? = null,
        pending: Boolean? = null,
        hidden: Boolean? = null,
        parts: List<Map<String, Any?>>? = null,
        role: String = "assistant",
    ): Map<String, Any?> = buildMap {
        put("id", "m-${text.hashCode()}")
        put("role", role)
        put("parts", parts ?: listOfNotNull(text?.let { mapOf("type" to "text", "text" to it) }))
        if (pending != null) put("pending", pending)
        if (hidden != null) put("hidden", hidden)
    }

    private fun approvalPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 7L,
        choices: List<String> = listOf("once", "deny"),
        approvalKind: Any? = if (requestId == null) "approval" else null,
        session: String = "sess-1",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "approval",
        "approvalKind" to approvalKind,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to session,
        "command" to "echo SYNTHETIC-SECRET-COMMAND",
        "description" to "私密描述 SYNTHETIC-SECRET-DESCRIPTION",
    ) + extra

    private fun clarifyPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 8L,
        choices: List<String> = listOf("staging", "production"),
        question: String = "部署到哪个环境？",
        multiSelect: Boolean = false,
        questions: List<Map<String, Any?>>? = null,
        session: String = "sess-1",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "clarify",
        "approvalKind" to null,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to session,
        "question" to question,
        "multi_select" to multiSelect,
    ).apply {
        if (questions != null) put("questions", questions)
        putAll(extra)
    }

    private fun changed(
        session: String = "sess-1",
        profile: String = "default",
        epoch: Any? = "epoch-1",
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
        epoch: Any = "epoch-1",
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
        epoch: Any = "epoch-1",
        version: Long = 1,
    ): Map<String, Any?> = mapOf(
        "epoch" to epoch,
        "profile" to profile,
        "session_id" to session,
        "stored_session_id" to null,
        "version" to version,
        "state" to state,
    )

    private inner class Flow(
        val coordinator: HermesCoordinator,
        val session: String = "sess-1",
        val profile: String = "default",
        val epoch: Any = "epoch-1",
    ) {
        var version = 0L

        fun start(state: Map<String, Any?> = emptyMap()): StateChange {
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
        val c = HermesCoordinator()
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
        assertEquals(8L, interruptParams(interrupt)["execution_generation"])
        assertNull(c.respond("approve:prompt-approval-simple"))
    }

    @Test
    fun baseVersionZeroReinitializesStateEvenWhenVersionRestarts() {
        val c = HermesCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        flow.emit(
            patch = mapOf("busy" to true),
            messageStart = 0,
            messageTail = listOf(assistantMessage("第一段", pending = false)),
        )
        assertEquals("第一段", cardOf(c)["body"])

        // 同一 epoch 的初始化帧重置状态，允许 version 从 1 重新开始。
        val reset = c.applyChanged(
            changed(version = 1, baseVersion = 0, patch = mapOf("busy" to false, "executionGeneration" to 9L),
                messageStart = 0, messageTail = listOf(assistantMessage("重置完成", pending = false))),
        )
        assertEquals(StateChange.Applied("sess-1", "default"), reset)
        assertEquals("重置完成", cardOf(c)["body"])
        assertNull(c.respond("interrupt"))

        val next = c.applyChanged(
            changed(version = 2, baseVersion = 1, patch = mapOf("busy" to true, "executionGeneration" to 10L)),
        )
        assertEquals(StateChange.Applied("sess-1", "default"), next)
        assertEquals(10L, interruptParams(c.respond("interrupt")!!)["execution_generation"])
    }

    @Test
    fun desktopTurnProjectsCardAndLiveUpdateAcrossMessagesAndToolProgress() {
        val c = HermesCoordinator()
        val flow = Flow(c, epoch = "epoch-a")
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
    fun failureAndInterruptedStatesProduceSafeTerminalKinds() {
        val c = HermesCoordinator()
        val flow = Flow(c)
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L))
        flow.emit(
            mapOf("busy" to false, "error" to "模型失败"),
            messageStart = 0,
            messageTail = listOf(assistantMessage("部分回复", pending = false)),
        )
        var card = cardOf(c)
        assertEquals("Hermes Go · 失败", card["title"])
        assertEquals("turnError", card["kind"])
        assertEquals("部分回复", card["body"])
        assertFalse(card.toString().contains("模型失败"))

        val c2 = HermesCoordinator()
        val flow2 = Flow(c2)
        flow2.start(mapOf("busy" to true, "executionGeneration" to 8L))
        flow2.emit(
            mapOf("busy" to false, "interrupted" to true),
            messageStart = 0,
            messageTail = listOf(assistantMessage("被停止前", pending = false)),
        )
        card = cardOf(c2)
        assertEquals("Hermes Go · 已中断", card["title"])
        assertNull(card["kind"])
    }

    @Test
    fun longUnicodeBodyIsCappedWithoutSplittingSurrogatePairs() {
        val c = HermesCoordinator()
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
        val c = HermesCoordinator()
        val flow = Flow(c)
        flow.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt("prompt-approval-simple", extra = mapOf(
                        "command" to "echo SYNTHETIC-SECRET-COMMAND",
                        "description" to "私密描述 SYNTHETIC-SECRET-DESCRIPTION",
                    )),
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

        // 隐私：审批命令、描述与内部标识不得泄漏到标题/正文/顶层字段。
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
                "epoch" to "epoch-1",
            ),
            once.second,
        )
        val deny = c.respond("reject:prompt-approval-simple", "文本参数应被忽略")
        assertEquals("deny", answerParams(deny!!)["answer"])
        assertFalse(answerParams(deny).containsKey("reason"))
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
        val c2 = HermesCoordinator()
        val flow2 = Flow(c2)
        flow2.start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 7L,
                "prompts" to listOf(
                    approvalPrompt(
                        "prompt-approval-1",
                        choices = listOf("once", "deny", "session", "always"),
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
        assertEquals("once", answerParams(restrictedOnce!!)["answer"])
        val restrictedDeny = c2.respond("reject:prompt-approval-1")
        assertEquals("deny", answerParams(restrictedDeny!!)["answer"])
    }

    @Test
    fun promptChangesFollowNodeStateAndSettlementRejectsOldPrompt() {
        val c = HermesCoordinator()
        val flow = Flow(c)
        val first = approvalPrompt("prompt-1")
        val second = approvalPrompt("prompt-2", requestId = "srv-2", generation = null, session = "sess-1")
        flow.start(mapOf("busy" to true, "executionGeneration" to 7L, "prompts" to listOf(first)))
        assertEquals("approval", cardOf(c)["kind"])

        // 状态未改 prompts 时保留当前卡片。
        flow.emit(mapOf("toolProgress" to emptyMap<String, Any?>()))
        assertEquals("approval", cardOf(c)["kind"])

        flow.emit(mapOf("prompts" to listOf(second)))
        val replaced = cardOf(c)
        assertEquals(listOf("approve:prompt-2", "reject:prompt-2", "open"), CardInvariants.actionIds(replaced))
        assertNull(c.respond("approve:prompt-1"))
        val answerOld = c.answerCall(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to 7L,
                "prompt_id" to "prompt-1",
                "requestId" to null,
                "kind" to "approval",
                "answer" to "once",
            ),
        )
        assertNull(answerOld)

        flow.emit(mapOf("prompts" to emptyList<Any?>()))
        val after = cardOf(c)
        assertNull(after["kind"])
        assertEquals("思考中", CardInvariants.liveData(after)["shortText"])
        assertNull(c.respond("approve:prompt-2"))
        assertNull(c.respond("reject:prompt-2"))
    }

    @Test
    fun chatCanAnswerSecondPromptWhileNotificationOwnsFirst() {
        val c = HermesCoordinator()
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
        assertEquals(2, c.pendingQueue("sess-1").size)
        assertEquals(first["prompt_id"], c.prompt?.promptId)
        val invocation = c.answerCall(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to null,
                "prompt_id" to "prompt-approval-access-1",
                "requestId" to "srv-approval-access-1",
                "kind" to "approval",
                "answer" to "deny",
                "reason" to " 目录不匹配 ",
            ),
        )
        assertNotNull(invocation)
        assertEquals("desktop.answer", invocation!!.call.first)
        CardInvariants.validateCallShape(invocation.call, "answer second")
        assertEquals("srv-approval-access-1", invocation.call.second["requestId"])
        assertEquals("deny", invocation.call.second["answer"])
        assertEquals("目录不匹配", invocation.call.second["reason"])
        assertEquals("default", invocation.call.second["profile"])
        assertEquals("epoch-1", invocation.call.second["epoch"])
        // 通知仍指向第一张卡；解答第二张不会在本地偷偷改队列。
        assertEquals(first["prompt_id"], c.prompt?.promptId)
        assertNotNull(c.find("srv-approval-access-1", "sess-1", null, "prompt-approval-access-1"))

        flow.emit(mapOf("prompts" to listOf(first)))
        assertEquals(first["prompt_id"], c.prompt?.promptId)
        assertNull(c.find("srv-approval-access-1", "sess-1", null, "prompt-approval-access-1"))
    }

    @Test
    fun serverApprovalAndAccessPromptsBuildDesktopAnswerReceipts() {
        val c = HermesCoordinator()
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
                "epoch" to "epoch-1",
            ),
            once.second,
        )
        val deny = c.respond("reject:prompt-approval-simple-1")
        assertEquals("deny", answerParams(deny!!)["answer"])
        assertNull(c.respond("open"))

        val c2 = HermesCoordinator()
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

        // access/network 缺少必需字段必须拒绝，不能显示可执行卡片。
        val c3 = HermesCoordinator()
        c3.applyChanged(
            initialState(
                mapOf(
                    "busy" to false,
                    "prompts" to listOf(
                        approvalPrompt(
                            "prompt-bad-access",
                            requestId = "srv-bad-access",
                            generation = null,
                            approvalKind = "access",
                        ),
                    ),
                ),
            ),
        )
        assertNull(c3.card)
        assertTrue(c3.pendingQueue("sess-1").isEmpty())

        // 未知选项或不合法 kind 整体忽略。
        val c4 = HermesCoordinator()
        c4.applyChanged(
            initialState(
                mapOf(
                    "busy" to false,
                    "prompts" to listOf(
                        approvalPrompt(
                            "prompt-bad",
                            requestId = null,
                            choices = listOf("once", "root"),
                        ),
                    ),
                ),
            ),
        )
        assertNull(c4.card)
        assertTrue(c4.pendingQueue("sess-1").isEmpty())
    }

    @Test
    fun clarifyPromptsAndServerRequestsEnforceChoicesAndFreeFormRules() {
        val c = HermesCoordinator()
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
                "epoch" to "epoch-1",
            ),
            chose.second,
        )
        assertEquals("production", answerParams(c.respond("choice:1")!!)["answer"])
        assertNull(c.respond("choice:2"))
        assertNull(c.respond("choice:99"))
        assertNull(c.respond("reply", "不在选项内"))
        assertNull(c.respond("open"))

        val cFree = HermesCoordinator()
        Flow(cFree).start(
            mapOf(
                "busy" to true,
                "executionGeneration" to 8L,
                "prompts" to listOf(
                    clarifyPrompt("prompt-clarify-2", choices = emptyList(), extra = mapOf("question" to "目标目录？")),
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
        assertEquals(
            mapOf(
                "session_id" to "sess-1",
                "execution_generation" to 8L,
                "prompt_id" to "prompt-clarify-2",
                "requestId" to null,
                "kind" to "clarify",
                "answer" to "目标目录 🚀 中文",
                "profile" to "default",
                "epoch" to "epoch-1",
            ),
            reply.second,
        )

        val cServer = HermesCoordinator()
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
                                "multi_select" to false,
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

        val cServerFree = HermesCoordinator()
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
                            mapOf("qid" to "q1", "question" to "请补充目标目录名称", "choices" to emptyList<String>()),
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

        // 多问题/多选题必须进入应用内处理，通知只提供 open；未知/secret 请求不生成卡片。
        val cMulti = HermesCoordinator()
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
                            mapOf("qid" to "q1", "question" to "选择数据库", "choices" to listOf("SQLite", "PostgreSQL")),
                            mapOf("qid" to "q2", "question" to "是否启用迁移？", "choices" to listOf("是", "否")),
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

        val cReplayed = HermesCoordinator()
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
                        question = "忽略",
                        questions = listOf(
                            mapOf("qid" to "q1", "question" to "已锁定的问题", "choices" to listOf("A", "B")),
                        ),
                        extra = mapOf("answers" to mapOf("q1" to "A")),
                    ),
                ),
            ),
        )
        card = cardOf(cReplayed)
        assertEquals(listOf("choice:0", "choice:1"), CardInvariants.actionIds(card))
        assertEquals("A", answerParams(cReplayed.respond("choice:0")!!)["answer"])

        val cIgnored = HermesCoordinator()
        cIgnored.applyChanged(
            initialState(
                mapOf(
                    "busy" to false,
                    "prompts" to listOf(
                        mapOf("kind" to "approval", "prompt_id" to "secret", "request_id" to "srv-secret"),
                        mapOf("kind" to "unknown", "prompt_id" to "u", "session_id" to "sess-1"),
                    ),
                ),
            ),
        )
        assertNull(cIgnored.card)
        assertTrue(cIgnored.pendingQueue("sess-1").isEmpty())
    }

    @Test
    fun phoneStatusProjectsSanitizedExtensionAndRejectsStaleOrForeignTasks() {
        val c = HermesCoordinator()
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
        assertEquals(true, live["promote"])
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

        // reset 清空会话与手机版本水位；之后同样的状态版本可以重新应用。
        c.reset()
        assertNull(c.card)
        Flow(c).start(mapOf("busy" to true, "executionGeneration" to 7L))
        c.phone(HermesFixtures.phoneSnapshot("main_screen_running"))
        assertEquals("Hermes Go · 操控中 · 主屏 · 微信", cardOf(c)["title"])
    }

    @Test
    fun phoneBackgroundPausedAndMalformedStatusSamples() {
        val c = HermesCoordinator()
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

        val cRetiring = HermesCoordinator()
        Flow(cRetiring).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cRetiring.phone(HermesFixtures.phoneSnapshot("retiring_and_stopped_ignored"))
        card = cardOf(cRetiring)
        assertNull(phoneData(card))
        assertNull(card["kind"])

        val cLegacy = HermesCoordinator()
        Flow(cLegacy).start(mapOf("busy" to true, "executionGeneration" to 3L))
        cLegacy.phone(HermesFixtures.phoneSnapshot("legacy_protocol_ignored"))
        card = cardOf(cLegacy)
        assertNull(phoneData(card))

        val cLong = HermesCoordinator()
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

        val cTwo = HermesCoordinator()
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
        val c = HermesCoordinator()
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

        // 新 epoch 必须通过 baseVersion=0 初始化；旧 epoch 的迟到帧直接忽略。
        val c2 = HermesCoordinator()
        Flow(c2, epoch = "epoch-a").start(
            mapOf("busy" to true, "executionGeneration" to 7L, "messages" to listOf(assistantMessage("旧", pending = true))),
        )
        assertEquals("旧", cardOf(c2)["body"])
        c2.applyChanged(
            changed(epoch = "epoch-b", version = 1, baseVersion = 0,
                patch = mapOf("busy" to true, "executionGeneration" to 1L),
                messageStart = 0, messageTail = listOf(assistantMessage("新", pending = true))),
        )
        assertEquals("新", cardOf(c2)["body"])
        assertEquals(
            StateChange.Ignored,
            c2.applyChanged(
                changed(epoch = "epoch-a", version = 99, baseVersion = 1,
                    patch = mapOf("busy" to false),
                    messageStart = 0, messageTail = listOf(assistantMessage("鬼帧", pending = false))),
            ),
        )
        assertEquals("新", cardOf(c2)["body"])
    }

    @Test
    fun snapshotCanInitializeWithoutPriorChangedFrameAndPreservesProfiles() {
        val c = HermesCoordinator()
        val workPrompt = approvalPrompt("p-work", session = "shared", generation = 2L)
        val personalPrompt = approvalPrompt("p-personal", session = "shared", generation = 3L)
        assertTrue(
            c.applyState(
                snapshot(
                    mapOf("busy" to true, "executionGeneration" to 2L, "prompts" to listOf(workPrompt)),
                    session = "shared",
                    profile = "work",
                    epoch = "e-work",
                    version = 4,
                ),
            ),
        )
        assertTrue(
            c.applyState(
                snapshot(
                    mapOf("busy" to true, "executionGeneration" to 3L, "prompts" to listOf(personalPrompt)),
                    session = "shared",
                    profile = "personal",
                    epoch = "e-personal",
                    version = 5,
                ),
            ),
        )
        assertEquals("p-personal", c.prompt?.promptId)
        val personal = c.respond("approve:p-personal")!!
        CardInvariants.validateCallShape(personal, "personal answer")
        assertEquals("personal", personal.second["profile"])
        assertEquals("e-personal", personal.second["epoch"])

        val workArgs = mapOf(
            "profile" to "work",
            "session_id" to "shared",
            "execution_generation" to 2L,
            "prompt_id" to "p-work",
            "requestId" to null,
            "kind" to "approval",
            "answer" to "once",
        )
        val work = c.answerCall(workArgs)!!
        CardInvariants.validateCallShape(work.call, "work answer")
        assertEquals("work", work.call.second["profile"])
        assertEquals("e-work", work.call.second["epoch"])
        assertNull(c.answerCall(workArgs + mapOf("profile" to "unknown")))
        assertNull(c.answerCall(workArgs + mapOf("profile" to 42)))
    }

    @Test
    fun malformedFramesAndStalePromptProjectionsDoNotProduceCards() {
        val c = HermesCoordinator()
        c.bridge("desktop.changed", emptyMap())
        c.bridge("desktop.changed", mapOf("epoch" to "e", "profile" to "default", "session_id" to "sess-1"))
        c.bridge("desktop.changed", changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true))
            + mapOf("version" to "bad"))
        c.bridge("desktop.changed", changed(version = 1, baseVersion = 0).toMutableMap().apply {
            put("patch", "not-map")
        })
        c.bridge("desktop.changed", changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true))
            + mapOf("messageStart" to 0L))
        c.bridge("desktop.changed", changed(version = 1, baseVersion = 0, patch = mapOf("busy" to true),
            messageStart = -1, messageTail = listOf(assistantMessage("x"))))
        c.bridge("desktop.changed", changed(session = "   ", version = 1, baseVersion = 0))
        c.bridge("desktop.changed", changed(session = "x".repeat(600), version = 1, baseVersion = 0))
        c.bridge("desktop.changed", changed(profile = "", version = 1, baseVersion = 0))
        c.bridge("desktop.changed", changed(epoch = null, version = 1, baseVersion = 0))
        c.bridge("unknown.name", mapOf("session_id" to "sess-1"))
        assertNull(c.card)

        // 畸形 prompt 投影忽略；非法 generation 不得生成可执行卡片。
        val g = HermesCoordinator()
        g.applyChanged(
            initialState(
                mapOf(
                    "busy" to true,
                    "executionGeneration" to 7L,
                    "prompts" to listOf(
                        approvalPrompt("prompt-stale", generation = -1L),
                        clarifyPrompt("prompt-stale-2", generation = 6L) + mapOf("kind" to "clarify", "question" to " "),
                    ),
                ),
            ),
        )
        val card = cardOf(g)
        assertNull(card["kind"])
        assertNull(g.respond("once"))
        assertTrue(g.pendingQueue("sess-1").isEmpty())
    }
}
