package io.github.djasdh.hermes_go.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.test.InstrumentationTestCase
import io.github.djasdh.hermes_go.R
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 真实麦克风前台服务验收：
 * - 有 RECORD_AUDIO 时启动 foregroundServiceType=microphone 的服务并显示带挂断动作的常驻通知；
 * - 通知挂断后撤回通知并结束服务；
 * - 启动尚未完成就 stop 的竞态不会遗留通知或收音服务。
 */
@Suppress("DEPRECATION")
class HermesLiveAudioDeviceTest : InstrumentationTestCase() {
    private val app get() = instrumentation.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    private fun shell(command: String) {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        SystemClock.sleep(300)
    }

    private fun ensureRecordAudio() {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            shell("pm grant ${app.packageName} ${Manifest.permission.RECORD_AUDIO}")
        }
        assertEquals(
            "RECORD_AUDIO 运行时权限必须可用",
            PackageManager.PERMISSION_GRANTED,
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO),
        )
    }

    private fun startService(sessionId: String, callId: String): Pair<AtomicReference<Throwable?>, CountDownLatch> {
        val error = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync {
            HermesLiveAudioService.start(app, sessionId, "default", callId) { failure ->
                error.set(failure)
                done.countDown()
            }
        }
        return error to done
    }

    private fun waitUntil(message: String, timeoutMs: Long = 4_000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        assertTrue(message, condition())
    }

    fun testMicForegroundStartAndNotificationHangupCleanup() {
        ensureRecordAudio()
        val session = "live-test-${System.nanoTime()}"
        val (error, done) = startService(session, "call-live")
        assertTrue("前台服务启动回调超时", done.await(5, TimeUnit.SECONDS))
        assertNull("前台服务应成功启动：${error.get()}", error.get())
        instrumentation.runOnMainSync {
            assertFalse("已过期的通话不能开启共享", HermesLiveAudioService.screenSharing("old-call", true))
        }

        var posted: Notification? = null
        waitUntil("未找到 Live 麦克风前台服务通知") {
            posted = manager.activeNotifications.firstOrNull { it.id == HermesLiveAudioService.NOTIFICATION_ID }?.notification
            posted != null
        }
        val notification = checkNotNull(posted)
        assertEquals("hermes_live_voice", notification.channelId)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(app.getString(R.string.live_audio_notification_title),
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals(app.getString(R.string.live_audio_notification_text),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(1, notification.actions.size)
        val hangUp = notification.actions.single()
        assertEquals(app.getString(R.string.live_audio_hangup), hangUp.title.toString())

        // 点击通知栏「挂断」：结束通话请求后移除通知并停掉前台服务。
        hangUp.actionIntent.send()
        waitUntil("挂断后 Live 前台通知仍存在") {
            manager.activeNotifications.none { it.id == HermesLiveAudioService.NOTIFICATION_ID }
        }
    }

    fun testStopThenImmediateRestartKeepsNewCallService() {
        ensureRecordAudio()
        val first = startService("live-restart-a-${System.nanoTime()}", "call-a")
        instrumentation.runOnMainSync { HermesLiveAudioService.stop(app) }
        val second = startService("live-restart-b-${System.nanoTime()}", "call-b")
        assertTrue("新通话启动回调超时", second.second.await(5, TimeUnit.SECONDS))
        assertNull("stop 后立即重启新通话应成功：${second.first.get()}", second.first.get())
        waitUntil("新通话未显示 Live 前台通知") {
            manager.activeNotifications.any { it.id == HermesLiveAudioService.NOTIFICATION_ID }
        }
        // 清理第一个已取消的回调（若先成功则 stop 已处理），再挂断/停止第二通。
        first.second.await(2, TimeUnit.SECONDS)
        instrumentation.runOnMainSync { HermesLiveAudioService.stop(app) }
        waitUntil("停止新通话后通知仍存在") {
            manager.activeNotifications.none { it.id == HermesLiveAudioService.NOTIFICATION_ID }
        }
    }

    fun testStopBeforePendingStartCompletesLeavesNoNotification() {
        ensureRecordAudio()
        val session = "live-race-${System.nanoTime()}"
        val (error, done) = startService(session, "call-race")
        instrumentation.runOnMainSync { HermesLiveAudioService.stop(app) }
        assertTrue("停止竞态回调超时", done.await(5, TimeUnit.SECONDS))
        // 被 stop 取消（或已成功启动后立即停止）都必须不留通知/收音服务。
        if (error.get() == null) {
            waitUntil("竞态 stop 后 Live 前台通知仍存在") {
                manager.activeNotifications.none { it.id == HermesLiveAudioService.NOTIFICATION_ID }
            }
        } else {
            assertTrue(
                "竞态停止应返回取消失败",
                error.get() is CancellationException,
            )
            assertTrue(
                "取消启动后不应出现通知",
                manager.activeNotifications.none { it.id == HermesLiveAudioService.NOTIFICATION_ID },
            )
        }
    }

    fun testMissingRecordAudioPermissionFailsWithoutStartingForeground() {
        val denying = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun checkSelfPermission(permission: String): Int =
                if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_DENIED
                else super.checkSelfPermission(permission)
        }
        val error = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync {
            HermesLiveAudioService.start(denying, "live-denied", "default", "call-denied") { failure ->
                error.set(failure)
                done.countDown()
            }
        }
        assertTrue("未授权启动应立刻返回失败", done.await(2, TimeUnit.SECONDS))
        assertTrue("未授权必须返回 SecurityException：${error.get()}", error.get() is SecurityException)
        assertTrue(
            "未授权不得留下前台通知",
            manager.activeNotifications.none { it.id == HermesLiveAudioService.NOTIFICATION_ID },
        )
    }
}
