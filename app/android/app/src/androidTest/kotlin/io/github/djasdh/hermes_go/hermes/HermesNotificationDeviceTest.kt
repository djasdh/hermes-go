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
    private val app get() = instrumentation.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val calls = LinkedBlockingQueue<BridgeCall>()
    private lateinit var host: HermesNotifications

    override fun setUp() {
        super.setUp()
        assertTrue("需要模拟器授予通知权限", manager.areNotificationsEnabled())
        manager.createNotificationChannel(NotificationChannel("hermes_runtime", "Hermes 本机运行时", NotificationManager.IMPORTANCE_LOW))
        instrumentation.runOnMainSync {
            host = HermesNotifications(app, { method, args, done ->
                calls.add(method to args)
                done(Result.success(if (method == "gateway.respond") mapOf("delivered" to true) else
                    mapOf("status" to "resolved", "prompt_id" to args["params"].fields()["prompt_id"])))
            }, {})
            host.start()
        }
    }

    override fun tearDown() {
        if (::host.isInitialized) instrumentation.runOnMainSync { host.close() }
        super.tearDown()
    }

    private fun frame(data: Fields, event: String = "gateway.event"): HermesBridgeFrame.Event {
        val json = HermesJson.fromMap(mapOf("type" to "event", "event" to event, "data" to data))
        return HermesBridgeProtocol.parse(json.toString()) as HermesBridgeFrame.Event
    }

    private fun emit(type: String, seq: Int, payload: Fields = emptyMap()) {
        val event = frame(mapOf("session_id" to "chat", "type" to type, "seq" to seq, "execution_generation" to 3,
            "payload" to payload, "authority_epoch" to 10, "replay_epoch" to "epoch"))
        instrumentation.runOnMainSync { host.bridge(event.name, event.data.fields()) }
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
        emit("message.start", 1, mapOf("turn_id" to "t"))
        emit("message.delta", 2, mapOf("text" to "正在查询天气 🌤", "offset" to 0, "turn_id" to "t", "segment" to 0))
        emit("tool.start", 3, mapOf("tool_id" to "t1", "name" to "phone_apps", "args_text" to "绝密输入"))
        emit("tool.progress", 4, mapOf("tool_id" to "t1", "name" to "phone_apps", "progress" to 42, "total" to 100, "percent" to 42))
        val tool = posted("正在查询天气")
        assertTrue(tool.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(42, tool.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(tool.extras.toString().contains("绝密输入"))
        assertEquals(Notification.VISIBILITY_PRIVATE, tool.visibility)
        if (Build.VERSION.SDK_INT >= 36) {
            val allowed = manager.canPostPromotedNotifications()
            val promoted = tool.flags and Notification.FLAG_PROMOTED_ONGOING != 0
            Log.i("HermesNativeTest", "allowed=$allowed eligible=${tool.hasPromotableCharacteristics()} promoted=$promoted chip=${tool.shortCriticalText}")
            if (allowed) assertTrue(tool.hasPromotableCharacteristics())
        }
        emit("approval.request", 5, mapOf("kind" to "approval", "prompt_id" to "p1", "execution_generation" to 3,
            "description" to "访问示例目录", "choices" to listOf("once", "deny")))
        val approval = posted("请求授权")
        assertFalse(approval.extras.toString().contains("访问示例目录"))
        val allow = approval.actions.first { it.title.toString() == "允许一次" }.actionIntent
        assertTrue(approval.actions.any { it.title.toString() == "拒绝" })
        assertFalse(approval.actions.any { it.title.toString() == "始终允许" })
        allow.send()
        val result = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("gateway.request", result.first)
        assertEquals("approval.respond", result.second["method"])
        val params = result.second["params"].fields()
        assertEquals("once", params["choice"])
        assertEquals("p1", params["prompt_id"])
        assertEquals(3L, (params["execution_generation"] as Number).toLong())
        emit("clarify.request", 6, mapOf("kind" to "clarify", "prompt_id" to "p2", "execution_generation" to 3,
            "question" to "查询哪个城市？", "choices" to emptyList<String>()))
        val prompt = posted("查询哪个城市")
        allow.send()
        val reply = prompt.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val input = Intent()
        RemoteInput.addResultsToIntent(reply.remoteInputs, input, Bundle().apply { putCharSequence("hermes.reply", "杭州") })
        reply.actionIntent.send(app, 0, input)
        val answer = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("clarify.respond", answer.second["method"])
        assertEquals("杭州", answer.second["params"].fields()["answer"])
        assertEquals("p2", answer.second["params"].fields()["prompt_id"])
        emit("message.complete", 7, mapOf("status" to "complete", "text" to "杭州今天多云"))
        val done = posted("杭州今天多云")
        assertTrue(done.actions.isNullOrEmpty())
        assertEquals(0, done.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(calls.isEmpty())
    }

    fun testServerFrameToAndroidAndBack() {
        val input = frame(mapOf("method" to "approval", "requestId" to "transport-5", "params" to mapOf(
            "session_id" to "chat", "request_id" to "gateway-6", "description" to "准备写入文件",
            "choices" to listOf("once", "deny"))), "gateway.server_request")
        instrumentation.runOnMainSync { host.bridge(input.name, input.data.fields()) }
        posted("请求授权").actions.first { it.title.toString() == "拒绝" }.actionIntent.send()
        val response = checkNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertEquals("gateway.respond", response.first)
        assertEquals("transport-5", response.second["requestId"])
        assertEquals("deny", response.second["result"].fields()["choice"])
    }

    fun testBatchReviewUsesOriginalQuestionIdsAndSingleReceipt() {
        val event = frame(mapOf("method" to "clarify", "requestId" to "batch", "params" to mapOf(
            "session_id" to "chat", "questions" to listOf(
                mapOf("qid" to "a", "question" to "选择区域", "choices" to listOf("北京", "上海"), "multi_select" to true),
                mapOf("qid" to "b", "question" to "备注")))), "gateway.server_request")
        instrumentation.runOnMainSync { host.bridge(event.name, event.data.fields()) }
        val review = posted("选择区域")
        assertEquals(listOf("查看问题"), review.actions.map { it.title.toString() })
        val answers = mapOf("a" to "[\"上海\",\"北京\"]", "b" to "仅工作日")
        var delivered = false
        var duplicate = true
        instrumentation.runOnMainSync {
            val args = host.promptEvent("chat")["prompt"].fields() + mapOf("answer" to answers["a"], "answers" to answers)
            host.answer(args) { delivered = it }
            host.answer(args) { duplicate = it }
        }
        assertTrue(delivered)
        assertFalse(duplicate)
        val response = checkNotNull(calls.poll())
        assertEquals("gateway.respond", response.first)
        assertEquals(answers, response.second["result"].fields()["answers"])
        assertTrue(calls.isEmpty())
    }

    fun testPhoneStateAndReplayDoNotLeakAnotherSession() {
        val coordinator = HermesCoordinator()
        coordinator.bridge("gateway.event", mapOf("type" to "message.start", "session_id" to "chat", "execution_generation" to 7))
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
            emit("message.start", 1, mapOf("turn_id" to "stream-id"))
            emit("tool.start", 2, mapOf("name" to "phone_apps", "tool_id" to "query"))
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
        repeat(512) { index ->
            try {
                val text = listOf("", "𠮷🍀", "\u0000\n", "A".repeat(6000), "العربية", "反问？", "e\u0301").random(rng)
                val (type, payload) = when (rng.nextInt(6)) {
                    0 -> "message.delta" to mapOf("text" to text)
                    1 -> "approval.request" to mapOf("prompt_id" to "p", "description" to text, "choices" to listOf("deny"), "execution_generation" to index)
                    2 -> "clarify.request" to mapOf("prompt_id" to "q", "question" to text, "execution_generation" to index)
                    3 -> "message.complete" to mapOf("text" to text, "status" to "complete")
                    4 -> "tool.start" to mapOf("name" to "phone_type", "args_text" to "隐藏输入", "tool_id" to "t")
                    else -> "tool.progress" to mapOf("percent" to rng.nextInt(), "name" to "phone_type", "tool_id" to "t")
                }
                coordinator.reset()
                for ((name, body) in listOf("message.start" to emptyMap<String, Any?>(), type to payload)) {
                    val event = frame(mapOf("type" to name, "session_id" to "s", "execution_generation" to index, "payload" to body))
                    coordinator.bridge(event.name, event.data.fields())
                }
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
