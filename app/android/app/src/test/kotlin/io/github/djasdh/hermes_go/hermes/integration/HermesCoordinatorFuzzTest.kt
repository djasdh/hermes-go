package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.HermesCoordinator
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可复现的基于种子的序列 fuzz：模拟 Bridge 事件/请求、手机状态与通知操作回执。
 * 不只统计不崩溃，还在每一步检查投影卡片、扩展与回执的结构不变量。
 */
class HermesCoordinatorFuzzTest {
    @Test
    fun seededSequencesCoverThousandsOfFramesAndStayReproducible() {
        val seeds = listOf(0x5EED_2026L, 42L, 1337L, 20_261_216L)
        var bridgeFrames = 0L
        var phoneFrames = 0L
        for (seed in seeds) {
            val result = runSeed(seed, steps = 2_400, recordSnapshots = false)
            bridgeFrames += result.bridgeFrames
            phoneFrames += result.phoneFrames
            assertTrue("seed=$seed bridge 帧数不足", result.bridgeFrames >= 1_200L)
        }
        assertTrue("至少应处理数千个 Gateway/Bridge 事件，实际 $bridgeFrames", bridgeFrames >= 5_000L)
        assertTrue("手机状态快照也应被覆盖，实际 $phoneFrames", phoneFrames >= 200L)

        // 同一种子两次运行必须产生完全相同的卡片与回执序列。
        val first = runSeed(20_261_216L, steps = 700, recordSnapshots = true)
        val second = runSeed(20_261_216L, steps = 700, recordSnapshots = true)
        assertEquals(first.snapshots.size, 700)
        assertEquals(first.snapshots, second.snapshots)
        assertTrue(first.bridgeFrames >= 300L)
    }

    @Test
    fun malformedUnicodeAndPermissionsNeverEscapeCardOrReceiptContract() {
        val runner = Runner(0xBAD_F00DL)
        val unicode = "中文🚀e\u0301\u05e9\u0000\n" + "长文本".repeat(80) + "🔥"
        runner.coordinator.bridge(
            "gateway.event",
            mapOf(
                "type" to "message.start",
                "session_id" to "sess-unicode-🚀",
                "execution_generation" to 1,
                "payload" to mapOf("turn_id" to "t1"),
            ),
        )
        runner.coordinator.bridge(
            "gateway.event",
            mapOf(
                "type" to "approval.request",
                "session_id" to "sess-unicode-🚀",
                "execution_generation" to 1,
                "payload" to mapOf(
                    "kind" to "approval",
                    "prompt_id" to "中文-prompt-🚀",
                    "command" to unicode,
                    "description" to "带控制字符\u0000和 emoji ✅",
                    "choices" to listOf("once", "deny", "session", "always"),
                ),
            ),
        )
        val card = runner.coordinator.card
        CardInvariants.validate(card, "unicode")
        val nonNullCard = card!!
        val ids = CardInvariants.actionIds(nonNullCard)
        // 任意畸形场景都不得凭通知文本伪造动作；open/未知/越界快捷索引不可执行。
        for (fake in listOf("open", "always", "session", "choice:99", "choice:-1", "choice:x", "reply", "", " ", "\u0000")) {
            val call = runner.coordinator.respond(fake, "伪造文本")
            if (fake == "reply" && call != null) {
                // 仅当当前卡片确实提供文本回复时才允许。
                assertTrue("reply" in ids)
                CardInvariants.validateCallShape(call, "unicode reply")
            } else if (fake == "choice:99" || fake == "choice:-1" || fake == "choice:x" || fake == "reply" || fake == "open") {
                assertNull("非法动作 $fake 必须拒绝", call)
            } else if (call != null) {
                assertTrue("动作 $fake 未在当前卡片动作表中: $ids", fake in ids)
                CardInvariants.validateCallShape(call, "unicode $fake")
            }
        }
        // 超长文本回复必须拒绝，合法 Unicode 文本保留。
        if ("reply" in ids) {
            assertNull(runner.coordinator.respond("reply", "   "))
            assertNull(runner.coordinator.respond("reply", "x".repeat(4097)))
            val ok = runner.coordinator.respond("reply", "中文回复 🚀")
            if (nonNullCard["kind"] != "input") error("不应出现回复动作")
            assertTrue(ok != null)
            CardInvariants.validateCallShape(ok!!, "unicode reply ok")
        }
    }

    private class RunResult(
        val bridgeFrames: Long,
        val phoneFrames: Long,
        val snapshots: List<String>,
    )

    private fun runSeed(seed: Long, steps: Int, recordSnapshots: Boolean): RunResult = Runner(seed).run(steps, recordSnapshots)

    private class Runner(val seed: Long) {
        val random = Random(seed)
        val coordinator = HermesCoordinator()
        val snapshots = ArrayList<String>()
        var bridgeFrames = 0L
        var phoneFrames = 0L
        var requestSeq = 0L
        var phoneRevision = 0L
        val sessions = listOf("sess-1", "sess-2", "sess-中文-🚀", "sess-\u05e9\u05dc\u05d5\u05dd", "s-3")
        val promptSeeds = ArrayList<String>()
        val tokens = listOf(
            "a", "Z", "0", "中", "文", "🚀", "🔥", "✅", "e\u0301", "\u05e9", "\n", "\t", " ", "\"", "\\", "🛠\ufe0f", "🧪",
        )

        fun run(steps: Int, record: Boolean): RunResult {
            repeat(steps) { step ->
                when (choose()) {
                    0, 1, 2, 3 -> gatewayEvent()
                    4 -> serverRequest()
                    5 -> phoneStatus()
                    6 -> garbageFrame()
                    else -> probeReceipt()
                }
                val card = coordinator.card
                CardInvariants.validate(card, "seed=$seed step=$step")
                if (card != null) probeCurrentCard(card)
                if (record) snapshots.add(snapshot(card))
                if (step % 173 == 172 && random.nextInt(3) == 0) {
                    coordinator.reset()
                    CardInvariants.validate(coordinator.card, "seed=$seed reset=$step")
                }
            }
            return RunResult(bridgeFrames, phoneFrames, snapshots.toList())
        }

        private fun choose(): Int = random.nextInt(10)

        private fun text(): String {
            val count = when (random.nextInt(5)) {
                0 -> 0
                1 -> 1
                2 -> 6
                3 -> 24
                else -> 60
            }
            val builder = StringBuilder()
            repeat(count) { builder.append(tokens[random.nextInt(tokens.size)]) }
            return builder.toString()
        }

        private fun longText(): String = buildString {
            repeat(220) { append(tokens[random.nextInt(tokens.size)]) }
        }

        private fun pickSession(): String = sessions[random.nextInt(sessions.size)]

        private fun maybeBadString(): Any? = when (random.nextInt(12)) {
            0 -> null
            1 -> random.nextInt()
            2 -> ""
            3 -> " ".repeat(1 + random.nextInt(4))
            4 -> "x".repeat(513)
            else -> pickSession()
        }

        private fun gatewayEvent() {
            bridgeFrames += 1
            val type = when (random.nextInt(24)) {
                0 -> "message.start"
                1, 2, 3 -> "message.delta"
                4 -> "message.complete"
                5 -> "tool.start"
                6, 7 -> "tool.progress"
                8 -> "tool.complete"
                9, 10 -> "approval.request"
                11, 12 -> "clarify.request"
                13 -> "approval.settled"
                14 -> "clarify.settled"
                15 -> "request.cancel"
                16 -> "error"
                17 -> "session.replay_gap"
                18 -> "notification.show"
                19 -> "notification.clear"
                20 -> "gateway.ready"
                21 -> "session.info"
                else -> listOf("unknown.event", "message.delta", "tool.progress", "approval.request")[random.nextInt(4)]
            }
            val session = if (random.nextInt(18) == 0) maybeBadString() else pickSession()
            val generation = if (random.nextInt(14) == 0) null else random.nextInt(12).toLong()
            val rawPayload = payloadFor(type)
            val payload: Any? = if (rawPayload is Map<*, *>) {
                val copy = LinkedHashMap<String, Any?>()
                for ((key, value) in rawPayload) if (key is String) copy[key] = value
                copy
            } else {
                rawPayload
            }
            if (payload is MutableMap<*, *> && generation != null &&
                (type == "approval.request" || type == "clarify.request") && random.nextInt(5) != 0
            ) {
                @Suppress("UNCHECKED_CAST")
                (payload as MutableMap<String, Any?>)["execution_generation"] = generation
            }
            if (payload is MutableMap<*, *> && random.nextInt(20) == 0) {
                @Suppress("UNCHECKED_CAST")
                (payload as MutableMap<String, Any?>)["session_id"] = pickSession()
            }
            val frame = LinkedHashMap<String, Any?>()
            frame["type"] = if (random.nextInt(30) == 0) null else type
            if (random.nextInt(25) != 0) frame["session_id"] = session
            if (generation != null) frame["execution_generation"] = generation
            if (random.nextInt(4) != 0) frame["authority_epoch"] = random.nextInt(4)
            if (random.nextInt(3) != 0) frame["replay_epoch"] = "epoch-" + ('a' + random.nextInt(3))
            if (random.nextInt(3) != 0) frame["seq"] = random.nextInt(40)
            if (random.nextInt(5) == 0) frame["replayed"] = true
            if (random.nextInt(11) == 0) frame["admission_id"] = "adm-" + random.nextInt(1000)
            if (random.nextInt(18) == 0) frame["payload"] = listOf("not", "a", "map")
            else frame["payload"] = payload
            coordinator.bridge("gateway.event", frame)
        }

        private fun payloadFor(type: String): Any? {
            val promptId = if (promptSeeds.isEmpty() || random.nextBoolean()) {
                "prompt-${requestSeq++}-" + text().take(8)
            } else {
                promptSeeds[random.nextInt(promptSeeds.size)]
            }
            return when (type) {
                "message.start" -> mapOf("turn_id" to "turn-" + random.nextInt(50), "display_kind" to "chat")
                "message.delta" -> mapOf(
                    "text" to when (random.nextInt(16)) {
                        0 -> null
                        1 -> random.nextInt()
                        else -> if (random.nextBoolean()) longText() else text() + "🚀"
                    },
                    "turn_id" to "turn-" + random.nextInt(50),
                    "segment" to random.nextInt(3),
                    "offset" to random.nextInt(500),
                )
                "message.complete" -> mapOf(
                    "text" to if (random.nextInt(5) == 0) longText() else "完成：" + text(),
                    "status" to listOf("complete", "error", "interrupted")[random.nextInt(3)],
                )
                "tool.start" -> mapOf(
                    "tool_id" to "tool-" + random.nextInt(10),
                    "name" to listOf("terminal", "browser", "clarify", "")[random.nextInt(4)],
                    "context" to text(),
                    "args" to mapOf("command" to text()),
                )
                "tool.progress" -> mapOf(
                    "tool_id" to "tool-" + random.nextInt(10),
                    "name" to "terminal",
                    "progress" to random.nextInt(10) - 2,
                    "total" to random.nextInt(10),
                    "percent" to when (random.nextInt(7)) {
                        0 -> null
                        1 -> "bad"
                        2 -> 150
                        3 -> -5
                        else -> random.nextInt(101)
                    },
                    "message" to text(),
                )
                "tool.complete" -> mapOf(
                    "tool_id" to "tool-" + random.nextInt(10),
                    "name" to "terminal",
                    "duration_s" to random.nextDouble() * 5.0,
                    "result" to "{\"exit_code\":0,\"output\":\"" + text().take(20) + "\"}",
                    "summary" to text(),
                )
                "approval.request" -> {
                    promptSeeds.add(promptId)
                    if (promptSeeds.size > 128) promptSeeds.removeAt(0)
                    val choices = when (random.nextInt(5)) {
                        0 -> listOf("once", "deny")
                        1 -> listOf("once", "deny", "session", "always")
                        2 -> listOf("deny")
                        3 -> listOf("once", "deny", "always")
                        else -> listOf("session", "once", "deny")
                    }
                    val payload = LinkedHashMap<String, Any?>()
                    payload["kind"] = "approval"
                    payload["prompt_id"] = promptId
                    if (random.nextBoolean()) payload["request_id"] = promptId
                    payload["execution_generation"] = random.nextInt(12)
                    payload["command"] = if (random.nextInt(4) == 0) longText() else "rm -rf /tmp/" + text().take(20)
                    payload["description"] = text()
                    payload["choices"] = choices
                    if (random.nextInt(6) == 0) {
                        payload["kind"] = listOf("access", "network")[random.nextInt(2)]
                        payload["path"] = "/root/workspace/" + text().take(12)
                        payload["host"] = "example.invalid"
                    }
                    payload
                }
                "clarify.request" -> {
                    promptSeeds.add(promptId)
                    if (promptSeeds.size > 128) promptSeeds.removeAt(0)
                    val choices = when (random.nextInt(5)) {
                        0 -> emptyList()
                        1 -> listOf("A", "B")
                        2 -> listOf("staging", "production", "本地开发环境（仅用于验证）", longText())
                        3 -> listOf(text().ifBlank { "选项" })
                        else -> listOf("1", "2", "3")
                    }
                    mapOf(
                        "kind" to "clarify",
                        "prompt_id" to promptId,
                        "execution_generation" to random.nextInt(12),
                        "question" to (if (random.nextInt(5) == 0) longText() else "请选择：" + text()),
                        "choices" to choices,
                        "multi_select" to random.nextBoolean(),
                    )
                }
                "approval.settled", "clarify.settled" -> mapOf("prompt_id" to promptId)
                "request.cancel" -> mapOf("id" to promptId, "method" to "clarify", "reason" to "timeout")
                "error" -> mapOf("message" to "错误：" + text(), "code" to "timeout")
                "session.replay_gap", "notification.show" -> mapOf("text" to text(), "key" to "k" + random.nextInt(4))
                "notification.clear" -> mapOf("key" to "k" + random.nextInt(4))
                "session.info" -> mapOf(
                    "running" to random.nextBoolean(),
                    "execution_generation" to random.nextInt(12),
                    "body" to text(),
                    "phase" to listOf("thinking", "streaming", "tool", "completed", "failed", "interrupted")[random.nextInt(6)],
                )
                else -> mapOf("text" to text())
            }
        }

        private fun serverRequest() {
            bridgeFrames += 1
            val method = listOf("approval", "clarify", "clarify", "approval", "secret", "plugin.request", "unknown")[random.nextInt(7)]
            val session = if (random.nextInt(15) == 0) maybeBadString() else pickSession()
            val requestId = if (random.nextInt(20) == 0) maybeBadString() else "srv-" + requestSeq++
            val choices = when (random.nextInt(4)) {
                0 -> listOf("once", "deny")
                1 -> listOf("once", "deny", "session", "always")
                2 -> listOf("deny")
                else -> listOf("once", "deny", "always")
            }
            val params: Any? = when (method) {
                "approval" -> {
                    val promptId = "srv-prompt-${requestSeq++}"
                    promptSeeds.add(promptId)
                    if (promptSeeds.size > 128) promptSeeds.removeAt(0)
                    mapOf(
                        "session_id" to session,
                        "request_id" to if (random.nextInt(6) == 0) null else promptId,
                        "command" to (if (random.nextBoolean()) longText() else "chmod +x " + text().take(16)),
                        "description" to text(),
                        "choices" to choices,
                        "kind" to if (random.nextInt(5) == 0) listOf("access", "network")[random.nextInt(2)] else "command",
                        "path" to "/root/workspace/" + text().take(10),
                        "host" to "example.invalid",
                        "execution_generation" to random.nextInt(12),
                        "replayed" to random.nextBoolean(),
                    )
                }
                "clarify" -> {
                    val count = if (random.nextInt(5) == 0) 0 else 1 + random.nextInt(2)
                    val questions = (0 until count).map { index ->
                        mapOf(
                            "qid" to "q$index",
                            "question" to (if (random.nextInt(6) == 0) longText() else "问题$index：" + text()),
                            "choices" to when (random.nextInt(4)) {
                                0 -> emptyList<String>()
                                1 -> null
                                2 -> listOf("A", "B", "选项 🚀")
                                else -> listOf(longText())
                            },
                            "multi_select" to random.nextBoolean(),
                        )
                    }
                    mapOf(
                        "session_id" to session,
                        "questions" to questions,
                        (if (random.nextBoolean()) "answers" else "extra") to
                            (if (random.nextBoolean()) mapOf("q0" to "A") else "ignored"),
                        "replayed" to random.nextBoolean(),
                    )
                }
                "secret" -> mapOf("session_id" to session, "env_var" to "DEMO_KEY", "prompt" to "输入密钥")
                else -> mapOf("session_id" to session, "payload" to mapOf("x" to text()))
            }
            val frame = LinkedHashMap<String, Any?>()
            frame["requestId"] = requestId
            frame["method"] = method
            frame["params"] = if (random.nextInt(18) == 0) "not-a-map" else params
            coordinator.bridge("gateway.server_request", frame)
        }

        private fun phoneStatus() {
            phoneFrames += 1
            if (random.nextInt(8) == 0) {
                // 畸形/无版本状态必须被安静拒绝，不改变当前快照。
                val bad = LinkedHashMap<String, Any?>()
                when (random.nextInt(6)) {
                    0 -> {}
                    1 -> bad["statusRevision"] = "NaN"
                    2 -> bad["statusRevision"] = -random.nextInt(5) - 1
                    3 -> { bad["statusRevision"] = phoneRevision + 1; bad["tasks"] = "not-a-list" }
                    4 -> { bad["statusRevision"] = phoneRevision + 1; bad["taskProtocol"] = 2; bad["tasks"] = listOf(mapOf("id" to 1, "sessionId" to pickSession(), "active" to true)) }
                    else -> { bad["statusRevision"] = phoneRevision; bad["tasks"] = emptyList<Any?>() }
                }
                coordinator.phone(bad)
                return
            }
            // 大部分时间版本递增，偶尔发旧/重复版本。
            phoneRevision = if (random.nextInt(6) == 0) (phoneRevision - random.nextInt(3)).coerceAtLeast(0L) else phoneRevision + 1 + random.nextInt(3)
            val taskCount = random.nextInt(4)
            val tasks = (0 until taskCount).map { index ->
                val id = 1L + random.nextInt(80)
                val task = LinkedHashMap<String, Any?>()
                task["id"] = id
                task["sessionId"] = pickSession()
                task["active"] = random.nextInt(6) != 0
                task["paused"] = random.nextBoolean()
                task["app"] = when (random.nextInt(6)) {
                    0 -> text()
                    1 -> longText()
                    2 -> "  微信\u0000\t\n浏览器  "
                    3 -> 42
                    else -> "应用$index"
                }
                if (random.nextBoolean()) task["backgroundSlot"] = random.nextBoolean()
                if (random.nextInt(8) == 0) task["parkedDisplay"] = mapOf("displayId" to index)
                if (random.nextInt(8) == 0) task["waitingForScreen"] = "background"
                if (random.nextInt(12) == 0) task["retiring"] = true
                if (random.nextInt(12) == 0) task["stopped"] = true
                if (random.nextInt(5) == 0) task["unknownNested"] = listOf(mapOf("k" to text()), 1, null)
                task
            }
            val status = LinkedHashMap<String, Any?>()
            status["statusRevision"] = phoneRevision.takeIf { it > 0 } ?: 1L
            status["enabled"] = random.nextBoolean()
            status["selectedTaskId"] = tasks.firstOrNull()?.get("id")
            status["taskProtocol"] = if (random.nextInt(12) == 0) 2 else 1
            status["background"] = mapOf("available" to random.nextBoolean())
            status["tasks"] = if (random.nextInt(15) == 0) listOf("bad", mapOf("id" to "x")) else tasks
            coordinator.phone(status)
        }

        private fun garbageFrame() {
            bridgeFrames += 1
            when (random.nextInt(10)) {
                0 -> coordinator.bridge("gateway.event", emptyMap())
                1 -> coordinator.bridge("gateway.event", mapOf("type" to random.nextInt(), "session_id" to pickSession()))
                2 -> coordinator.bridge("gateway.event", mapOf("type" to "message.delta", "session_id" to pickSession(), "payload" to null))
                3 -> coordinator.bridge("gateway.event", mapOf("type" to "message.delta", "session_id" to "x".repeat(600), "payload" to emptyMap<String, Any?>()))
                4 -> coordinator.bridge("gateway.event", mapOf("type" to "message.delta", "session_id" to "   ", "payload" to emptyMap<String, Any?>()))
                5 -> coordinator.bridge("gateway.server_request", emptyMap())
                6 -> coordinator.bridge("gateway.server_request", mapOf("requestId" to "r", "method" to null, "params" to emptyMap<String, Any?>()))
                7 -> coordinator.bridge("gateway.server_request", mapOf("requestId" to "r", "method" to "approval", "params" to "oops"))
                8 -> coordinator.bridge("something.else", mapOf("session_id" to pickSession(), "type" to "message.delta"))
                else -> coordinator.bridge(
                    "gateway.event",
                    mapOf(
                        "type" to "clarify.request",
                        "session_id" to pickSession(),
                        "payload" to mapOf("kind" to "clarify", "prompt_id" to 123, "choices" to "not-list"),
                    ),
                )
            }
        }

        private fun probeReceipt() {
            val card = coordinator.card ?: return
            val ids = CardInvariants.actionIds(card)
            // open 与不存在动作永远不能转成回执。
            assertNull(coordinator.respond("open", "text"))
            assertNull(coordinator.respond("missing-action-" + random.nextInt(100), "text"))
            if (ids.isEmpty()) return
            val id = ids[random.nextInt(ids.size)]
            val textArg = when (random.nextInt(8)) {
                0 -> null
                1 -> ""
                2 -> "   "
                3 -> "x".repeat(4097)
                4 -> longText()
                5 -> "中文回复 🚀 " + text()
                else -> text().ifBlank { "ok" }
            }
            val call = coordinator.respond(id, textArg)
            if (id == "open") {
                assertNull("open 动作只能打开应用，不能执行回执", call)
            } else if (call != null) {
                CardInvariants.validateCallShape(call, "seed=$seed id=$id")
            } else if (id == "reply" && (textArg == null || textArg.isBlank() || textArg.length > 4096)) {
                // 非法文本回复按契约拒绝。
            } else if (card["kind"] in setOf("approval", "input")) {
                // 待处理请求的本地动作若非 open 且参数合法，应可形成回执。
                org.junit.Assert.fail("seed=$seed 动作 $id 未形成回执")
            }
            // 生成回执本身不能修改协调器状态。
            assertEquals(snapshot(card), snapshot(coordinator.card))
        }

        private fun probeCurrentCard(card: Map<String, Any?>) {
            val live = CardInvariants.liveData(card)
            // promote 不能在非活动/非提升状态泄漏；至少必须是布尔且不越权。
            if (live["ongoing"] == false) {
                assertEquals("任务结束后不应提升通知", false, live["promote"])
            }
            // 对卡片里的每个动作，open 永远不可执行，其余若返回必须是合法形状。
            for (id in CardInvariants.actionIds(card)) {
                if (id == "open") {
                    assertNull(coordinator.respond(id))
                } else {
                    val call = coordinator.respond(id, "测试")
                    if (call != null) CardInvariants.validateCallShape(call, "seed=$seed card id=$id")
                }
            }
        }

        private fun snapshot(card: Map<String, Any?>?): String {
            if (card == null) return "null"
            val copy = LinkedHashMap<String, Any?>()
            for ((key, value) in card) {
                if (key != "extensions") {
                    copy[key] = value
                    continue
                }
                val extensions = LinkedHashMap<String, Any?>()
                val map = value as? Map<*, *> ?: emptyMap<Any?, Any?>()
                for ((namespace, entry) in map) {
                    if (namespace == CardInvariants.LIVE && entry is Map<*, *>) {
                        val data = LinkedHashMap<String, Any?>()
                        val rawData = entry["data"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                        for ((k, v) in rawData) {
                            data[k as String] = if (k == "startedAt") 0L else v
                        }
                        extensions[namespace.toString()] = mapOf("version" to entry["version"], "data" to data)
                    } else {
                        extensions[namespace.toString()] = entry
                    }
                }
                copy[key] = extensions
            }
            return CardInvariants.stableString(copy)
        }
    }
}
