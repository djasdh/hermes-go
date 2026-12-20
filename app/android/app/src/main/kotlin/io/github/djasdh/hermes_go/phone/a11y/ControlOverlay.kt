// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.
// 主屏操控由吉祥物承载，后台屏预览与确认卡片独立管理。

package io.github.djasdh.hermes_go.phone.a11y

import io.github.djasdh.hermes_go.i18n.AppStrings
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.phone.background.BackgroundPreview
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.djasdh.hermes_go.phone.ConfirmRequest
import io.github.djasdh.hermes_go.phone.Decision
import io.github.djasdh.hermes_go.phone.HandoffCause
import io.github.djasdh.hermes_go.phone.HandoffResult
import io.github.djasdh.hermes_go.phone.HandoffTakeover
import io.github.djasdh.hermes_go.phone.PhoneControl
import io.github.djasdh.hermes_go.phone.PhoneRegistry
import io.github.djasdh.hermes_go.phone.UserGate
import io.github.djasdh.hermes_go.phone.PhoneTasks
import io.github.djasdh.hermes_go.phone.PhonePromptPresenter
import io.github.djasdh.hermes_go.phone.PhonePromptUi
import io.github.djasdh.hermes_go.phone.PromptChoice
import io.github.djasdh.hermes_go.phone.PromptPresentation
import io.github.djasdh.hermes_go.phone.MainThreadCall
import io.github.djasdh.hermes_go.phone.mascot.MascotControlHooks
import io.github.djasdh.hermes_go.phone.mascot.MascotHost
import io.github.djasdh.hermes_go.phone.mascot.MascotMessage
import io.github.djasdh.hermes_go.phone.mascot.MascotNoticeKind
import io.github.djasdh.hermes_go.phone.mascot.MascotOverlay
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptChoice
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptPriority
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptRequest
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptResponse
import io.github.djasdh.hermes_go.phone.mascot.MascotMood
import io.github.djasdh.hermes_go.phone.mascot.MascotTiming
import io.github.djasdh.hermes_go.phone.mascot.MascotVisibilityPolicy
import io.github.djasdh.hermes_go.hermes.HermesNotifications
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The main-screen [UserGate]: TYPE_ACCESSIBILITY_OVERLAY windows owned by the service
 * (no SYSTEM_ALERT_WINDOW). Blocking calls come from the bridge worker; all views live on
 * the main thread.
 */
internal class ControlOverlay(private val service: AccessibilityService) : UserGate, PhonePromptPresenter {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(WindowManager::class.java)

    private val a11y = service.getSystemService(AccessibilityManager::class.java)

    /** 暂停 is on: the driver refuses actions until 继续. */
    @Volatile var paused = false
        private set

    /** The person is typing into 插话: actions wait so the keyboard isn't fought over. */
    @Volatile private var mascotEditing = false
    val editing get() = mascotEditing

    /** Debug probe only: draw in the dark (true) or light (false) palette whatever the system says. */
    @Volatile var debugDark: Boolean? = null

    /** Debug probe only: let an injected tap reach a guarded button to observe the other checks. */
    @Volatile var debugIgnoreInjectGuard = false

    /** Last guarded-button verdict, for the debug probe. */
    @Volatile var lastGuardVerdict: String? = null
        private set

    // ---- main-thread state ----
    private var statusText: String? = null
    private val statusOwnership = StatusOwnership()
    private var line: StatusLine? = null
    private val steps = StepHistory()
    private var stoppedNote = false
    private var awake: View? = null

    private var screen: OverlayScreen? = null

    private var timedTask: Long? = null
    private var taskStartedAt: Long? = null

    private val icons = HashMap<String, android.graphics.drawable.Drawable?>()
    private val previewOwner = Any()
    private var previewTaskId: Long? = null
    @Volatile private var destroying = false
    private val previewDecoder = OverlayPreviewDecoder { bitmap ->
        val w = screen?.takeIf { previewToScreen && !destroying }
        if (w == null) bitmap?.recycle()
        else w.showFrame(bitmap, if (bitmap == null) s(R.string.overlay_preview_unavailable) else null)
    }
    private var confirmCard: Card? = null
    private var handoffCard: Card? = null
    private var pendingConfirm: Pending<Decision>? = null
    private var pendingHandoff: Pending<HandoffResult>? = null
    @Volatile private var sharedPrompt: PromptPresentation? = null
    private var passThrough = false
    private val captureVisibility = CaptureVisibility()
    private val captureHidden: Boolean get() = captureVisibility.hidden
    /** 操作绑定到当前显示的任务。 */
    private val mascotHooks = object : MascotControlHooks {
        override fun isActive(): Boolean = !destroying && !stoppedNote && statusText != null && !onBackground() && screen == null
        override fun isPaused(): Boolean = paused
        override fun togglePause() = this@ControlOverlay.togglePause()
        override fun stop() = stopDisplayedTask()
        override fun back() = backToApp()
    }

    private val mascotUi: MascotOverlay by lazy {
        MascotOverlay(
            context = service,
            wm = wm,
            area = ::safeArea,
            palette = {
                if (debugDark != null) colors()
                else io.github.djasdh.hermes_go.theme.DynamicColorPlugin.currentOverlay(service) ?: colors()
            },
            onEditing = { mascotEditing = it },
            conversation = { feedSession, lastText ->
                val session = statusOwnership.controls?.takeIf { mascotHooks.isActive() && it.isCurrentDisplay() }
                    ?.let { PhoneControl.peek()?.taskSession(it.taskId) } ?: HermesNotifications.active?.mascotSessionId
                val messages = HermesNotifications.active?.mascotConversation(session)
                    ?.map { MascotMessage(fromUser = it.fromUser, text = it.text) }
                    .orEmpty()
                if (messages.isNotEmpty()) {
                    messages
                } else {
                    listOfNotNull(
                        lastText?.takeIf { feedSession == null || session == null || session == feedSession }
                            ?.let { MascotMessage(fromUser = false, text = it) },
                    )
                }
            },
            composer = {
                val fallback = HermesNotifications.active?.mascotComposer()
                val controls = statusOwnership.controls?.takeIf { mascotHooks.isActive() && it.isCurrentDisplay() }
                if (controls != null) {
                    val session = PhoneControl.peek()?.taskSession(controls.taskId)
                    fun(text: String, done: (Boolean) -> Unit) {
                        if (controls.isCurrentDisplay()) done(controls.interject(text))
                        else if (fallback != null && session == HermesNotifications.active?.mascotSessionId) fallback(text, done)
                        else done(false)
                    }
                } else fallback
            },
            onPromptReleased = { HermesNotifications.active?.republishMascot() },
        )
    }

    /** 供 PhoneControl 与 HermesNotifications 使用的吉祥物宿主；所有窗口操作回到主线程。 */
    private val mascotHost = object : MascotHost {
        override fun setHostVisible(visible: Boolean) {
            if (destroying) return
            mascotUi.setHostVisible(visible)
            renderStatus()
        }

        override fun setAutoVisible(on: Boolean) {
            onMain(1_000) { if (!destroying) mascotUi.setAutoVisible(on) }
        }

        override fun show(mood: MascotMood?, text: String?, sessionId: String?): Boolean =
            onMain(1_500) { !destroying && mascotUi.show(mood, text, sessionId) } ?: false

        override fun hide(): Boolean = onMain(1_500) { !destroying && mascotUi.hide() } ?: false

        override fun updateLive(text: String, kind: MascotNoticeKind, mood: MascotMood?, sessionId: String?): Boolean =
            onMain(1_500) { !destroying && mascotUi.updateLive(text, kind, mood, sessionId) } ?: false

        override fun collapse(): Boolean = onMain(1_500) { !destroying && mascotUi.collapse() } ?: false

        override fun status(): Map<String, Any?> =
            onMain(1_000) {
                if (destroying) mapOf("available" to false, "visible" to false)
                else mascotUi.snapshot().toMap() + ("available" to true)
            } ?: mapOf("available" to false, "visible" to false)

        override fun publishFeed(sessionId: String, text: String, kind: MascotNoticeKind): Boolean =
            onMain(1_000) { !destroying && mascotUi.publishFeed(sessionId, text, kind) } ?: false

        override fun clearSession(sessionId: String?) {
            onMain(1_000) { if (!destroying) mascotUi.clearSession(sessionId) }
        }

        override fun clearFeed(sessionId: String?) {
            onMain(1_000) { if (!destroying) mascotUi.clearFeed(sessionId) }
        }

        override fun presentPrompt(request: MascotPromptRequest, onResponse: (MascotPromptResponse) -> Unit): Boolean =
            onMain(1_500) { !destroying && mascotUi.presentPrompt(request, onResponse) } ?: false

        override fun dismissPrompt(key: String, reason: String) {
            onMain(1_000) { if (!destroying) mascotUi.dismissPrompt(key, reason) }
        }

        override fun activePromptKey(): String? = onMain(1_000) { if (destroying) null else mascotUi.activePromptKey() }

        override fun setControlHooks(hooks: MascotControlHooks?) {
            onMain(1_000) { if (!destroying) mascotUi.setControlHooks(hooks) }
        }

        override fun refreshTheme() {
            onMain(1_000) { if (!destroying) mascotUi.relayout() }
        }

        override fun setPassThrough(on: Boolean) {
            onMain(1_000) { if (!destroying) mascotUi.setPassThrough(on) }
        }

        override fun setCaptureHidden(hidden: Boolean) {
            onMain(1_000) { if (!destroying) mascotUi.setCaptureHidden(hidden) }
        }

        override fun destroy() {
            onMain(1_000) { mascotUi.destroy() }
        }
    }

    init {
        mascotUi.setHostVisible(MainActivity.chatVisible)
        PhoneRegistry.mascotHost = mascotHost
        main.post { HermesNotifications.active?.republishMascot(resetHost = true) }
    }

    private class Pending<T : Any> {
        private val latch = CountDownLatch(1)
        @Volatile var value: T? = null
            private set

        fun resolve(v: T): Boolean {
            synchronized(this) { if (value != null) return false; value = v }
            latch.countDown()
            return true
        }

        fun await(ms: Long): T? { latch.await(ms, TimeUnit.MILLISECONDS); return value }
    }

    private class Card(val root: FrameLayout, val params: WindowManager.LayoutParams, val tick: Runnable?)

    // ---- UserGate --------------------------------------------------------------------------------

    override fun status(text: String?) = status(text) { update -> update(); true }

    override fun status(text: String?, ifCurrent: (() -> Unit) -> Boolean) {
        main.post {
            // This runnable and close apply on the same queue. Never hold the task lock
            // over WindowManager work or enqueue a second, unguarded status runnable.
            if (!statusOwnership.publish(ifCurrent) { PhoneRegistry.controlListener?.shownControls() }) return@post
            statusText = text
            paused = statusOwnership.controls?.isPaused() == true
            stoppedNote = false
            if (text == null) {
                statusOwnership.clear()
                paused = false
                line = null
                steps.clear()
                removeStatus(animated = true)
            } else {
                val l = StatusLines(AppStrings.get(service, R.string.phone_waived_status), AppStrings.get(service, R.string.phone_acting)).parse(text)
                line = l
                steps.add(l)
                renderStatus()
            }
        }
    }

    override fun clearStatus(ifCurrent: (() -> Unit) -> Unit) {
        main.post {
            // The displayed status can be stale even if this cleanup request lost selection.
            // 确认卡片有独立的票据。
            val stale = statusOwnership.takeStale()
            var accepted = false
            ifCurrent { accepted = true }
            if (stale || accepted) {
                statusOwnership.clear()
                statusText = null
                line = null
                steps.clear()
                stoppedNote = false
                paused = false
                removeStatus(animated = true)
            }
        }
    }

    /** The turn that drove the phone is over: every window goes, pending questions answer STOP. */
    override fun close(ifCurrent: (() -> Unit) -> Unit) {
        val shared = sharedPrompt
        val confirm = pendingConfirm
        val handoff = pendingHandoff
        main.post {
            // A -> stop -> B can invalidate A's cleanup ticket while A's status is
            // still displayed. Retire that status by its own owner, without touching B's cards.
            if (statusOwnership.takeStale()) {
                statusText = null
                line = null
                steps.clear()
                stoppedNote = false
                removeStatus(animated = false)
            }
            var cleanupCurrent = false
            ifCurrent { cleanupCurrent = true }
            if (cleanupCurrent) {
                // A new pre-tool engine prompt can share an inactive task id. Remove only the
                // questions captured by this cleanup, even when the task itself has not started.
                if (sharedPrompt === shared) {
                    shared?.ticket?.stop()
                    if (shared != null) { sharedPrompt = null; dismissConfirm() }
                }
                if (sharedPrompt == null && pendingConfirm === confirm) {
                    confirm?.resolve(Decision.STOP)
                    dismissConfirm()
                }
                if (pendingHandoff === handoff) {
                    handoff?.resolve(HandoffResult.STOP)
                    dismissHandoff()
                }
                statusOwnership.clear()
                statusText = null
                line = null
                steps.clear()
                stoppedNote = false
                paused = false
                removeStatus(animated = true)
            }
        }
    }

    override fun confirm(request: ConfirmRequest): Decision {
        PhoneRegistry.promptGate?.let { return it.confirm(request) }
        if (Looper.myLooper() == Looper.getMainLooper()) { Log.w(TAG, "confirm() on the main thread: denied"); return Decision.DENY }
        val pending = Pending<Decision>()
        val shown = onMain(1_500) { showConfirm(request, pending) } == true
        if (!shown) {
            pending.resolve(Decision.UNAVAILABLE)
            main.post { if (pendingConfirm === pending) dismissConfirm() }
            Log.w(TAG, "confirm overlay could not be shown; falling back to the notification gate")
            return PhoneRegistry.notificationGate?.confirm(request) ?: Decision.DENY
        }
        val decision = try {
            pending.await(request.timeoutMs + 1_500) ?: run { pending.resolve(Decision.TIMEOUT); pending.value!! }
        } catch (_: InterruptedException) {
            // The core's stop interrupts the worker: answer STOP and keep the flag for the caller.
            pending.resolve(Decision.STOP)
            Thread.currentThread().interrupt()
            pending.value!!
        }
        main.post { if (pendingConfirm === pending) dismissConfirm() }
        return decision
    }

    override fun handoff(reason: String, timeoutMs: Long): HandoffResult = handoff(reason, timeoutMs, null)

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?): HandoffResult =
        PhoneRegistry.promptGate?.handoff(reason, timeoutMs, cause) ?: localHandoff(reason, timeoutMs, cause, null)

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?, owner: PhoneTasks.Owner, takeover: HandoffTakeover?): HandoffResult =
        PhoneRegistry.promptGate?.handoff(reason, timeoutMs, cause, owner, takeover) ?: localHandoff(reason, timeoutMs, cause, takeover)

    private fun localHandoff(reason: String, timeoutMs: Long, cause: HandoffCause?, takeover: HandoffTakeover?): HandoffResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return HandoffResult.STOP
        val limit = timeoutMs.coerceIn(5_000, 10 * 60_000)
        val pending = Pending<HandoffResult>()
        val shown = onMain(1_500) { showHandoff(reason, limit, pending, cause, takeover) } == true
        if (!shown) {
            pending.resolve(HandoffResult.STOP)
            main.post { if (pendingHandoff === pending) dismissHandoff() }
            return PhoneRegistry.notificationGate?.handoff(reason, limit, cause) ?: HandoffResult.STOP
        }
        val result = try {
            pending.await(limit + 1_500) ?: run { pending.resolve(HandoffResult.TIMEOUT); pending.value!! }
        } catch (_: InterruptedException) {
            pending.resolve(HandoffResult.STOP)
            Thread.currentThread().interrupt()
            pending.value!!
        }
        main.post { if (pendingHandoff === pending) dismissHandoff() }
        return result
    }

    // ---- hooks for the driver ---------------------------------------------------------------------

    /** Makes every overlay window untouchable (true) so an injected stroke reaches the app below. */
    fun setPassThrough(on: Boolean) {
        // Cleanup must survive a busy main thread or an interrupted gesture worker.
        // Gesture calls are serialized; this stays ahead of the next queued enable.
        if (!on) { main.post { applyPassThrough(false) }; return }
        if (Looper.myLooper() == Looper.getMainLooper()) { applyPassThrough(on); return }
        val changed = onMain(500) { applyPassThrough(on) } == true
        if (changed) SystemClock.sleep(80) // input windows update a frame after the layout
    }

    /** Paired hides for full-display screenshots; captures may overlap. */
    fun hideForCapture(hide: Boolean) { captureHiddenResult(hide, false) }

    /** Null means the UI hide did not finish normally. An empty set is a normal result.
     * The IDs describe only this operation's invisible attached controls, not compositor pixels.
     * The caller must still pair this with hideForCapture(false), including on interruption. */
    internal fun hideForCaptureWithReceipt(): Set<Int>? = captureHiddenResult(true, true)

    private fun captureHiddenResult(hide: Boolean, includeWindowIds: Boolean): Set<Int>? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // The main-thread pet caller schedules its own delay before it shoots.
            applyCaptureHidden(hide)
            return if (includeWindowIds) hiddenWindowIds() else null
        }
        // Both halves run on the main queue in the order they were asked for and are never
        // cancelled: a release can't overtake its own hide, and recovery still runs if the
        // screenshot worker times out or is interrupted.
        val applied = CountDownLatch(1)
        var settle = false
        var windowIds: Set<Int>? = null
        main.post {
            try {
                settle = applyCaptureHidden(hide)
                if (includeWindowIds) windowIds = hiddenWindowIds()
            } catch (e: Exception) { Log.w(TAG, "overlay main-thread call failed", e) }
            finally { applied.countDown() }
        }
        if (!hide || !applied.await(500, TimeUnit.MILLISECONDS)) return null
        if (settle) SystemClock.sleep(120)
        return windowIds
    }

    @Suppress("DEPRECATION")
    private fun hiddenWindowIds(): Set<Int> = buildSet {
        for (root in ownRoots()) {
            val id = runCatching {
                if (!root.isAttachedToWindow || root.visibility == View.VISIBLE) null
                else {
                    val node = root.createAccessibilityNodeInfo()
                    if (node == null) null
                    else try { node.windowId.takeIf { it >= 0 } } finally { node.recycle() }
                }
            }.getOrNull()
            if (id != null) add(id)
        }
    }

    private fun applyCaptureHidden(hide: Boolean): Boolean {
        if (captureVisibility.update(hide)) {
            val v = if (captureHidden) View.INVISIBLE else View.VISIBLE
            confirmCard?.root?.visibility = v
            handoffCard?.root?.visibility = v
            screen?.setHidden(captureHidden)
            mascotUi.setCaptureHidden(captureHidden)
        }
        return (hide || mascotUi.attachedRoots().isNotEmpty()) &&
            (confirmCard != null || handoffCard != null || screen != null || mascotUi.attachedRoots().isNotEmpty())
    }

    /** Screen off, lock, 停止 elsewhere, service going away: answer everything pending with STOP. */
    fun stopAll() {
        val shared = sharedPrompt
        val confirm = pendingConfirm
        val handoff = pendingHandoff
        shared?.ticket?.stop()
        main.post {
            if (sharedPrompt === shared) {
                if (shared != null) { sharedPrompt = null; dismissConfirm() }
            }
            if (sharedPrompt == null && pendingConfirm === confirm) { confirm?.resolve(Decision.STOP); dismissConfirm() }
            if (pendingHandoff === handoff) { handoff?.resolve(HandoffResult.STOP); dismissHandoff() }
            paused = false
            clearPreview()
            if (statusText != null) { stoppedNote = true; renderStatus(); clearStoppedLater() }
        }
    }

    /** "已停止" stays briefly; if the core doesn't clear or replace the status, the control goes. */
    private fun clearStoppedLater() {
        main.postDelayed({ if (stoppedNote) { statusText = null; line = null; steps.clear(); stoppedNote = false; paused = false; removeStatus(animated = true) } }, 4_000)
    }

    /** Debug probe: screen centre of the visible button labelled [label], if any. */
    fun debugButtonCenter(label: String): Pair<Int, Int>? = onMain(1_000) {
        fun find(v: View): View? {
            if ((v is TextView && v.text?.toString() == label) || v.contentDescription?.toString() == label) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        val roots = listOfNotNull(confirmCard?.root, handoffCard?.root,
            screen?.root?.takeIf { it.isShown })
        val center = roots.firstNotNullOfOrNull { find(it) }?.let { v ->
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            (loc[0] + v.width / 2) to (loc[1] + v.height / 2)
        }
        center ?: mascotUi.findTextCenter(label)
    }

    fun onConfigurationChanged() {
        main.post {
            screen?.relayout()
            mascotUi.relayout()
            confirmCard?.let { place(it.root, it.params, top = false) }
            handoffCard?.let { place(it.root, it.params, top = true) }
        }
    }

    fun destroy() {
        destroying = true
        if (PhoneRegistry.mascotHost === mascotHost) PhoneRegistry.mascotHost = null
        sharedPrompt?.ticket?.stop()
        pendingConfirm?.resolve(Decision.STOP)
        pendingHandoff?.resolve(HandoffResult.STOP)
        main.post {
            clearPreview()
            dismissConfirm()
            dismissHandoff()
            removeStatus(animated = false)
            runCatching { mascotUi.destroy() }
        }
    }

    private fun syncPreview() {
        val control = PhoneControl.peek()
        // A minimised window shows no picture: no frames are taken for it.
        val toScreen = screen?.let { it.attached && !it.isMinimized } == true && !captureHidden
        val taskId = if (!destroying && toScreen) control?.liveTask()?.id else null
        if (taskId == previewTaskId && toScreen == previewToScreen) return
        clearPreview()
        if (taskId == null || control == null) return
        previewTaskId = taskId
        previewToScreen = toScreen
        control.preview.addConsumer(previewOwner, taskId, BackgroundPreview.ConsumerKind.OVERLAY) { frame ->
            if (destroying || previewTaskId != taskId) return@addConsumer
            when (frame["state"]) {
                "frame" -> (frame["imageBytes"] as? ByteArray)?.let(previewDecoder::offer)
                else -> {
                    previewDecoder.clear()
                    val label = when (frame["state"]) {
                        "off" -> null
                        "inUse" -> s(R.string.overlay_preview_in_use)
                        "protected" -> s(R.string.overlay_preview_protected)
                        "waiting" -> s(R.string.overlay_preview_waiting)
                        else -> s(R.string.overlay_preview_unavailable)
                    }
                    if (previewToScreen) screen?.showFrame(null, label ?: s(R.string.overlay_preview_waiting))
                }
            }
        }
    }

    private fun clearPreview() {
        PhoneControl.peek()?.preview?.removeConsumer(previewOwner)
        previewDecoder.clear()
        previewTaskId = null
        previewToScreen = false
    }

    private var previewToScreen = false

    private fun onBackground(): Boolean {
        val control = PhoneControl.peek() ?: return false
        val id = control.liveTask()?.id ?: return false
        return control.background.previewTarget(id) != null
    }

    private fun screenMode(): Boolean {
        if (destroying || MainActivity.chatVisible || statusText == null || handoffCard != null) return false
        if (stoppedNote) return screen != null
        return onBackground() && PhoneControl.peek()?.preview?.enabled == true
    }

    /** Shows or takes away the background-screen window as [screenMode] says; true when it came or went. */
    private fun syncScreen(): Boolean {
        val want = screenMode()
        val w = screen
        if (want && w == null) {
            val made = buildScreen()
            if (made.show(s(R.string.overlay_window_title), captureHidden)) {
                screen = made
                if (passThrough) applyTouchable(made.root, made.params, false)
                return true
            }
        } else if (!want && w != null) {
            screen = null
            w.remove(animated = !MainActivity.chatVisible && animationsOn())
            return true
        }
        return false
    }

    private fun buildScreen(): OverlayScreen {
        val strings = OverlayScreen.Strings(
            pause = s(R.string.overlay_pause_description), resume = s(R.string.overlay_resume_description),
            stop = s(R.string.overlay_stop_description), back = s(R.string.overlay_back_description),
            view = s(R.string.overlay_screen_view), separator = s(R.string.overlay_meta_separator),
            minimize = s(R.string.overlay_screen_minimize), restore = s(R.string.overlay_screen_restore),
        )
        return OverlayScreen(service, wm, colors(), strings, ::safeArea, object : OverlayScreen.Actions {
            override fun pause() = togglePause()
            override fun stop() = stopDisplayedTask()
            override fun back() = backToApp()
            override fun minimized(min: Boolean) = syncPreview()
        })
    }

    private fun applyTouchable(root: View, params: WindowManager.LayoutParams, touchable: Boolean) {
        params.flags = if (!touchable) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        update(root, params)
    }

    private fun s(id: Int, vararg args: Any): String = AppStrings.get(service, id, *args)

    /** A confirm (or a shared prompt) is up: the line points at it. */
    private fun waiting() = pendingConfirm != null || sharedPrompt != null

    private fun renderStatus() {
        if (destroying) return
        syncWindows()
        val preview = screen ?: return
        val base = line ?: return
        val look = when {
            stoppedNote -> MarkLook.STOPPED
            waiting() -> MarkLook.WAITING
            paused -> MarkLook.PAUSED
            else -> MarkLook.RUNNING
        }
        val text = when {
            stoppedNote -> s(R.string.overlay_stopped)
            waiting() -> s(R.string.overlay_waiting)
            paused -> s(R.string.overlay_paused_short)
            else -> base.text
        }
        val sep = s(R.string.overlay_meta_separator)
        val control = PhoneControl.peek()
        val live = control?.liveTask()
        val app = live?.app
        if (live != null && live.id != timedTask) { timedTask = live.id; taskStartedAt = now() }
        val stepsDone = steps.count
        val sub = listOfNotNull(app, if (stepsDone > 0) s(R.string.overlay_step, stepsDone) else null).joinToString(sep)
            .ifEmpty { s(R.string.overlay_hermes_working) }
        val icon = app?.let(::iconFor)
        val state = PreviewStatus(
            line = text,
            look = look,
            paused = paused,
            stopped = stoppedNote,
            sub = sub,
            startedAt = if (stoppedNote) null else taskStartedAt,
            icon = icon,
        )
        preview.render(state)
    }

    /**
     * 吉祥物自动出现范围：仅主屏操控（含 Hermes 退到后台）——有显示中的主屏任务状态、
     * 不是后台虚拟屏预览，也不是后台窗口；授权/反问与 Agent 主动召唤由吉祥物组件自行保持。
     */
    private var lastMascotAuto: Boolean? = null
    private var lastMascotPaused: Boolean? = null

    private fun syncMascotAuto() {
        if (destroying) return
        val auto = MascotVisibilityPolicy.autoVisible(
            hasMainControl = !stoppedNote,
            hasStatus = statusText != null,
            backgroundPreview = onBackground(),
            backgroundTask = PhoneControl.peek()?.liveTaskOnBackground() == true,
            backgroundScreenWindow = screen != null,
        )
        if (lastMascotAuto != auto) {
            lastMascotAuto = auto
            lastMascotPaused = null
            mascotUi.setAutoVisible(auto)
            if (!auto) mascotUi.setControlHooks(null)
        }
        if (auto && lastMascotPaused != paused) {
            lastMascotPaused = paused
            mascotUi.setControlHooks(mascotHooks)
        }
    }

    /**
     * The icon of the app labelled [label]: the app Hermes is in now, read off the active window
     * (so no package list is needed), kept by label. Null when the label isn't the active app's.
     */
    private fun iconFor(label: String): android.graphics.drawable.Drawable? {
        if (icons.containsKey(label)) return icons[label]
        // Not found a moment ago (another app was still in front): ask the window again in a while, not on every line.
        iconMiss[label]?.let { if (now() - it < ICON_RETRY_MS) return null }
        iconMiss[label] = now()
        val pm = service.packageManager
        val pkg = runCatching {
            @Suppress("DEPRECATION")
            service.rootInActiveWindow?.let { node -> try { node.packageName?.toString() } finally { node.recycle() } }
        }.getOrNull()?.takeIf { it != service.packageName } ?: return null
        val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return null
        if (pm.getApplicationLabel(info).toString() != label) return null
        val icon = runCatching { pm.getApplicationIcon(info).mutate() }.getOrNull()
        icons[label] = icon
        iconMiss.remove(label)
        return icon
    }

    private val iconMiss = HashMap<String, Long>()

    private fun removeStatus(animated: Boolean) {
        clearPreview()
        screen?.let { screen = null; it.remove(animated && animationsOn()) }
        timedTask = null
        taskStartedAt = null
        syncAwake()
        syncMascotAuto()
    }

    private fun backToApp() {
        if (!stoppedNote && !paused && !onBackground()) togglePause()
        val control = PhoneControl.peek()
        if (control == null || !control.reopen()) {
            val intent = service.packageManager.getLaunchIntentForPackage(service.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { if (intent != null) service.startActivity(intent) } catch (e: Exception) { Log.w(TAG, "back to app: ${e.javaClass.simpleName}") }
        }
    }

    private fun togglePause() {
        if (stoppedNote) return
        val controls = statusOwnership.controls ?: return
        val next = !controls.isPaused()
        if (!controls.setPaused(next)) {
            announce(s(R.string.overlay_control_rejected))
            return
        }
        paused = next
        renderStatus()
        announce(s(if (paused) R.string.overlay_paused_short else R.string.overlay_resume_description))
    }

    /** Stop only the displayed task; its native owner chain cancels its own prompt tickets. */
    private fun stopDisplayedTask() {
        if (stoppedNote) return
        val controls = statusOwnership.controls ?: return
        // l10n:keep agent stop reason
        if (!controls.stop("你停止了手机操控")) {
            announce(s(R.string.overlay_control_rejected))
            return
        }
        paused = false
        stoppedNote = true
        renderStatus()
        clearStoppedLater()
        announce(s(R.string.overlay_stopped))
    }

    private fun announce(text: String) {
        val v = screen?.root ?: mascotUi.attachedRoots().firstOrNull { it.isShown }
        if (a11y.isEnabled) v?.announceForAccessibility(text)
    }

    // ---- confirm --------------------------------------------------------------------------------

    /** Called only by the shared main-thread coordinator; no blocking or implicit fallback. */
    override fun showPrompt(presentation: PromptPresentation): (() -> Unit)? {
        val p = presentation
        if (Looper.myLooper() != Looper.getMainLooper() || !p.live || confirmCard != null || handoffCard != null) return null
        // 授权/反问优先展示在吉祥物卡片内：两条确认路径共用同一输入守卫、计时与回执票据；
        // 有「在主屏接手」动作的交接保留原卡片（特殊按钮流程），吉祥物不可用/忙时也回退原卡片。
        val content = p.ticket.content
        if (content.takeover == null) {
            val key = "phone:${p.nonce}"
            val request = MascotPromptRequest(
                key = key,
                title = PhonePromptUi.title(service, content),
                body = content.text,
                priority = MascotPromptPriority.AUTHORIZATION,
                actions = content.choices.map { choice ->
                    MascotPromptChoice(choice.name, PhonePromptUi.label(service, choice))
                },
                timeoutMs = (p.ticket.remainingMs + 500L).coerceIn(1_000L, MascotTiming.PROMPT_MAX_MS),
                expiresAt = p.ticket.deadline,
            )
            val onResponse: (MascotPromptResponse) -> Unit = { response ->
                if (p.live) {
                    when (response) {
                        is MascotPromptResponse.Action -> {
                            val choice = PromptChoice.entries.firstOrNull { it.name == response.value }
                            if (choice != null) p.choose(choice)
                        }
                        is MascotPromptResponse.Answers -> Unit
                        is MascotPromptResponse.Cancelled -> if (response.reason == "dismissed") p.dismiss()
                    }
                }
            }
            if (mascotUi.presentPrompt(request, onResponse)) {
                if (!p.markShown()) {
                    mascotUi.dismissPrompt(key, "stale")
                    return null
                }
                sharedPrompt = p
                renderStatus()
                return {
                    val wasCurrent = sharedPrompt === p
                    if (wasCurrent) sharedPrompt = null
                    mascotUi.dismissPrompt(key, "settled")
                    if (wasCurrent) {
                        renderStatus()
                    }
                    p.retire()
                }
            }
        }
        val root = FrameLayout(service).apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(PhonePromptUi.card(service, p), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        showWindow(root)
        val layout = params(top = false, keepScreenOn = true)
        place(root, layout, top = false)
        if (!p.live || !add(root, layout)) return null
        if (!p.markShown()) { remove(root); return null }
        sharedPrompt = p
        confirmCard = Card(root, layout, null)
        renderStatus()
        return {
            if (sharedPrompt === p) {
                sharedPrompt = null
                dismissConfirm()
            }
            p.retire()
        }
    }

    private fun showConfirm(request: ConfirmRequest, pending: Pending<Decision>): Boolean {
        if (sharedPrompt != null || pending.value != null) return false
        pendingConfirm?.resolve(Decision.DENY)
        dismissConfirm()
        val c = colors()
        val deadline = SystemClock.uptimeMillis() + request.timeoutMs
        val root = FrameLayout(service).apply { setPadding(dp(6), dp(8), dp(6), dp(6)); clipToPadding = false }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(c, dp(24).toFloat())
            elevation = dp(8).toFloat()
            setPadding(dp(18), dp(16), dp(18), dp(14))
        }
        val head = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
        val app = request.appLabel?.takeIf { it.isNotBlank() }
        head.addView(TextView(service).apply {
            text = if (request.firstInApp && app != null) AppStrings.get(service, R.string.overlay_first_app, app) else AppStrings.get(service, R.string.overlay_action_title)
            textSize = 12f; setTextColor(c.accent); typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val countdown = TextView(service).apply { textSize = 12f; setTextColor(c.muted) }
        head.addView(countdown)
        card.addView(head)
        val body = TextView(service).apply {
            text = request.sentence
            textSize = 16f; setTextColor(c.ink); setLineSpacing(0f, 1.3f)
            setPadding(0, dp(8), 0, dp(4))
        }
        card.addView(ScrollView(service).apply { addView(body); isVerticalScrollBarEnabled = false },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(TextView(service).apply {
            text = AppStrings.get(service, R.string.overlay_timeout_hint)
            textSize = 12f; setTextColor(c.faint); setLineSpacing(0f, 1.2f); setPadding(0, 0, 0, dp(10))
        })

        val armedAt = SystemClock.uptimeMillis() + ARM_MS
        val guarded = mutableListOf<GuardedButton>()
        fun decide(d: Decision) { if (pending.resolve(d)) main.post { if (pendingConfirm === pending) dismissConfirm() } }
        // 允许一次 is the main answer; 本轮允许 (same app and kind, this turn only) stays beside 取消.
        // A visual scope is its own grant: allow visual taps for this task, or only this one step.
        val visual = request.visualScope != null
        val round = !visual && request.allowRound
        val once = request.appPackages.isEmpty()
        val primary = GuardedButton(service, armedAt).apply {
            text = AppStrings.get(service, when {
                visual -> R.string.phone_prompt_allow_visual
                once -> R.string.overlay_allow_once
                else -> R.string.overlay_allow_round
            })
            style(this, c.accent, c.onAccent, c)
            setOnClickListener { decide(when {
                visual -> Decision.ALLOW_VISUAL_FOR_TASK
                once -> Decision.ALLOW_ONCE
                else -> Decision.ALLOW_APP_FOR_TASK
            }) }
        }
        guarded += primary
        card.addView(primary, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply { bottomMargin = dp(8) })
        val decline = textButton(AppStrings.get(service, R.string.overlay_decline), c.ink, c) { decide(Decision.DENY) }
        decline.background = outlined(c)
        if (round && once || visual) {
            val second = GuardedButton(service, armedAt).apply {
                text = AppStrings.get(service, if (round) R.string.overlay_allow_round else R.string.overlay_allow_once)
                style(this, c.accentSoft, c.onAccentSoft, c)
                setOnClickListener { decide(if (round) Decision.ALLOW_APP_FOR_TASK else Decision.ALLOW_ONCE) }
            }
            guarded += second
            val row = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(second, LinearLayout.LayoutParams(0, dp(46), 1f))
            row.addView(decline, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(8) })
            card.addView(row)
        } else {
            card.addView(decline, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))
        }
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))

        guarded.forEach { it.alpha = 0.5f }
        main.postDelayed({ guarded.forEach { it.animate().alpha(1f).setDuration(120).start() } }, ARM_MS)

        val tick = object : Runnable {
            override fun run() {
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) { decide(Decision.TIMEOUT); return }
                countdown.text = AppStrings.plural(service, R.plurals.overlay_seconds, ((left + 999) / 1000).toInt(), (left + 999) / 1000)
                main.postDelayed(this, 1_000)
            }
        }
        showWindow(root)
        val params = params(top = false, keepScreenOn = true)
        place(root, params, top = false)
        if (!add(root, params)) return false
        if (pending.value != null) { remove(root); return false }
        confirmCard = Card(root, params, tick)
        pendingConfirm = pending
        tick.run()
        enter(root)
        renderStatus()
        return true
    }

    private fun dismissConfirm() {
        val card = confirmCard ?: return
        card.tick?.let(main::removeCallbacks)
        remove(card.root)
        confirmCard = null
        pendingConfirm = null
        renderStatus()
    }

    // ---- handoff --------------------------------------------------------------------------------

    private fun showHandoff(reason: String, timeoutMs: Long, pending: Pending<HandoffResult>, cause: HandoffCause?, takeover: HandoffTakeover?): Boolean {
        if (sharedPrompt != null || pending.value != null) return false
        pendingHandoff?.resolve(HandoffResult.STOP)
        dismissHandoff()
        val c = colors()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val root = FrameLayout(service).apply { setPadding(dp(6), dp(4), dp(6), dp(8)); clipToPadding = false }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(c, dp(22).toFloat())
            elevation = dp(8).toFloat()
            setPadding(dp(18), dp(14), dp(14), dp(10))
        }
        val head = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(service).apply {
            text = cause?.let { PhonePromptUi.handoffCause(service, it) } ?: AppStrings.get(service, R.string.overlay_handoff_title)
            textSize = 12f; setTextColor(c.accent); typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val countdown = TextView(service).apply { textSize = 12f; setTextColor(c.muted) }
        head.addView(countdown)
        card.addView(head)
        card.addView(TextView(service).apply {
            text = reason; textSize = 15f; setTextColor(c.ink); maxLines = 4; ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.25f); setPadding(0, dp(6), 0, dp(2))
        })
        // The app stays on the background screen with its progress; the person may bring it over.
        val takeOverTask = PhoneControl.peek()?.takeOverCandidate(takeover)
        val hint = TextView(service).apply {
            text = AppStrings.get(service, if (takeOverTask != null) R.string.overlay_handoff_hint_background else R.string.overlay_handoff_hint)
            textSize = 12f; setTextColor(c.faint); setPadding(0, 0, 0, dp(6))
        }
        card.addView(hint)
        fun finish(r: HandoffResult) { if (pending.resolve(r)) main.post { if (pendingHandoff === pending) dismissHandoff() } }
        val row = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(textButton(AppStrings.get(service, R.string.overlay_stop), c.danger, c) { finish(HandoffResult.STOP) })
        row.addView(View(service), LinearLayout.LayoutParams(0, 1, 1f))
        if (takeOverTask != null) row.addView(takeOverButton(takeOverTask, hint, pending, c))
        val armedAt = SystemClock.uptimeMillis() + ARM_MS
        val go = GuardedButton(service, armedAt).apply {
            text = AppStrings.get(service, R.string.overlay_continue)
            style(this, c.accent, c.onAccent, c)
            setOnClickListener { finish(HandoffResult.CONTINUE) }
        }
        row.addView(go, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        card.addView(row)
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))

        val tick = object : Runnable {
            override fun run() {
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) { finish(HandoffResult.TIMEOUT); return }
                val s = (left + 999) / 1000
                countdown.text = if (s >= 60) AppStrings.get(service, R.string.overlay_time_remaining, "${s / 60}:${"%02d".format(s % 60)}") else AppStrings.plural(service, R.plurals.overlay_seconds_remaining, s.toInt(), s)
                main.postDelayed(this, 1_000)
            }
        }
        showWindow(root)
        val params = params(top = true, keepScreenOn = true)
        place(root, params, top = true)
        if (!add(root, params)) return false
        if (pending.value != null) { remove(root); return false }
        handoffCard = Card(root, params, tick)
        pendingHandoff = pending
        syncWindows()
        tick.run()
        enter(root)
        return true
    }

    /** Moves the handed-off app to the main screen. The card stays: Continue still ends the handoff. */
    private fun takeOverButton(takeover: HandoffTakeover, hint: TextView, pending: Pending<HandoffResult>, c: OverlayPalette): TextView {
        val idle = AppStrings.get(service, R.string.overlay_take_over)
        lateinit var button: TextView
        fun ready() { button.text = idle; button.isEnabled = true; button.alpha = 1f }
        fun answered(reply: Map<String, Any?>?) {
            if (pendingHandoff !== pending) return
            when (reply?.get("state")) {
                "moved" -> {
                    val pkg = (reply?.get("packageName") as? String)?.takeIf { reply?.get("foregroundConfirmed") == true }
                    hint.text = if (pkg == null) AppStrings.get(service, R.string.overlay_took_over_unconfirmed)
                        else AppStrings.get(service, R.string.overlay_took_over, PhoneControl.peek()?.label(pkg) ?: pkg)
                    button.visibility = View.GONE
                }
                // An earlier request is still moving it; let that one finish before offering again.
                "pending" -> main.postDelayed({ if (pendingHandoff === pending && button.visibility == View.VISIBLE) ready() }, 3_000)
                else -> { hint.text = AppStrings.get(service, R.string.overlay_take_over_failed); ready() }
            }
        }
        button = textButton(idle, c.accent, c) {
            val control = PhoneControl.peek()
            if (!button.isEnabled || control == null) return@textButton
            button.isEnabled = false; button.alpha = 0.55f
            button.text = AppStrings.get(service, R.string.overlay_taking_over)
            // The move waits for the task's own lane; keep it off the main thread.
            Thread({
                try { control.takeOverBackgroundTask(takeover.owner.taskId, takeover) { reply -> main.post { answered(reply) } } }
                catch (_: Exception) { main.post { answered(null) } }
            }, "hermes-take-over").apply { isDaemon = true }.start()
        }
        return button
    }

    private fun dismissHandoff() {
        val card = handoffCard ?: return
        card.tick?.let(main::removeCallbacks)
        remove(card.root)
        handoffCard = null
        pendingHandoff = null
        syncWindows()
    }

    // ---- guarded buttons ------------------------------------------------------------------------

    /**
     * A confirm button that only real fingers can press:
     *  - not in its first [ARM_MS] (a tap already in flight when the card appeared);
     *  - not while this service is injecting a gesture (injectGuard);
     *  - not when the touch came through another window on top (tapjacking, FLAG_WINDOW_IS_OBSCURED);
     *  - ACTION_CLICK from an accessibility service only while touch exploration (TalkBack) is on,
     *    and never while this service is acting itself.
     * And the Actuator makes the overlay untouchable for every stroke it injects.
     * Event fields don't decide: on OPPO / realme a real finger arrives with device -1 and flags
     * 0x800, like our own dispatchGesture tap (#608, #296), so guessing from them locked real users
     * out. What the card guards against is the assistant, and every input it sends is ours and marked
     * (PromptInputPolicy has the full rule).
     */
    private inner class GuardedButton(context: Context, private val armedAt: Long) : TextView(context) {
        private var rejected = false

        init { filterTouchesWhenObscured = true; isClickable = true; isFocusable = true; gravity = Gravity.CENTER }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val why = rejectReason(event)
                rejected = why != null
                lastGuardVerdict = "${why ?: "accepted"} flags=0x${Integer.toHexString(event.flags)} device=${event.deviceId} source=0x${Integer.toHexString(event.source)} tool=${event.getToolType(0)}"
                Log.i(TAG, "guarded '$text': $lastGuardVerdict")
            }
            if (rejected) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) isPressed = false
                return true
            }
            return super.dispatchTouchEvent(event)
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if ((action == AccessibilityNodeInfo.ACTION_CLICK || action == AccessibilityNodeInfo.ACTION_LONG_CLICK) &&
                (!a11y.isTouchExplorationEnabled || injectGuard.active() || SystemClock.uptimeMillis() < armedAt)) {
                lastGuardVerdict = "accessibility-action"
                Log.i(TAG, "guarded '$text': refused accessibility click")
                return false
            }
            return super.performAccessibilityAction(action, arguments)
        }

        private fun rejectReason(event: MotionEvent): String? = when {
            SystemClock.uptimeMillis() < armedAt -> "too-early"
            injectGuard.active() && !debugIgnoreInjectGuard -> "injecting"
            event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0 -> "obscured"
            else -> null
        }
    }

    private fun now() = SystemClock.uptimeMillis()

    private fun syncWindows() {
        syncScreen()
        syncPreview()
        syncAwake()
        syncMascotAuto()
    }

    private fun syncAwake() {
        val want = !destroying && !MainActivity.chatVisible && statusText != null && !stoppedNote && !onBackground()
        if (want == (awake != null)) return
        if (!want) {
            awake?.let { remove(it) }
            awake = null
            return
        }
        val v = View(service)
        val lp = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = s(R.string.overlay_window_title)
        }
        if (add(v, lp)) awake = v
    }

    private fun showWindow(root: View) {
        root.alpha = 1f
        root.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
    }

    /** The screen and its bars and cutout, in px. */
    private fun safeArea(): SafeArea {
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.currentWindowMetrics
            val i = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return SafeArea(m.bounds.width(), m.bounds.height(), i.left, i.top, i.right, i.bottom)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = wm.defaultDisplay
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        val res = Resources.getSystem()
        fun dimen(name: String) = res.getIdentifier(name, "dimen", "android").takeIf { it != 0 }?.let(res::getDimensionPixelSize) ?: 0
        val status = dimen("status_bar_height")
        val nav = dimen("navigation_bar_height")
        return when (display.rotation) {
            Surface.ROTATION_90 -> SafeArea(dm.widthPixels, dm.heightPixels, 0, status, nav, 0)
            Surface.ROTATION_270 -> SafeArea(dm.widthPixels, dm.heightPixels, nav, status, 0, 0)
            else -> SafeArea(dm.widthPixels, dm.heightPixels, 0, status, 0, nav)
        }
    }

    // ---- window plumbing ------------------------------------------------------------------------

    private fun params(top: Boolean, keepScreenOn: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (keepScreenOn) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0) or
            (if (passThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = (if (top) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        title = s(R.string.overlay_window_title)
        if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
    }

    /** The confirm and handoff cards: nearly the screen's width, at the top or the bottom. */
    private fun place(root: View, params: WindowManager.LayoutParams, top: Boolean) {
        // Let the window manager lay the window out at the display's real width, then fix the card's
        // own width from what it got. Sizing it from metrics() (WindowManager.getCurrentWindowMetrics)
        // is what made this card 1192 px wide on a 1080 px screen: right after a cold start the
        // service can still hold a configuration from before the display rotated (it reported
        // 2207 × 1080 there), and the window manager's own layout cannot be that stale snapshot.
        params.width = WindowManager.LayoutParams.MATCH_PARENT
        fitCardWidth(root, params, if (top) CardMetrics.HANDOFF_DP else CardMetrics.CONFIRM_DP)
        val (_, insetTop, insetBottom) = metrics()
        params.y = if (top) insetTop + dp(2) else insetBottom + dp(6)
        if (root.isAttachedToWindow) update(root, params)
    }

    /**
     * Shrinks the card window from the display's width to [CardMetrics.windowWidthPx] once the
     * layout knows how wide the display really is, before that frame is drawn. A second
     * configuration change may already have fixed it; then this leaves the width alone.
     */
    private fun fitCardWidth(root: View, params: WindowManager.LayoutParams, capDp: Int) {
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (params.width != WindowManager.LayoutParams.MATCH_PARENT) {
                    root.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
                val displayW = root.width
                if (displayW <= 0) return true
                root.viewTreeObserver.removeOnPreDrawListener(this)
                params.width = CardMetrics.windowWidthPx(displayW, service.resources.displayMetrics.density, capDp)
                // This update also schedules the next traversal: the false below cancels the draw,
                // and without a fresh pass a hidden (screenshot) window would stay unsized.
                update(root, params)
                return false // nothing to see at the display's width: draw once it is the card's
            }
        })
    }

    private fun applyPassThrough(on: Boolean): Boolean {
        if (passThrough == on) return false
        passThrough = on
        var any = false
        for ((root, params) in windows()) {
            params.flags = if (on) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            update(root, params)
            any = true
        }
        // 吉祥物全部窗口同样在注入手势期间不可触摸（含授权/反问卡片与输入框）。
        mascotUi.setPassThrough(on)
        return any || mascotUi.attachedRoots().isNotEmpty()
    }

    /** The windows whose touchability follows pass-through. */
    private fun windows(): List<Pair<View, WindowManager.LayoutParams>> = listOfNotNull(
        confirmCard?.let { it.root to it.params }, handoffCard?.let { it.root to it.params },
        screen?.let { it.root to it.params },
    )

    private fun ownRoots(): List<View> = windows().map { it.first } +
        mascotUi.attachedRoots()

    /** Main-thread identity check, including invisible roots during a display capture. */
    internal fun ownsWindow(windowId: Int): Boolean = windowId >= 0 && ownRoots().any { root ->
        if (!root.isAttachedToWindow) return@any false
        val node = root.createAccessibilityNodeInfo() ?: return@any false
        try { node.windowId == windowId } finally { node.recycle() }
    }

    private fun add(view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, params); true
    } catch (e: Exception) { Log.w(TAG, "overlay addView failed", e); false }

    private fun update(view: View, params: WindowManager.LayoutParams) {
        try { if (view.isAttachedToWindow) wm.updateViewLayout(view, params) } catch (e: Exception) { Log.w(TAG, "overlay update failed", e) }
    }

    private fun remove(view: View) {
        try { wm.removeView(view) } catch (_: Exception) {}
    }

    private fun enter(view: View) {
        if (!animationsOn()) return
        view.alpha = 0f
        view.translationY = -dp(6).toFloat()
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        view.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(OverlayMotion.emphasized).start()
    }

    /** Runs [block] on the main thread and waits for it; null on timeout. */
    private fun <T> onMain(timeoutMs: Long, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val call = MainThreadCall { try { block() } catch (e: Exception) { Log.w(TAG, "overlay main-thread call failed", e); null } }
        main.post { call.run() }
        return call.await(timeoutMs)
    }

    private fun metrics(): Triple<Int, Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.currentWindowMetrics
            val insets = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return Triple(m.bounds.width(), insets.top, insets.bottom)
        }
        val res = Resources.getSystem()
        fun dimen(name: String) = res.getIdentifier(name, "dimen", "android").takeIf { it != 0 }?.let(res::getDimensionPixelSize) ?: 0
        @Suppress("DEPRECATION")
        val width = wm.defaultDisplay.width
        return Triple(width, dimen("status_bar_height"), dimen("navigation_bar_height"))
    }

    // ---- look -----------------------------------------------------------------------------------

    private fun isDark() = debugDark
        ?: (service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    private fun colors() = if (isDark()) OverlayPalette.DARK else OverlayPalette.LIGHT

    /** The confirm and handoff cards' surface: the control's, as a drawable. */
    private fun surface(c: OverlayPalette, radius: Float) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(c.surfaceTop, c.surfaceBottom)).apply {
        cornerRadius = radius
        setStroke(1, c.hairline)
    }

    private fun outlined(c: OverlayPalette) = RippleDrawable(ColorStateList.valueOf(c.ripple), GradientDrawable().apply {
        cornerRadius = dp(14).toFloat(); setStroke(dp(1), c.outline); setColor(Color.TRANSPARENT)
    }, null)

    private fun style(button: TextView, fill: Int, ink: Int, c: OverlayPalette) {
        button.textSize = 15f
        button.setTextColor(ink)
        button.typeface = Typeface.DEFAULT_BOLD
        button.setPadding(dp(18), 0, dp(18), 0)
        button.background = RippleDrawable(ColorStateList.valueOf(c.ripple), GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(fill) }, null)
    }

    private fun textButton(label: String, ink: Int, c: OverlayPalette, action: () -> Unit) = TextView(service).apply {
        text = label
        textSize = 14f
        setTextColor(ink)
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        minimumWidth = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        background = RippleDrawable(ColorStateList.valueOf(c.ripple), null, GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.WHITE) })
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun animationsOn() = OverlayMotion.on()

    private fun dp(v: Int) = service.dp(v)

    companion object {
        private const val TAG = "HermesA11y"
        private const val ARM_MS = 600L

        /** An app icon not found in the active window is looked for again after this long. */
        private const val ICON_RETRY_MS = 3_000L
    }
}
