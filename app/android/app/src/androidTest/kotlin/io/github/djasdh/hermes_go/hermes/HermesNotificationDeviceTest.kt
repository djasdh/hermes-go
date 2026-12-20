package io.github.djasdh.hermes_go.hermes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.hermes.notification.LiveNotification
import io.github.djasdh.hermes_go.phone.PhoneCaller
import io.github.djasdh.hermes_go.phone.PhoneControl
import io.github.djasdh.hermes_go.runtime.HermesBridgeFrame
import io.github.djasdh.hermes_go.runtime.HermesBridgeProtocol
import io.github.djasdh.hermes_go.runtime.HermesJson
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** 仅模拟 Bridge 对端；通知、系统 PendingIntent、广播及内联输入都走 Android 真实实现。 */
@Suppress("DEPRECATION")
class HermesNotificationDeviceTest : InstrumentationTestCase() {
    private val epoch = "11111111-1111-4111-8111-111111111111"
    private val app get() = instrumentation.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val calls = LinkedBlockingQueue<BridgeCall>()
    private var version = 0L
    private var stateSnapshot: Fields? = null
    private lateinit var host: HermesNotifications

    override fun setUp() {
        super.setUp()
        assertTrue("需要模拟器授予通知权限", manager.areNotificationsEnabled())
        manager.createNotificationChannel(NotificationChannel("hermes_runtime", "Hermes 本机运行时", NotificationManager.IMPORTANCE_LOW))
        version = 0L
        stateSnapshot = null
        calls.clear()
        instrumentation.runOnMainSync {
            host = HermesNotifications(app, { method, args, done ->
                calls.add(method to args)
                when (method) {
                    "desktop.answer" -> done(Result.success(true))
                    "desktop.state" -> done(Result.success(stateSnapshot ?: mapOf(
                        "epoch" to epoch, "profile" to "default", "session_id" to "chat",
                        "stored_session_id" to null, "version" to version,
                        "state" to mapOf("busy" to false, "messages" to emptyList<Any?>()),
                    )))
                    else -> done(Result.success(mapOf("ok" to true)))
                }
            })
            host.start()
            host.bridge("connection.state", mapOf("state" to "connected", "epoch" to epoch))
        }
    }

    override fun tearDown() {
        if (::host.isInitialized) instrumentation.runOnMainSync { host.close() }
        super.tearDown()
    }

    private fun frame(data: Fields, event: String = "desktop.changed"): HermesBridgeFrame.Event {
        val json = HermesJson.fromMap(mapOf("type" to "event", "event" to event, "data" to data))
        return HermesBridgeProtocol.parse(json.toString()) as HermesBridgeFrame.Event
    }

    private fun changed(
        patch: Fields = emptyMap(),
        session: String = "chat",
        profile: String = "default",
        epoch: String = this.epoch,
        messageStart: Long? = null,
        messageTail: List<Any?>? = null,
    ): Fields {
        val base = version
        version += 1
        val data = linkedMapOf<String, Any?>(
            "epoch" to epoch,
            "profile" to profile,
            "session_id" to session,
            "stored_session_id" to null,
            "version" to version,
            "baseVersion" to base,
            "patch" to patch,
        )
        if (messageStart != null || messageTail != null) {
            data["messageStart"] = messageStart ?: 0L
            data["messageTail"] = messageTail ?: emptyList<Any?>()
        }
        return data
    }

    private fun emitChanged(
        patch: Fields = emptyMap(),
        session: String = "chat",
        profile: String = "default",
        epoch: String = this.epoch,
        messageStart: Long? = null,
        messageTail: List<Any?>? = null,
    ) {
        val event = frame(changed(patch, session, profile, epoch, messageStart, messageTail))
        instrumentation.runOnMainSync { host.bridge(event.name, event.data.fields()) }
    }

    private fun assistant(
        text: String? = null,
        pending: Boolean? = null,
        extraParts: List<Map<String, Any?>> = emptyList(),
    ): Map<String, Any?> = buildMap {
        put("id", "m-${text.hashCode()}")
        put("role", "assistant")
        put("parts", listOfNotNull(text?.let { mapOf("type" to "text", "text" to it) }) + extraParts)
        if (pending != null) put("pending", pending)
    }

    private fun approvalPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 3L,
        choices: List<String> = listOf("once", "deny"),
        approvalKind: Any? = if (requestId == null) "approval" else null,
        needsReview: Boolean = choices.any { it != "once" && it != "deny" },
        session: String = "chat",
        description: String = "访问示例目录",
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "approval",
        "approvalKind" to approvalKind,
        "prompt_id" to promptId,
        "requestId" to requestId,
        "execution_generation" to generation,
        "choices" to choices,
        "session_id" to session,
        "needsReview" to needsReview,
        "freeForm" to false,
        "multiSelect" to false,
        "questions" to emptyList<Any?>(),
        "description" to description,
    )

    private fun clarifyPrompt(
        promptId: String,
        requestId: String? = null,
        generation: Long? = 3L,
        question: String? = "查询哪个城市？",
        choices: List<String> = emptyList(),
        questions: List<Map<String, Any?>>? = null,
        freeForm: Boolean = choices.isEmpty(),
        needsReview: Boolean = (questions?.size ?: 1) > 1,
        multiSelect: Boolean = false,
        session: String = "chat",
    ): Map<String, Any?> {
        val questionMaps = questions ?: listOf(
            linkedMapOf(
                "qid" to promptId,
                "question" to (question ?: ""),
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
            "choices" to choices,
            "session_id" to session,
            "needsReview" to needsReview,
            "freeForm" to freeForm,
            "multiSelect" to multiSelect,
            "questions" to questionMaps,
        )
    }

    private fun posted(marker: String, field: String = Notification.EXTRA_TEXT): Notification {
        val deadline = SystemClock.elapsedRealtime() + 6000
        while (SystemClock.elapsedRealtime() < deadline) {
            val n = manager.activeNotifications.firstOrNull { it.id == HermesNotifications.ID }?.notification
            if (n != null && n.extras.getCharSequence(field)?.contains(marker) == true) return n
            SystemClock.sleep(50)
        }
        error("没有收到预期的原生通知：$marker")
    }

    fun testStreamingApprovalReplyAndSettle() {
        emitChanged(
            patch = mapOf(
                "busy" to true,
                "executionGeneration" to 3L,
                "toolProgress" to mapOf("t1" to mapOf("message" to "运行中", "percent" to 42)),
            ),
            messageStart = 0,
            messageTail = listOf(
                assistant(
                    "正在查询天气 🌤",
                    pending = true,
                    extraParts = listOf(
                        mapOf("type" to "tool-call", "toolName" to "phone_apps", "args" to "绝密输入"),
                    ),
                ),
            ),
        )
        val tool = posted("正在查询天气")
        assertTrue(tool.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Hermes Go · 执行中", tool.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("正在查询天气 🌤", tool.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("停止任务"), tool.actions.map { it.title.toString() })
        assertFalse(tool.extras.containsKey(Notification.EXTRA_PROGRESS))
        assertFalse(tool.extras.containsKey(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(tool.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertFalse(tool.category == Notification.CATEGORY_PROGRESS)
        assertFalse(tool.extras.toString().contains("绝密输入"))
        assertEquals(Notification.VISIBILITY_PRIVATE, tool.visibility)
        if (Build.VERSION.SDK_INT >= 36) {
            val allowed = manager.canPostPromotedNotifications()
            val promoted = tool.flags and Notification.FLAG_PROMOTED_ONGOING != 0
            Log.i("HermesNativeTest", "allowed=$allowed eligible=${tool.hasPromotableCharacteristics()} promoted=$promoted chip=${tool.shortCriticalText}")
            assertFalse(promoted)
            assertNull(tool.shortCriticalText)
        }

        emitChanged(
            patch = mapOf(
                "prompts" to listOf(approvalPrompt("p1", description = "访问示例目录")),
            ),
        )
        val approval = posted("请求授权")
        assertEquals("Hermes Go · 待授权", approval.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("允许一次", "拒绝", "查看详情"), approval.actions.map { it.title.toString() })
        assertFalse(approval.extras.toString().contains("访问示例目录"))
        val allow = approval.actions.first { it.title.toString() == "允许一次" }.actionIntent
        assertTrue(approval.actions.any { it.title.toString() == "拒绝" })
        assertFalse(approval.actions.any { it.title.toString() == "始终允许" })
        allow.send()
        val result = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("desktop.answer", result.first)
        val params = result.second
        assertEquals("once", params["answer"])
        assertEquals("p1", params["prompt_id"])
        assertEquals(3L, (params["execution_generation"] as Number).toLong())
        assertEquals("default", params["profile"])
        assertEquals(epoch, params["epoch"])

        emitChanged(patch = mapOf("prompts" to listOf(clarifyPrompt("p2"))))
        val prompt = posted("查询哪个城市")
        val reply = prompt.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val input = Intent()
        RemoteInput.addResultsToIntent(reply.remoteInputs, input, Bundle().apply { putCharSequence("hermes.reply", "杭州") })
        reply.actionIntent.send(app, 0, input)
        val answer = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("desktop.answer", answer.first)
        assertEquals("杭州", answer.second["answer"])
        assertEquals("p2", answer.second["prompt_id"])
        assertEquals("default", answer.second["profile"])
        assertEquals(epoch, answer.second["epoch"])

        emitChanged(
            patch = mapOf("busy" to false, "prompts" to emptyList<Any?>()),
            messageStart = 0,
            messageTail = listOf(assistant("杭州今天多云", pending = false)),
        )
        val done = posted("杭州今天多云")
        assertTrue(done.actions.isNullOrEmpty())
        assertEquals(0, done.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(calls.isEmpty())
    }

    fun testServerFrameToAndroidAndBack() {
        emitChanged(
            patch = mapOf(
                "busy" to true,
                "executionGeneration" to 3L,
                "prompts" to listOf(
                    approvalPrompt(
                        "gateway-6",
                        requestId = "transport-5",
                        generation = null,
                        description = "准备写入文件",
                    ),
                ),
            ),
        )
        val approval = posted("请求授权")
        approval.actions.first { it.title.toString() == "拒绝" }.actionIntent.send()
        val response = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("desktop.answer", response.first)
        assertEquals("transport-5", response.second["requestId"])
        assertEquals("deny", response.second["answer"])
        assertEquals("gateway-6", response.second["prompt_id"])
        assertEquals("default", response.second["profile"])
        assertEquals(epoch, response.second["epoch"])
    }

    fun testComplexBatchReviewOnlyOffersOpenToApp() {
        emitChanged(
            patch = mapOf(
                "busy" to true,
                "executionGeneration" to 3L,
                "prompts" to listOf(
                    clarifyPrompt(
                        "batch",
                        requestId = "batch",
                        generation = null,
                        question = null,
                        choices = emptyList(),
                        questions = listOf(
                            mapOf(
                                "qid" to "a",
                                "question" to "选择区域",
                                "choices" to listOf("北京", "上海"),
                                "freeForm" to false,
                                "multiSelect" to true,
                            ),
                            mapOf(
                                "qid" to "b",
                                "question" to "备注",
                                "choices" to emptyList<String>(),
                                "freeForm" to true,
                                "multiSelect" to false,
                            ),
                        ),
                        needsReview = true,
                    ),
                ),
            ),
        )
        val review = posted("选择区域")
        assertEquals(listOf("查看问题"), review.actions.map { it.title.toString() })
        assertTrue(calls.isEmpty())
    }

    fun testMissedFrameRequestsDesktopStateSnapshot() {
        emitChanged(patch = mapOf("busy" to true, "executionGeneration" to 3L))
        posted("正在处理任务")
        stateSnapshot = mapOf(
            "epoch" to epoch,
            "profile" to "default",
            "session_id" to "chat",
            "stored_session_id" to null,
            "version" to 9,
            "state" to mapOf(
                "busy" to false,
                "executionGeneration" to 3L,
                "messages" to listOf(assistant("快照恢复完成", pending = false)),
            ),
        )
        val gap = changed(patch = mapOf("busy" to false)).toMutableMap().apply {
            put("version", 9L)
            put("baseVersion", 4L)
        }
        val gapEvent = frame(gap)
        instrumentation.runOnMainSync { host.bridge(gapEvent.name, gapEvent.data.fields()) }
        val call = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("desktop.state", call.first)
        assertEquals(mapOf("session_id" to "chat", "profile" to "default"), call.second)
        posted("快照恢复完成")
    }

    fun testConnectionEpochGatesLateInitializationAndFullSnapshot() {
        emitChanged(patch = mapOf("busy" to true, "executionGeneration" to 3L))
        posted("正在处理任务")
        // 旧/其他连接 epoch 的初始化帧直接忽略。
        version = 0L
        val late = changed(patch = mapOf("busy" to false), epoch = "22222222-2222-4222-8222-222222222222")
        val lateEvent = frame(late)
        instrumentation.runOnMainSync { host.bridge(lateEvent.name, lateEvent.data.fields()) }
        posted("正在处理任务")
    }

    fun testPhoneStateAndReplayDoNotLeakAnotherSession() {
        val coordinator = HermesCoordinator()
        assertTrue(coordinator.bindConnectionEpoch(epoch))
        coordinator.applyChanged(
            mapOf(
                "epoch" to epoch, "profile" to "default", "session_id" to "chat",
                "stored_session_id" to null, "version" to 1, "baseVersion" to 0,
                "patch" to mapOf("busy" to true, "executionGeneration" to 7L),
            ),
        )
        fun status(revision: Int, paused: Boolean) = mapOf("statusRevision" to revision, "enabled" to true, "tasks" to listOf(
            mapOf("sessionId" to "other", "active" to true, "app" to "其他会话", "id" to 111),
            mapOf("sessionId" to "chat", "active" to true, "paused" to paused, "backgroundSlot" to true,
                "id" to 100, "app" to "计算器")))
        coordinator.phone(status(2, true))
        coordinator.phone(status(1, false))
        val pending = PendingIntent.getActivity(app, 87, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = LiveNotification(app).build(checkNotNull(coordinator.card), pending, { _, _ -> pending }, pending)
        assertTrue(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("已暂停 · 后台屏 · 计算器"))
        assertFalse(n.extras.toString().contains("其他会话"))
        assertEquals(listOf("恢复", "停止操作", "接管"), n.actions.map { it.title.toString() })
    }

    fun testNotificationDrivesRealPhoneTaskWithoutAccessibility() {
        val control = PhoneControl.get(app)
        val enabled = control.isEnabled()
        val phone = control.phoneCallHost
        phone.beginLaunch()
        try {
            if (!enabled) assertTrue(control.setEnabled(true))
            emitChanged(
                patch = mapOf(
                    "busy" to true,
                    "executionGeneration" to 3L,
                    "toolProgress" to mapOf("query" to mapOf("message" to "phone_apps", "percent" to 10)),
                ),
                messageStart = 0,
                messageTail = listOf(assistant("正在操控手机", pending = true)),
            )
            val call = phone.admit(PhoneCaller("chat", "engine-id", "query", 1))
            assertFalse(call.run("apps", mapOf("query" to "com.android.settings")).isError)
            val live = posted("操控中", Notification.EXTRA_TITLE)
            val task = checkNotNull(control.liveTask())
            assertEquals("chat", control.taskSession(task.id))
            val pause = live.actions.first { it.title.toString() == "暂停" }.actionIntent
            pause.send()
            val paused = posted("已暂停", Notification.EXTRA_TITLE)
            assertTrue(control.taskState(task.id)!!.snapshot().paused)
            paused.actions.first { it.title.toString() == "恢复" }.actionIntent.send()
            val resumed = posted("操控中", Notification.EXTRA_TITLE)
            assertFalse(control.taskState(task.id)!!.snapshot().paused)
            pause.send()
            resumed.actions.first { it.title.toString() == "停止操作" }.actionIntent.send()
            posted("执行中", Notification.EXTRA_TITLE)
            assertFalse(control.taskState(task.id)?.snapshot()?.active == true)
            assertTrue(calls.isEmpty())
        } finally {
            phone.endLaunch()
            if (!enabled) control.setEnabled(false)
        }
    }

    /** 模拟器上对原生构造器和 Binder 序列化往返做固定种子的生成式测试。 */
    fun testNativeParcelFuzz() {
        val seed = 0x16a0
        val rng = Random(seed)
        val renderer = LiveNotification(app)
        val coordinator = HermesCoordinator()
        val pending = PendingIntent.getActivity(app, 99, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun frameMap(
            patch: Fields,
            messageStart: Long? = null,
            messageTail: List<Any?>? = null,
        ): Fields = linkedMapOf<String, Any?>(
            "epoch" to epoch,
            "profile" to "default",
            "session_id" to "s",
            "stored_session_id" to null,
            "version" to 1,
            "baseVersion" to 0,
            "patch" to patch,
        ).apply {
            if (messageStart != null || messageTail != null) {
                put("messageStart", messageStart ?: 0L)
                put("messageTail", messageTail ?: emptyList<Any?>())
            }
        }
        repeat(512) { index ->
            try {
                val text = listOf("", "𠮷🍀", "\u0000\n", "A".repeat(6000), "العربية", "反问？", "e\u0301").random(rng)
                val patch = linkedMapOf<String, Any?>("busy" to true, "executionGeneration" to index.toLong())
                var messageStart: Long? = null
                var messageTail: List<Any?>? = null
                when (rng.nextInt(6)) {
                    0 -> {
                        messageStart = 0L
                        messageTail = listOf(assistant(text.ifEmpty { " " }, pending = true))
                    }
                    1 -> patch["prompts"] = listOf(
                        approvalPrompt(
                            "p",
                            generation = index.toLong(),
                            choices = listOf("deny"),
                            description = text,
                            session = "s",
                        ),
                    )
                    2 -> patch["prompts"] = listOf(
                        clarifyPrompt("q", generation = index.toLong(), question = text.ifBlank { "问题" }, session = "s"),
                    )
                    3 -> {
                        patch["busy"] = false
                        messageStart = 0L
                        messageTail = listOf(assistant(text, pending = false))
                    }
                    4 -> {
                        patch["toolProgress"] = mapOf("t" to mapOf("message" to "phone_type", "percent" to rng.nextInt(-10, 130)))
                        messageStart = 0L
                        messageTail = listOf(
                            assistant(
                                text,
                                pending = true,
                                extraParts = listOf(
                                    mapOf("type" to "tool-call", "toolName" to "phone_type", "args" to "隐藏输入"),
                                ),
                            ),
                        )
                    }
                    else -> patch["toolProgress"] = mapOf("t" to mapOf(
                        "message" to "phone_type",
                        "percent" to rng.nextInt(0, 101),
                    ))
                }
                coordinator.reset()
                assertTrue(coordinator.bindConnectionEpoch(epoch))
                coordinator.applyChanged(
                    frameMap(
                        mapOf("busy" to true, "executionGeneration" to index.toLong()),
                        messageStart = 0L,
                        messageTail = listOf(assistant("开始", pending = true)),
                    ),
                )
                val next = LinkedHashMap(frameMap(patch, messageStart, messageTail))
                next["version"] = 2L
                next["baseVersion"] = 1L
                coordinator.applyChanged(next)
                val n = renderer.build(checkNotNull(coordinator.card), pending, { _, _ -> pending }, pending)
                val parcel = Parcel.obtain()
                try {
                    n.writeToParcel(parcel, 0)
                    assertTrue(parcel.dataSize() < 128 * 1024)
                    parcel.setDataPosition(0)
                    val copy = Notification.CREATOR.createFromParcel(parcel)
                    assertTrue(copy.actions.orEmpty().size <= 3)
                    assertFalse(copy.extras.toString().contains("隐藏输入"))
                    assertFalse(copy.actions.orEmpty().any { it.title.toString() == "允许一次" })
                } finally { parcel.recycle() }
            } catch (error: Throwable) {
                throw AssertionError("seed=$seed index=$index", error)
            }
        }
    }
}
