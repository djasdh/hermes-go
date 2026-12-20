package io.github.djasdh.hermes_go.phone.mascot

import android.os.SystemClock
import android.test.InstrumentationTestCase
import io.github.djasdh.hermes_go.hermes.HermesNotifications
import io.github.djasdh.hermes_go.phone.PhoneControl
import io.github.djasdh.hermes_go.phone.PhoneRegistry

/**
 * 真实手机桥接 run 收尾（PhoneControl.endRun）与吉祥物气泡/可见性组合回归：
 * 收尾只撤回该 run 的工具反问，不能清掉最后结果或隐藏自动唤起的小球。
 */
@Suppress("DEPRECATION")
class MascotTaskEndDeviceTest : InstrumentationTestCase() {
    private class RecordingHost : MascotHost {
        val state = MascotState()
        val calls = mutableListOf<String>()
        var now = 1_000L

        override fun setAutoVisible(on: Boolean) {
            calls += "auto:$on"
            state.setAutoVisible(on)
        }

        override fun show(mood: MascotMood?, text: String?, sessionId: String?): Boolean {
            calls += "show"
            state.showManual()
            if (text != null) state.feed.update(text, MascotNoticeKind.REPLY, now, sessionId = sessionId)
            return true
        }

        override fun hide(): Boolean {
            calls += "hide"
            return state.hideManual()
        }

        override fun updateLive(text: String, kind: MascotNoticeKind, mood: MascotMood?, sessionId: String?): Boolean {
            calls += "updateLive"
            state.showManual()
            state.feed.update(text, kind, now, sessionId = sessionId)
            return true
        }

        override fun collapse(): Boolean {
            calls += "collapse"
            return state.collapse()
        }

        override fun status(): Map<String, Any?> = state.visibility.let {
            mapOf("visible" to state.avatarVisible(), "auto" to it.autoVisible)
        }

        override fun publishFeed(sessionId: String, text: String, kind: MascotNoticeKind): Boolean {
            calls += "publishFeed"
            return state.feed.update(text, kind, now, sessionId = sessionId)
        }

        override fun clearSession(sessionId: String?) {
            calls += "clearSession"
            state.clearSession(sessionId)
        }

        override fun clearFeed(sessionId: String?) {
            calls += "clearFeed"
            state.clearFeed(sessionId)
        }

        override fun presentPrompt(request: MascotPromptRequest, onResponse: (MascotPromptResponse) -> Unit) = false
        override fun dismissPrompt(key: String, reason: String) { calls += "dismissPrompt:$key:$reason" }
        override fun activePromptKey(): String? = null
        override fun setControlHooks(hooks: MascotControlHooks?) {}
        override fun setPassThrough(on: Boolean) {}
        override fun setCaptureHidden(hidden: Boolean) {}
        override fun destroy() {}
    }

    fun testPhoneRunEndKeepsAutoBallAndLastResultUntilExpiry() {
        val app = instrumentation.targetContext
        val control = PhoneControl.get(app)
        val previous = PhoneRegistry.mascotHost
        val host = RecordingHost()
        PhoneRegistry.mascotHost = host
        try {
            val session = "mascot-test-${System.nanoTime()}"
            val run = "run-1"
            // 主屏操控任务出现：自动唤起小球；任务中展示进度与最后结果。
            host.setAutoVisible(true)
            host.publishFeed(session, "正在执行工具", MascotNoticeKind.TOOL)
            host.now = 4_000L
            host.publishFeed(session, "最终结果", MascotNoticeKind.REPLY)
            // 操控浮层随任务完成移除。
            host.setAutoVisible(false)
            assertTrue(host.state.avatarVisible())

            // 真实桥接 run 收尾：不能 clearSession/clearFeed，不能隐藏小球。
            assertNull(control.phoneCallHost.endRun(session, run, "completed"))
            assertFalse("endRun 不应清掉吉祥物会话", host.calls.any { it == "clearSession" || it == "clearFeed" })
            assertTrue("任务完成后自动唤起的小球保留", host.state.avatarVisible())
            assertEquals("最终结果", host.state.feed.shown?.text)
            assertEquals(9_000L, host.state.feed.expiresAt)

            // 下一次回复重计时；旧任务迟到的清理不能抹掉新回复。
            host.now = 5_000L
            host.publishFeed(session, "新回复", MascotNoticeKind.REPLY)
            host.now = 6_000L
            val oldCleanup = RecordingHost().also { it.state.feed.update("x", MascotNoticeKind.REPLY, 0, sessionId = "old") }
            oldCleanup.clearSession("old")
            assertNull(control.phoneCallHost.endRun(session, "$run-old", "completed"))
            assertEquals("新回复", host.state.feed.shown?.text)
            assertEquals(10_000L, host.state.feed.expiresAt)
            assertFalse(host.state.expire(9_999))
            assertTrue(host.state.expire(10_000))
            assertNull(host.state.feed.shown)
            assertEquals("新回复", host.state.feed.last?.text)
            assertTrue("气泡到期后小球保留", host.state.avatarVisible())

            // 手动隐藏仍有效。
            assertTrue(host.hide())
            assertFalse(host.state.avatarVisible())
            assertEquals("新回复", host.state.feed.last?.text)
        } finally {
            PhoneRegistry.mascotHost = previous
        }
    }

    fun testNotificationsNoFeedPathDoesNotClearUnrelatedMascotFeed() {
        val app = instrumentation.targetContext
        val previous = PhoneRegistry.mascotHost
        val host = RecordingHost()
        PhoneRegistry.mascotHost = host
        val notifications = HermesNotifications(app) { _, _, done ->
            done(Result.success(mapOf("ok" to true)))
        }
        try {
            instrumentation.runOnMainSync {
                notifications.start()
                notifications.bridge(
                    "connection.state",
                    mapOf("state" to "connected", "epoch" to "epoch-mascot-test"),
                )
                host.setAutoVisible(true)
                host.state.feed.update("手机操控结果", MascotNoticeKind.REPLY, 1_000, sessionId = "phone")
                host.setAutoVisible(false)
                // Hermes 会话当前没有任何可展示 feed：通知无 feed 路径不能清掉别的来源气泡。
                notifications.bridge(
                    "desktop.changed",
                    mapOf(
                        "epoch" to "epoch-mascot-test",
                        "profile" to "default",
                        "session_id" to "chat",
                        "stored_session_id" to null,
                        "version" to 1L,
                        "baseVersion" to 0L,
                        "patch" to mapOf(
                            "busy" to false,
                            "messages" to emptyList<Any?>(),
                            "prompts" to emptyList<Any?>(),
                        ),
                    ),
                )
            }
            SystemClock.sleep(500)
            instrumentation.waitForIdleSync()
            assertTrue("无 feed 路径不应隐藏已保留的小球", host.state.avatarVisible())
            assertEquals("无 feed 路径不应清掉手机操控结果", "手机操控结果", host.state.feed.shown?.text)
            assertEquals(6_000L, host.state.feed.expiresAt)
            assertFalse("无 feed 路径不应调用 clearFeed", host.calls.any { it == "clearFeed" })

            // 真正连接断开仍及时清理会话内容与保留的小球。
            instrumentation.runOnMainSync {
                notifications.bridge("connection.state", mapOf("state" to "disconnected"))
            }
            assertFalse(host.state.avatarVisible())
            assertNull(host.state.feed.shown)
            assertTrue(host.calls.contains("clearSession"))
        } finally {
            instrumentation.runOnMainSync { notifications.close() }
            PhoneRegistry.mascotHost = previous
        }
    }
}
