package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.HermesCoordinator
import io.github.djasdh.hermes_go.hermes.StateChange
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可复现的基于种子的序列 fuzz：模拟 Node 版本化 desktop.changed/desktop.state、
 * 手机状态与通知动作回执。不只统计不崩溃，还在每一步检查卡片、扩展与回执结构不变量。
 */
class HermesCoordinatorFuzzTest {
    @Test
    fun seededSequencesCoverThousandsOfDesktopStatesAndStayReproducible() {
        val seeds = listOf(0x5EED_2026L, 42L, 1337L, 20_261_216L)
        var desktopFrames = 0L
        var phoneFrames = 0L
        for (seed in seeds) {
            val result = runSeed(seed, steps = 2_400, recordSnapshots = false)
            desktopFrames += result.desktopFrames
            phoneFrames += result.phoneFrames
            assertTrue("seed=$seed desktop 帧数不足", result.desktopFrames >= 700L)
        }
        assertTrue("至少应处理数千个 Desktop 状态帧，实际 $desktopFrames", desktopFrames >= 3_000L)
        assertTrue("手机状态快照也应被覆盖，实际 $phoneFrames", phoneFrames >= 200L)

        // 同一种子两次运行必须产生完全相同的卡片与回执序列。
        val first = runSeed(20_261_216L, steps = 700, recordSnapshots = true)
        val second = runSeed(20_261_216L, steps = 700, recordSnapshots = true)
        assertEquals(first.snapshots.size, 700)
        assertEquals(first.snapshots, second.snapshots)
        assertTrue(first.desktopFrames >= 200L)
    }

    @Test
    fun malformedUnicodeAndPermissionsNeverEscapeCardOrReceiptContract() {
        val runner = Runner(0xBAD_F00DL)
        val unicode = "中文🚀e\u0301\u05e9\u0000\n" + "长文本".repeat(80) + "🔥"
        runner.coordinator.applyChanged(
            runner.changedFrame(
                session = "sess-unicode-🚀",
                profile = "default",
                epoch = "epoch-unicode",
                version = 1,
                baseVersion = 0,
                patch = mapOf(
                    "busy" to true,
                    "executionGeneration" to 1L,
                    "prompts" to listOf(
                        mapOf(
                            "kind" to "approval",
                            "approvalKind" to "approval",
                            "prompt_id" to "中文-prompt-🚀",
                            "requestId" to null,
                            "execution_generation" to 1L,
                            "session_id" to "sess-unicode-🚀",
                            "command" to unicode,
                            "description" to "带控制字符\u0000和 emoji ✅",
                            "choices" to listOf("once", "deny", "session", "always"),
                        ),
                    ),
                ),
                messageStart = 0,
                messageTail = listOf(runner.assistantMessage("正文", pending = false)),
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
            assertNotNull(ok)
            CardInvariants.validateCallShape(ok!!, "unicode reply ok")
        }
    }

    private class RunResult(
        val desktopFrames: Long,
        val phoneFrames: Long,
        val snapshots: List<String>,
    )

    private fun runSeed(seed: Long, steps: Int, recordSnapshots: Boolean): RunResult =
        Runner(seed).run(steps, recordSnapshots)

    private class Model(
        val session: String,
        val profile: String,
        val epoch: String,
    ) {
        var version = 0L
        val state = LinkedHashMap<String, Any?>()
        val messages: MutableList<Any?> = ArrayList()
    }

    private class Runner(val seed: Long) {
        val random = Random(seed)
        val coordinator = HermesCoordinator()
        val snapshots = ArrayList<String>()
        var desktopFrames = 0L
        var phoneFrames = 0L
        var requestSeq = 0L
        var phoneRevision = 0L
        val sessions = listOf("sess-1", "sess-2", "sess-中文-🚀", "sess-\u05e9\u05dc\u05d5\u05dd", "s-3")
        val profiles = listOf("default", "work")
        val models = LinkedHashMap<Pair<String, String>, Model>()
        val tokens = listOf(
            "a", "Z", "0", "中", "文", "🚀", "🔥", "✅", "e\u0301", "\u05e9", "\n", "\t", " ", "\"", "\\", "🛠\ufe0f", "🧪",
        )

        fun run(steps: Int, record: Boolean): RunResult {
            repeat(steps) { step ->
                when (choose()) {
                    0, 1, 2, 3 -> desktopChanged()
                    4 -> desktopStateSnapshot()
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
                    models.clear()
                    CardInvariants.validate(coordinator.card, "seed=$seed reset=$step")
                }
            }
            return RunResult(desktopFrames, phoneFrames, snapshots.toList())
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
        private fun pickProfile(): String = profiles[random.nextInt(profiles.size)]

        fun assistantMessage(text: String? = null, pending: Boolean? = null): Map<String, Any?> = linkedMapOf(
            "id" to "msg-${random.nextInt(1000)}",
            "role" to "assistant",
            "parts" to listOfNotNull(
                if (text != null) mapOf("type" to "text", "text" to text) else null,
                mapOf("type" to "reasoning", "text" to text()),
                mapOf(
                    "type" to "tool-call",
                    "toolName" to "terminal",
                    "toolCallId" to "call-${random.nextInt(8)}",
                    "args" to mapOf("command" to text()),
                    "result" to "SECRET-TOOL-RESULT",
                ),
            ),
        ).apply {
            if (pending != null) put("pending", pending)
            if (random.nextInt(8) == 0) put("hidden", true)
        }

        private fun randomMessages(): List<Any?> {
            val count = random.nextInt(4)
            return (0 until count).map { index ->
                val role = when (random.nextInt(5)) {
                    0 -> "user"
                    1 -> "system"
                    else -> "assistant"
                }
                if (role != "assistant") {
                    mapOf(
                        "id" to "m-$index-${random.nextInt(100)}",
                        "role" to role,
                        "parts" to listOf(mapOf("type" to "text", "text" to text())),
                    )
                } else {
                    assistantMessage(
                        text = when (random.nextInt(5)) {
                            0 -> null
                            1 -> longText()
                            else -> "回复 " + text() + "🚀"
                        },
                        pending = if (random.nextBoolean()) random.nextBoolean() else null,
                    )
                }
            } + if (random.nextInt(6) == 0) {
                listOf(mapOf("id" to "hidden", "role" to "assistant", "hidden" to true,
                    "parts" to listOf(mapOf("type" to "text", "text" to "SECRET-HIDDEN"))))
            } else emptyList()
        }

        private fun promptProjection(session: String): Map<String, Any?> {
            val kind = if (random.nextBoolean()) "approval" else "clarify"
            val promptId = "prompt-${requestSeq++}-${random.nextInt(30)}"
            val requestId = if (random.nextInt(3) == 0) null else "srv-${requestSeq++}"
            val generation = if (requestId == null) random.nextInt(12).toLong() else null
            if (kind == "approval") {
                val choices = when (random.nextInt(5)) {
                    0 -> listOf("once", "deny")
                    1 -> listOf("once", "deny", "session", "always")
                    2 -> listOf("deny")
                    3 -> listOf("once", "deny", "always")
                    else -> listOf("session", "once", "deny")
                }
                val approvalKind = if (requestId == null) {
                    listOf("approval", null)[random.nextInt(2)]
                } else {
                    listOf(null, "command", "access", "network")[random.nextInt(4)]
                }
                return linkedMapOf<String, Any?>(
                    "kind" to "approval",
                    "approvalKind" to approvalKind,
                    "prompt_id" to promptId,
                    "requestId" to requestId,
                    "execution_generation" to generation,
                    "choices" to choices,
                    "session_id" to session,
                    "command" to if (random.nextInt(4) == 0) longText() else "rm -rf /tmp/" + text().take(20),
                    "description" to text(),
                ).apply {
                    if (approvalKind == "access") put("path", "/root/workspace/" + text().take(12) + "x")
                    if (approvalKind == "network") put("host", "example.invalid")
                    if (random.nextInt(8) == 0) put("edit", mapOf("text" to "x"))
                    if (random.nextInt(7) == 0) put("smart_denied", true)
                }
            }
            val questionText = if (random.nextInt(6) == 0) longText() else "请选择：" + text().ifBlank { "问题" }
            val choices = when (random.nextInt(5)) {
                0 -> emptyList()
                1 -> listOf("A", "B")
                2 -> listOf("staging", "production", "本地开发环境（仅用于验证）", longText())
                3 -> listOf(text().ifBlank { "选项" })
                else -> listOf("1", "2", "3")
            }
            val multi = random.nextBoolean()
            val questions = if (random.nextInt(4) == 0) {
                listOf(
                    mapOf("qid" to "q0", "question" to questionText, "choices" to choices, "multi_select" to multi),
                    mapOf("qid" to "q1", "question" to "备注", "choices" to emptyList<String>()),
                )
            } else null
            return linkedMapOf<String, Any?>(
                "kind" to "clarify",
                "approvalKind" to null,
                "prompt_id" to promptId,
                "requestId" to requestId,
                "execution_generation" to generation,
                "choices" to choices,
                "session_id" to session,
                "question" to questionText,
                "multi_select" to multi,
            ).apply {
                if (questions != null) put("questions", questions)
                if (random.nextInt(8) == 0) put("answers", mapOf("q1" to "A"))
            }
        }

        private fun randomPrompts(session: String): List<Any?> {
            val count = random.nextInt(4)
            return (0 until count).map { index ->
                if (random.nextInt(12) == 0) {
                    // 畸形投影应被静默丢弃。
                    listOf(
                        mapOf("kind" to "approval", "prompt_id" to 123, "session_id" to session),
                        mapOf("kind" to "unknown", "prompt_id" to "bad", "session_id" to session),
                        mapOf("kind" to "approval", "prompt_id" to "bad-$index", "session_id" to session,
                            "choices" to listOf("once", "root")),
                    )[random.nextInt(3)]
                } else {
                    promptProjection(session)
                }
            }
        }

        private fun randomTools(): Map<String, Any?> {
            if (random.nextInt(4) == 0) return emptyMap()
            val count = 1 + random.nextInt(2)
            return (0 until count).associate { index ->
                "tool-$index" to mapOf(
                    "message" to text(),
                    "percent" to when (random.nextInt(5)) {
                        0 -> random.nextInt(150) - 20
                        1 -> "bad"
                        else -> random.nextInt(101)
                    },
                )
            }
        }

        fun changedFrame(
            session: String,
            profile: String,
            epoch: Any,
            version: Long,
            baseVersion: Long,
            patch: Map<String, Any?>,
            messageStart: Long? = null,
            messageTail: List<Any?>? = null,
        ): Map<String, Any?> = buildMap {
            put("epoch", epoch)
            put("profile", profile)
            put("session_id", session)
            put("stored_session_id", if (random.nextInt(5) == 0) "stored-${random.nextInt(8)}" else null)
            put("version", version)
            put("baseVersion", baseVersion)
            put("patch", patch)
            if (messageStart != null || messageTail != null) {
                put("messageStart", messageStart ?: 0L)
                put("messageTail", messageTail ?: emptyList<Any?>())
            }
        }

        private fun desktopChanged() {
            desktopFrames += 1
            val key = sessions[random.nextInt(sessions.size)] to pickProfile()
            val existing = models[key]
            if (existing == null) {
                val model = Model(key.first, key.second, "epoch-${random.nextInt(6)}")
                val patch = LinkedHashMap<String, Any?>()
                patch["busy"] = random.nextBoolean()
                patch["executionGeneration"] = random.nextInt(12).toLong()
                patch["title"] = "标题 " + text().take(20)
                patch["toolProgress"] = randomTools()
                patch["prompts"] = randomPrompts(model.session)
                model.state.putAll(patch)
                model.messages.addAll(randomMessages())
                val start = if (model.messages.isNotEmpty()) 0L else null
                val tail = if (start != null) model.messages.toList() else null
                model.version = 1L
                models[key] = model
                val result = coordinator.applyChanged(
                    changedFrame(
                        model.session, model.profile, model.epoch, version = 1L, baseVersion = 0L,
                        patch = patch, messageStart = start, messageTail = tail,
                    ),
                )
                assertEquals("新会话初始化必须应用: ${result}", StateChange.Applied(model.session, model.profile), result)
                return
            }

            val allowedBase = existing.version
            val mismatch = random.nextInt(10) == 0
            if (mismatch) {
                val base = allowedBase + 1 + random.nextInt(3)
                val version = base + 1
                val result = coordinator.applyChanged(
                    changedFrame(
                        existing.session, existing.profile, existing.epoch, version = version, baseVersion = base,
                        patch = mapOf("busy" to random.nextBoolean(), "title" to "gap " + text().take(10)),
                    ),
                )
                assertEquals("漏帧必须请求完整状态", StateChange.NeedState(existing.session, existing.profile), result)
                return
            }
            if (random.nextInt(10) == 0) {
                // 重复/倒退版本应被拒绝。
                val staleVersion = existing.version
                val result = coordinator.applyChanged(
                    changedFrame(
                        existing.session, existing.profile, existing.epoch,
                        version = staleVersion, baseVersion = allowedBase + 5,
                        patch = mapOf("busy" to !(existing.state["busy"] == true)),
                    ),
                )
                assertEquals(StateChange.Ignored, result)
                return
            }

            val patch = LinkedHashMap<String, Any?>()
            if (random.nextInt(3) != 0) patch["busy"] = random.nextBoolean()
            if (random.nextInt(4) == 0) patch["executionGeneration"] = random.nextInt(12).toLong()
            if (random.nextInt(5) == 0) patch["title"] = text().take(30)
            if (random.nextInt(4) == 0) patch["toolProgress"] = randomTools()
            if (random.nextInt(3) == 0) patch["prompts"] = randomPrompts(existing.session)
            if (random.nextInt(8) == 0) patch["error"] = if (random.nextBoolean()) null else "错误 " + text().take(10)
            if (random.nextInt(8) == 0) patch["interrupted"] = random.nextBoolean()

            var messageStart: Long? = null
            var messageTail: List<Any?>? = null
            if (random.nextBoolean()) {
                val oldMessages = existing.messages.toList()
                val start = random.nextInt(oldMessages.size + 1).toLong()
                val tail = randomMessages()
                messageStart = start
                messageTail = tail
                existing.messages.clear()
                existing.messages.addAll(oldMessages.take(start.toInt()) + tail)
            }

            existing.state.putAll(patch)
            existing.version += 1
            val result = coordinator.applyChanged(
                changedFrame(
                    existing.session, existing.profile, existing.epoch,
                    version = existing.version, baseVersion = allowedBase,
                    patch = patch, messageStart = messageStart, messageTail = messageTail,
                ),
            )
            assertEquals(
                "合法增量必须应用: epoch=${existing.epoch} version=${existing.version}",
                StateChange.Applied(existing.session, existing.profile),
                result,
            )
        }

        private fun desktopStateSnapshot() {
            desktopFrames += 1
            val key = sessions[random.nextInt(sessions.size)] to pickProfile()
            val existing = models[key]
            val model = existing ?: Model(key.first, key.second, "epoch-${random.nextInt(6)}").also {
                models[key] = it
            }
            val stale = existing != null && random.nextInt(6) == 0
            val version = if (stale) (model.version - random.nextInt(2)).coerceAtLeast(0L) else model.version + 1
            val state = if (stale) {
                LinkedHashMap(model.state).apply {
                    put("title", "stale")
                    put("messages", model.messages.toList())
                }
            } else {
                val next = LinkedHashMap(model.state)
                if (existing == null || random.nextBoolean()) next["busy"] = random.nextBoolean()
                if (random.nextInt(3) == 0) next["executionGeneration"] = random.nextInt(12).toLong()
                if (random.nextInt(4) == 0) next["toolProgress"] = randomTools()
                if (random.nextInt(3) == 0) next["prompts"] = randomPrompts(model.session)
                val messages = if (random.nextBoolean()) randomMessages() else model.messages.toList()
                next["messages"] = messages
                if (existing != null) {
                    model.state.clear()
                    model.state.putAll(next)
                    model.state.remove("messages")
                    model.messages.clear()
                    model.messages.addAll(messages)
                    model.version = version
                } else {
                    model.state.putAll(next)
                    model.state.remove("messages")
                    model.messages.clear()
                    model.messages.addAll(messages)
                    model.version = version
                }
                next
            }
            val frame = mapOf(
                "epoch" to model.epoch,
                "profile" to model.profile,
                "session_id" to model.session,
                "stored_session_id" to null,
                "version" to version,
                "state" to state,
            )
            val applied = coordinator.applyState(frame)
            if (stale) assertTrue("旧版本完整快照必须丢弃", !applied)
            else assertTrue("新版本完整快照必须应用", applied)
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
            desktopFrames += 1
            when (random.nextInt(12)) {
                0 -> coordinator.bridge("desktop.changed", emptyMap())
                1 -> coordinator.bridge("desktop.changed", mapOf("session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e"))
                2 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e",
                    "version" to "bad", "baseVersion" to 0, "patch" to emptyMap<String, Any?>()))
                3 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "baseVersion" to 0, "patch" to "not-map"))
                4 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to "x".repeat(600), "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "baseVersion" to 0, "patch" to emptyMap<String, Any?>()))
                5 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to "   ", "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "baseVersion" to 0, "patch" to emptyMap<String, Any?>()))
                6 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "baseVersion" to 0, "patch" to emptyMap<String, Any?>(),
                    "messageStart" to 0L))
                7 -> coordinator.bridge("desktop.changed", mapOf(
                    "session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "baseVersion" to 0, "patch" to emptyMap<String, Any?>(),
                    "messageStart" to -1L, "messageTail" to emptyList<Any?>()))
                8 -> coordinator.bridge("desktop.state", mapOf("session_id" to pickSession(), "profile" to pickProfile()))
                9 -> coordinator.bridge("desktop.state", mapOf(
                    "session_id" to pickSession(), "profile" to pickProfile(), "epoch" to "e",
                    "version" to 1, "state" to "not-map"))
                10 -> coordinator.bridge("something.else", mapOf("session_id" to pickSession(), "type" to "message.delta"))
                else -> coordinator.applyChanged(
                    changedFrame(
                        session = "sess-unknown", profile = "unknown", epoch = "epoch-x",
                        version = 1, baseVersion = 0, patch = emptyMap(),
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
            val prompt = coordinator.prompt ?: return
            val profile = coordinator.shownKey?.first ?: return
            val answer = prompt.choices.firstOrNull() ?: "ok"
            val inv = coordinator.answerCall(
                mapOf(
                    "profile" to profile,
                    "session_id" to prompt.sessionId,
                    "execution_generation" to prompt.generation,
                    "prompt_id" to prompt.promptId,
                    "requestId" to prompt.requestId,
                    "kind" to prompt.kind,
                    "answer" to answer,
                ),
            )
            if (inv != null) CardInvariants.validateCallShape(inv.call, "seed=$seed answerCall")
            assertEquals(snapshot(card), snapshot(coordinator.card))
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
