package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.HermesCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesCoordinatorContractTest {
    @Test fun reconnectRestoresOnlyCurrentPromptsAndDismissalLastsOneTurn() {
        val c = HermesCoordinator()
        val snapshot = mapOf("session_id" to "sess-1", "execution_generation" to 7, "authority_epoch" to 3,
            "replay_epoch" to "epoch-a", "last_sequence" to 8, "running" to true,
            "prompts" to listOf(HermesFixtures.event("approval_request_simple")["payload"]))
        c.restore(snapshot)
        assertNotNull(c.respond("approve:prompt-approval-simple"))
        val ticket = c.turn!!
        c.dismiss(ticket)
        c.restore(snapshot)
        assertNull(c.card)
        assertNull(c.respond("approve:prompt-approval-simple"))
        feed(c, "message_start", "seq" to 10, "execution_generation" to 8)
        c.restore(snapshot)
        c.dismiss(ticket)
        assertEquals(8L, nestedParams(c.respond("interrupt")!!)["execution_generation"])
        assertNull(c.respond("approve:prompt-approval-simple"))
    }

    private fun cardOf(coordinator: HermesCoordinator): Map<String, Any?> {
        val card = coordinator.card
        assertNotNull("应有通知卡片", card)
        CardInvariants.validate(card, "contract")
        return card!!
    }

    private fun feed(coordinator: HermesCoordinator, name: String, vararg overrides: Pair<String, Any?>) {
        coordinator.bridge("gateway.event", HermesFixtures.event(name) + overrides.toMap())
    }

    private fun feedServer(coordinator: HermesCoordinator, name: String) {
        coordinator.bridge("gateway.server_request", HermesFixtures.serverRequest(name))
    }

    private fun phoneData(card: Map<String, Any?>): Map<*, *>? {
        val extensions = card["extensions"] as? Map<*, *> ?: return null
        val entry = extensions[CardInvariants.PHONE] as? Map<*, *> ?: return null
        return entry["data"] as? Map<*, *>
    }

    @Suppress("UNCHECKED_CAST")
    private fun nestedParams(call: Pair<String, Map<String, Any?>>): Map<String, Any?> =
        call.second["params"] as Map<String, Any?>

    @Test
    fun gatewayTurnProjectsDesktopFieldsAndLiveUpdateAcrossToolProgress() {
        val c = HermesCoordinator()
        assertNull(c.card)
        assertNull(c.respond("interrupt"))

        feed(c, "message_start")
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
        assertEquals("gateway.request", interrupt.first)
        assertEquals(
            mapOf(
                "method" to "session.interrupt",
                "params" to mapOf("session_id" to "sess-1", "execution_generation" to 7L),
            ),
            interrupt.second,
        )
        assertNull(c.respond("open"))
        assertNull(c.respond("once"))
        assertEquals(interrupt, c.respond("interrupt", "ignored"))

        feed(c, "message_delta_unicode")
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

        feed(c, "tool_start_terminal")
        card = cardOf(c)
        assertEquals("Hermes Go · 执行中", card["title"])
        assertEquals("执行中", CardInvariants.liveData(card)["shortText"])
        assertEquals(true, CardInvariants.liveData(card)["promote"])
        assertFalse(CardInvariants.liveData(card).containsKey("percent"))

        feed(c, "tool_progress_half")
        card = cardOf(c)
        assertEquals(50, CardInvariants.liveData(card)["percent"])
        assertEquals(true, CardInvariants.liveData(card)["promote"])
        assertTrue((card["body"] as String).length <= 140)

        // 越界 percent 必须收敛到 0..100，不直接透传。
        feed(c, "tool_progress_mcp_percent_only")
        card = cardOf(c)
        assertEquals(100, CardInvariants.liveData(card)["percent"])

        feed(c, "tool_complete_terminal")
        card = cardOf(c)
        assertEquals("Hermes Go · 思考中", card["title"])
        assertFalse(CardInvariants.liveData(card).containsKey("percent"))
        assertFalse(CardInvariants.liveData(card)["promote"] as Boolean)

        feed(c, "message_complete")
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
    fun longUnicodeBodyIsCappedWithoutSplittingSurrogatePairs() {
        val c = HermesCoordinator()
        feed(c, "message_start")
        val text = "中文🚀e\u0301" + "长文本".repeat(70) + "🔥尾部"
        c.bridge(
            "gateway.event",
            mapOf(
                "type" to "message.delta",
                "session_id" to "sess-1",
                "execution_generation" to 7,
                "authority_epoch" to 3,
                "replay_epoch" to "epoch-a",
                "seq" to 2,
                "payload" to mapOf(
                    "text" to text,
                    "turn_id" to "turn-1",
                    "segment" to 0,
                    "offset" to 0,
                ),
            ),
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
    fun approvalEventOnlyExposesSafeChoicesAndBuildsCanonicalReceipt() {
        val c = HermesCoordinator()
        feed(c, "message_start")
        feed(c, "approval_request_simple")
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
        assertEquals(
            "gateway.request" to mapOf(
                "method" to "approval.respond",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "execution_generation" to 7L,
                    "prompt_id" to "prompt-approval-simple",
                    "choice" to "once",
                ),
            ),
            once,
        )
        val deny = c.respond("reject:prompt-approval-simple", "文本参数应被忽略")
        assertEquals("deny", nestedParams(deny!!)["choice"])
        assertNull(c.respond("open"))
        assertNull(c.respond("session"))
        assertNull(c.respond("always"))
        assertNull(c.respond("reply", "文本"))
        // 回执构造无副作用，当前卡片保持不变。
        card = cardOf(c)
        assertEquals(listOf("approve:prompt-approval-simple", "reject:prompt-approval-simple", "open"), CardInvariants.actionIds(card))

        // 通知只展示请求实际提供的短决策：长期/会话授权与永远授权按钮绝不出现。
        val c2 = HermesCoordinator()
        feed(c2, "message_start")
        feed(c2, "approval_request_canonical")
        val restricted = cardOf(c2)
        assertEquals(listOf("approve:prompt-approval-1", "reject:prompt-approval-1", "open"), CardInvariants.actionIds(restricted))
        assertEquals(
            listOf("允许一次", "拒绝", "查看详情"),
            (restricted["actions"] as List<*>).map { (it as Map<*, *>)["text"] },
        )
        assertNull(c2.respond("session"))
        assertNull(c2.respond("always"))
        val restrictedOnce = c2.respond("approve:prompt-approval-1")
        assertNotNull(restrictedOnce)
        CardInvariants.validateCallShape(restrictedOnce!!, "restricted once")
        assertEquals("once", nestedParams(restrictedOnce)["choice"])
        val restrictedDeny = c2.respond("reject:prompt-approval-1")
        assertNotNull(restrictedDeny)
        CardInvariants.validateCallShape(restrictedDeny!!, "restricted deny")
        assertEquals("deny", nestedParams(restrictedDeny)["choice"])
    }

    @Test
    fun settledAndCancelEventsOnlyDropTheCorrelatedPrompt() {
        val c = HermesCoordinator()
        feed(c, "message_start")
        feed(c, "approval_request_simple")
        assertEquals("approval", cardOf(c)["kind"])

        // 旧 prompt_id 的 settled 不得清掉当前卡片。
        feed(c, "approval_settled")
        assertEquals("approval", cardOf(c)["kind"])

        // 匹配当前 prompt 的 settled 才结算，卡片回到会话活动态。
        val settled = HermesFixtures.event("approval_settled") + mapOf(
            "seq" to 10,
            "payload" to mapOf(
                "prompt_id" to "prompt-approval-simple",
                "execution_generation" to 7,
            ),
        )
        c.bridge("gateway.event", settled)
        val after = cardOf(c)
        assertNull(after["kind"])
        assertEquals("思考中", CardInvariants.liveData(after)["shortText"])
        assertNull(c.respond("approve:prompt-approval-simple"))
        assertNull(c.respond("reject:prompt-approval-simple"))
    }

    @Test
    fun chatCanAnswerSecondCardWhileNotificationStillOwnsFirst() {
        val c = HermesCoordinator()
        feedServer(c, "approval_simple")
        feedServer(c, "approval_access_folder")
        val queue = c.pendingQueue("sess-1")
        assertEquals(2, queue.size)
        val second = c.find("srv-approval-access-1", "sess-1", null, "prompt-approval-access-1")!!
        assertEquals(mapOf("choice" to "deny", "reason" to "目录不匹配"), nestedResult(second.respond("deny", "目录不匹配")!!))
        c.settled(second)
        assertEquals(queue.first(), c.prompt)
        assertNull(c.find("srv-approval-access-1", "sess-1", null, "prompt-approval-access-1"))
    }

    @Test
    fun serverApprovalAndAccessRequestsBuildGatewayRespondReceipts() {
        val c = HermesCoordinator()
        feedServer(c, "approval_simple")
        var card = cardOf(c)
        assertEquals("Hermes Go · 待授权", card["title"])
        assertEquals("请求授权执行敏感操作", card["body"])
        assertEquals(listOf("approve:prompt-approval-simple-1", "reject:prompt-approval-simple-1", "open"), CardInvariants.actionIds(card))
        val serialized = CardInvariants.stableString(card)
        assertFalse(serialized.contains("SYNTHETIC-SECRET-TOKEN"))
        assertFalse(serialized.contains("srv-approval-simple-1"))

        val once = c.respond("approve:prompt-approval-simple-1")
        assertNotNull(once)
        CardInvariants.validateCallShape(once!!, "server approval")
        assertEquals(
            "gateway.respond" to mapOf(
                "requestId" to "srv-approval-simple-1",
                "result" to mapOf("choice" to "once"),
            ),
            once,
        )
        assertEquals(
            "gateway.respond" to mapOf(
                "requestId" to "srv-approval-simple-1",
                "result" to mapOf("choice" to "deny"),
            ),
            c.respond("reject:prompt-approval-simple-1"),
        )
        assertNull(c.respond("open"))

        val c2 = HermesCoordinator()
        feedServer(c2, "approval_access_folder")
        card = cardOf(c2)
        assertEquals("请求访问文件夹", card["body"])
        assertEquals(listOf("reject:prompt-approval-access-1", "open"), CardInvariants.actionIds(card))
        assertFalse(CardInvariants.stableString(card).contains("/root/workspace/secrets"))
        assertNull(c2.respond("approve:prompt-approval-access-1"))
        assertNull(c2.respond("always"))
        assertEquals("deny", nestedResult(c2.respond("reject:prompt-approval-access-1")!!)["choice"])

        // access/network 缺少必需字段必须拒绝，不能显示可执行卡片。
        val c3 = HermesCoordinator()
        c3.bridge(
            "gateway.server_request",
            mapOf(
                "requestId" to "srv-bad-access",
                "method" to "approval",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "request_id" to "prompt-bad-access",
                    "kind" to "access",
                    "choices" to listOf("once", "deny"),
                ),
            ),
        )
        assertNull(c3.card)

        // 未知选项或非法 kind 整体忽略。
        val c4 = HermesCoordinator()
        c4.bridge(
            "gateway.event",
            mapOf(
                "type" to "approval.request",
                "session_id" to "sess-1",
                "execution_generation" to 1,
                "authority_epoch" to 1,
                "replay_epoch" to "e",
                "seq" to 1,
                "payload" to mapOf(
                    "kind" to "approval",
                    "prompt_id" to "prompt-bad",
                    "execution_generation" to 1,
                    "choices" to listOf("once", "root"),
                ),
            ),
        )
        assertNull(c4.card)
    }

    private fun nestedResult(call: Pair<String, Map<String, Any?>>): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return call.second["result"] as Map<String, Any?>
    }

    @Test
    fun clarifyEventAndServerRequestsEnforceChoicesAndFreeFormRules() {
        val c = HermesCoordinator()
        feed(c, "message_start")
        val start8 = HermesFixtures.event("message_start") + mapOf(
            "execution_generation" to 8,
            "seq" to 2,
            "payload" to mapOf("turn_id" to "turn-2"),
        )
        c.bridge("gateway.event", start8)
        feed(c, "clarify_request_choices")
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
        assertEquals(
            "gateway.request" to mapOf(
                "method" to "clarify.respond",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "execution_generation" to 8L,
                    "prompt_id" to "prompt-clarify-1",
                    "answer" to "staging",
                ),
            ),
            chose,
        )
        assertEquals("production", nestedParams(c.respond("choice:1")!!)["answer"])
        assertNull(c.respond("choice:2"))
        assertNull(c.respond("choice:99"))
        assertNull(c.respond("reply", "不在选项内"))
        assertNull(c.respond("open"))

        val cFree = HermesCoordinator()
        feed(cFree, "clarify_request_free_form")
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
            "gateway.request" to mapOf(
                "method" to "clarify.respond",
                "params" to mapOf(
                    "session_id" to "sess-1",
                    "execution_generation" to 8L,
                    "prompt_id" to "prompt-clarify-2",
                    "answer" to "目标目录 🚀 中文",
                ),
            ),
            reply,
        )

        val cServer = HermesCoordinator()
        feedServer(cServer, "clarify_choices")
        card = cardOf(cServer)
        assertEquals("部署到哪个环境？", card["body"])
        assertEquals(listOf("choice:0", "choice:1", "open"), CardInvariants.actionIds(card))
        val serverChoice = cServer.respond("choice:1")
        assertNotNull(serverChoice)
        CardInvariants.validateCallShape(serverChoice!!, "server clarify")
        assertEquals(
            "gateway.respond" to mapOf(
                "requestId" to "srv-clarify-1",
                "result" to mapOf("answers" to mapOf("q1" to "production")),
            ),
            serverChoice,
        )
        assertNull(cServer.respond("reply", "任意文本"))

        val cServerFree = HermesCoordinator()
        feedServer(cServerFree, "clarify_free_form")
        card = cardOf(cServerFree)
        assertTrue("reply" in CardInvariants.actionIds(card))
        val serverReply = cServerFree.respond("reply", "自定义答案 ✅")
        assertNotNull(serverReply)
        CardInvariants.validateCallShape(serverReply!!, "server clarify reply")
        assertEquals(
            "gateway.respond" to mapOf(
                "requestId" to "srv-clarify-2",
                "result" to mapOf("answers" to mapOf("q1" to "自定义答案 ✅")),
            ),
            serverReply,
        )
        assertNull(cServerFree.respond("reply", " "))

        // 多问题/多选题必须进入应用内处理，通知只提供 open；未知/secret 请求不生成卡片。
        val cMulti = HermesCoordinator()
        feedServer(cMulti, "clarify_multi_question")
        card = cardOf(cMulti)
        assertEquals(listOf("open"), CardInvariants.actionIds(card))
        assertTrue((card["body"] as String).contains("选择数据库"))
        assertTrue((card["body"] as String).contains("是否启用迁移？"))
        assertNull(cMulti.respond("choice:0"))
        assertNull(cMulti.respond("reply", "x"))
        assertNull(cMulti.respond("open"))

        val cReplayed = HermesCoordinator()
        feedServer(cReplayed, "clarify_replayed_with_answers")
        card = cardOf(cReplayed)
        assertEquals(listOf("choice:0", "choice:1"), CardInvariants.actionIds(card))
        assertEquals(
            mapOf("answers" to mapOf("q1" to "A")),
            cReplayed.respond("choice:0")!!.second["result"],
        )

        val cIgnored = HermesCoordinator()
        feedServer(cIgnored, "secret_request")
        assertNull(cIgnored.card)
        feedServer(cIgnored, "unknown_method")
        assertNull(cIgnored.card)
    }

    @Test
    fun phoneStatusProjectsSanitizedExtensionAndRejectsStaleOrForeignTasks() {
        val c = HermesCoordinator()
        feed(c, "message_start")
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
        feed(c, "message_complete")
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
        feed(c, "message_start")
        c.phone(HermesFixtures.phoneSnapshot("main_screen_running"))
        assertEquals("Hermes Go · 操控中 · 主屏 · 微信", cardOf(c)["title"])
    }

    @Test
    fun phoneBackgroundPausedAndMalformedStatusSamples() {
        val c = HermesCoordinator()
        val session2 = HermesFixtures.event("message_start") + mapOf("session_id" to "sess-2")
        c.bridge("gateway.event", session2)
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
        feed(cRetiring, "message_start")
        cRetiring.phone(HermesFixtures.phoneSnapshot("retiring_and_stopped_ignored"))
        card = cardOf(cRetiring)
        assertNull(phoneData(card))
        assertNull(card["kind"])

        val cLegacy = HermesCoordinator()
        feed(cLegacy, "message_start")
        cLegacy.phone(HermesFixtures.phoneSnapshot("legacy_protocol_ignored"))
        card = cardOf(cLegacy)
        assertNull(phoneData(card))

        val cLong = HermesCoordinator()
        feed(cLong, "message_start")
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
        feed(cTwo, "message_start")
        cTwo.phone(HermesFixtures.phoneSnapshot("two_active_tasks_same_session_highest_id"))
        card = cardOf(cTwo)
        phone = phoneData(card)!!
        assertEquals(61L, (phone["taskId"] as Number).toLong())
        assertEquals("已暂停", CardInvariants.liveData(card)["shortText"])
        assertTrue(card["title"].toString().contains("任务六十一"))
        assertEquals(false, phone["selected"])
    }

    @Test
    fun replayOutOfOrderAndAuthorityEpochsAreFenced() {
        val c = HermesCoordinator()
        feed(c, "message_start")
        feed(c, "message_delta_unicode")
        val seen = cardOf(c)["body"] as String

        // 重复 seq 与倒退 seq 被拒绝，正文不变。
        c.bridge("gateway.event", HermesFixtures.event("message_delta_unicode"))
        assertEquals(seen, cardOf(c)["body"])
        val older = HermesFixtures.event("message_delta_unicode") + mapOf(
            "seq" to 1,
            "payload" to mapOf("text" to "旧帧不应覆盖", "turn_id" to "turn-1", "segment" to 0, "offset" to 0),
        )
        c.bridge("gateway.event", older)
        assertEquals(seen, cardOf(c)["body"])

        // replayed 新会话不得弹出新通知；当前卡片仍是原会话。
        val replayed = HermesFixtures.event("message_start") + mapOf(
            "session_id" to "sess-replayed",
            "replayed" to true,
            "execution_generation" to 1,
            "authority_epoch" to 1,
            "replay_epoch" to "epoch-r",
            "seq" to 1,
            "payload" to mapOf("turn_id" to "turn-r"),
        )
        c.bridge("gateway.event", replayed)
        assertEquals("sess-1", cardOf(c)["sessionId"])
        assertEquals(seen, cardOf(c)["body"])

        // 新 authority_epoch + 新 replay_epoch 开启新回合，旧 epoch 的迟到帧被拒绝。
        val c2 = HermesCoordinator()
        feed(c2, "message_start")
        feed(c2, "message_delta_unicode")
        val newEpoch = HermesFixtures.event("message_start") + mapOf(
            "execution_generation" to 1,
            "authority_epoch" to 4,
            "replay_epoch" to "epoch-b",
            "seq" to 1,
            "payload" to mapOf("turn_id" to "turn-new-epoch"),
        )
        c2.bridge("gateway.event", newEpoch)
        var card = cardOf(c2)
        assertEquals("正在处理任务", card["body"])
        assertEquals("思考中", CardInvariants.liveData(card)["shortText"])
        val late = HermesFixtures.event("message_delta_unicode") + mapOf(
            "authority_epoch" to 3,
            "replay_epoch" to "epoch-a",
            "seq" to 10,
            "payload" to mapOf("text" to "旧 epoch 迟到文本", "turn_id" to "turn-new-epoch", "segment" to 0, "offset" to 0),
        )
        c2.bridge("gateway.event", late)
        card = cardOf(c2)
        assertEquals("正在处理任务", card["body"])
        assertFalse(card["body"].toString().contains("旧 epoch"))

        // 同 replay_epoch 内 seq 倒退与重复不推进状态；超大 session id 与冲突 payload session 被忽略。
        val c3 = HermesCoordinator()
        val seq10 = HermesFixtures.event("message_start") + mapOf(
            "seq" to 10,
            "payload" to mapOf("turn_id" to "turn-seq"),
        )
        c3.bridge("gateway.event", seq10)
        val delta11 = HermesFixtures.event("message_delta_unicode") + mapOf(
            "seq" to 11,
            "payload" to mapOf("text" to "seq11", "turn_id" to "turn-seq", "segment" to 0, "offset" to 0),
        )
        c3.bridge("gateway.event", delta11)
        assertEquals("seq11", cardOf(c3)["body"])
        val regressed = HermesFixtures.event("message_delta_unicode") + mapOf(
            "seq" to 9,
            "payload" to mapOf("text" to "回归", "turn_id" to "turn-seq", "segment" to 0, "offset" to 0),
        )
        c3.bridge("gateway.event", regressed)
        assertEquals("seq11", cardOf(c3)["body"])
        c3.bridge(
            "gateway.event",
            mapOf(
                "type" to "message.delta",
                "session_id" to "x".repeat(600),
                "payload" to mapOf("text" to "too-long-session"),
            ),
        )
        assertEquals("seq11", cardOf(c3)["body"])
        val mismatch = HermesFixtures.event("message_delta_unicode")
        c3.bridge(
            "gateway.event",
            mismatch + mapOf(
                "seq" to 12,
                "payload" to mapOf("text" to "冲突", "session_id" to "other", "turn_id" to "turn-seq", "segment" to 0, "offset" to 0),
            ),
        )
        assertEquals("seq11", cardOf(c3)["body"])
    }

    @Test
    fun malformedFramesAndStalePromptGenerationsDoNotProduceCards() {
        val c = HermesCoordinator()
        c.bridge("gateway.event", emptyMap())
        c.bridge("gateway.event", mapOf("type" to 42, "session_id" to "sess-1"))
        c.bridge("gateway.event", mapOf("type" to "message.delta", "session_id" to "   "))
        c.bridge("gateway.event", mapOf("type" to "message.delta", "session_id" to "sess-1", "payload" to "not-map"))
        c.bridge("gateway.server_request", emptyMap())
        c.bridge("gateway.server_request", mapOf("requestId" to "r", "method" to "approval", "params" to "not-map"))
        c.bridge("unknown.name", mapOf("type" to "message.start", "session_id" to "sess-1"))
        assertNull(c.card)

        // 提示请求的 generation 与 activity 不一致时被栅栏拒绝。
        val g = HermesCoordinator()
        feed(g, "message_start")
        val stalePrompt = HermesFixtures.event("approval_request_simple") + mapOf(
            "execution_generation" to 6,
            "payload" to mapOf(
                "kind" to "approval",
                "prompt_id" to "prompt-stale",
                "execution_generation" to 6,
                "choices" to listOf("once", "deny"),
            ),
        )
        g.bridge("gateway.event", stalePrompt)
        val card = cardOf(g)
        assertNull(card["kind"])
        assertNull(g.respond("once"))
    }
}
