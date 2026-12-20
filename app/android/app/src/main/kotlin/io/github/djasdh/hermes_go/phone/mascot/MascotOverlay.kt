package io.github.djasdh.hermes_go.phone.mascot

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.i18n.AppStrings
import io.github.djasdh.hermes_go.phone.Json
import io.github.djasdh.hermes_go.phone.PromptInputPolicy
import io.github.djasdh.hermes_go.phone.a11y.Dock
import io.github.djasdh.hermes_go.phone.a11y.EdgeSnap
import io.github.djasdh.hermes_go.phone.a11y.OverlayMotion
import io.github.djasdh.hermes_go.phone.a11y.OverlayPalette
import io.github.djasdh.hermes_go.phone.a11y.SafeArea
import io.github.djasdh.hermes_go.phone.a11y.Side
import io.github.djasdh.hermes_go.phone.a11y.dp
import io.github.djasdh.hermes_go.phone.a11y.dpf
import io.github.djasdh.hermes_go.phone.a11y.injectGuard
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 可组合的通用吉祥物悬浮组件（独立于业务与会话）：
 *
 * - 头像窗口：现有 Hermes 品牌形象（[MascotAvatarView]），TYPE_ACCESSIBILITY_OVERLAY，
 *   可拖动并吸附到左右边缘（[EdgeSnap]），持久化位置；小窗口、不抢焦点、避开系统返回手势。
 * - 气泡/卡片窗口：普通气泡（Live/会话回复/工具进度，最后更新 5 秒后消失，头像保留）或
 *   授权/反问卡片（优先保持到处理/失效，支持按钮、选项、自由输入和多选），以及点击头像打开的
 *   消息输入框（用消息列表回看当前会话并支持 Markdown 渲染；发送到主屏操控插话或当前 Hermes
 *   会话，可收起或隐藏吉祥物）。
 *   「收起」只收起气泡，不收起待处理授权/反问。
 * - 所有授权/反问按钮沿用 [PromptInputPolicy]：刚出现、正在注入手势或被其他窗口遮挡时拒绝点击；
 *   输入态才临时获得焦点并弹出键盘，结束立即恢复不可聚焦。
 * - [setPassThrough] 在原生注入手势期间把窗口设为不可触摸；[setCaptureHidden] 在截屏期间隐藏。
 *
 * 主线程调用；窗口可被宿主接入自身的 pass-through、截图隐藏和销毁流程。
 */
internal class MascotOverlay(
    private val context: Context,
    private val wm: WindowManager,
    private val area: () -> SafeArea,
    private val palette: () -> OverlayPalette,
    private val conversation: (String?, String?) -> List<MascotMessage>,
    private val composer: () -> ((String, (Boolean) -> Unit) -> Unit)?,
    private val onEditing: (Boolean) -> Unit,
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val onPromptReleased: () -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val ime = context.getSystemService(InputMethodManager::class.java)
    private val a11y = context.getSystemService(AccessibilityManager::class.java)
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val size = context.dp(AVATAR_WINDOW_DP)
    private val margin = context.dp(EDGE_DP)
    private val pad = context.dp(SHADOW_PAD_DP)
    private val gap = context.dp(GAP_DP)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val avatar = MascotAvatarView(context)
    private val avatarParams = WindowManager.LayoutParams(
        size, size,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        title = context.getString(R.string.mascot_window_title)
        if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
    }
    private val panelRoot = FrameLayout(context).apply {
        setPadding(pad, pad, pad, pad)
        clipToPadding = false
    }
    private val panelParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        title = context.getString(R.string.mascot_window_title)
        if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
    }

    private var dock: Dock = readDock()
    private var destroyed = false
    private var hostVisible = false
    private val state = MascotState()
    private val visibility get() = state.visibility
    private val feed get() = state.feed
    private var passThrough = false
    private var captureHidden = false
    private var editing = false
    private var avatarAttached = false
    private var panelAttached = false
    private var panelContent: View? = null
    private var activePrompt: PromptPanel? = null
    private var hooks: MascotControlHooks? = null

    private var touching = false
    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var tracker: VelocityTracker? = null
    private var glide: ValueAnimator? = null

    private val expireTick = Runnable {
        if (destroyed) return@Runnable
        feed.expire(clock())
        if (activePrompt == null) {
            refreshBubble()
            syncVisibility()
        }
        scheduleExpiry()
    }

    init {
        avatar.contentDescription = AppStrings.get(context, R.string.mascot_avatar_description)
        avatar.setOnClickListener {
            if (!destroyed && activePrompt == null && !injectGuard.active()) {
                if (panelContent is ComposerCard) collapse() else openComposer()
            }
        }
        // 长按直接隐藏；有待处理授权/反问时 hide() 保留卡片并返回 false。
        avatar.setOnLongClickListener { !injectGuard.active() && hide() }
        avatar.setOnTouchListener { _, event -> onAvatarTouch(event) }
        excludeSystemGestures(avatar)
        panelRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (panelAttached && (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)) {
                panelRoot.post { if (panelAttached && !destroyed) positionPanel() }
            }
        }
        excludeSystemGestures(panelRoot)
    }

    // ---- host API -----------------------------------------------------------------------------

    fun setHostVisible(visible: Boolean) {
        if (destroyed || hostVisible == visible) return
        hostVisible = visible
        if (activePrompt == null) {
            if (visible) clearPanelContent() else refreshBubble()
        }
        syncVisibility()
    }

    fun setAutoVisible(on: Boolean) {
        if (destroyed) return
        val became = state.setAutoVisible(on)
        if (!avatarVisible()) clearPanelContent()
        if (became && activePrompt == null && feed.shown != null) refreshBubble()
        syncVisibility()
    }

    fun show(mood: MascotMood?, text: String?, sessionId: String? = null): Boolean {
        if (destroyed) return false
        visibility.showManual()
        state.mood.set(mood)
        if (text != null) {
            val cleaned = MascotText.clean(text)
            if (cleaned != null) {
                feed.update(cleaned, MascotNoticeKind.REPLY, clock(), sessionId = sessionId)
                scheduleExpiry()
            }
        }
        if (activePrompt == null && feed.shown != null) refreshBubble()
        syncVisibility()
        return true
    }

    fun hide(): Boolean {
        if (destroyed) return false
        if (activePrompt != null) {
            // 授权/反问优先保持到处理或失效：隐藏不去掉正在等待的卡片，但清理显式表情残留。
            state.mood.clear()
            feed.clearShown()
            syncVisibility()
            return false
        }
        state.hideManual()
        clearPanelContent()
        syncVisibility()
        return true
    }

    /**
     * Live 文本：设置气泡内容（新内容覆盖旧内容），并确保吉祥物可见。
     * 最后更新 5 秒后气泡消失，吉祥物保留，点击头像打开输入框。
     */
    fun updateLive(text: String, kind: MascotNoticeKind, mood: MascotMood?, sessionId: String? = null): Boolean {
        if (destroyed) return false
        val cleaned = MascotText.clean(text) ?: return false
        visibility.showManual()
        state.mood.set(mood)
        feed.update(cleaned, kind, clock(), sessionId = sessionId)
        scheduleExpiry()
        if (activePrompt == null) refreshBubble()
        syncVisibility()
        return true
    }

    /** 当前会话的实时更新：不主动弹出隐藏的吉祥物；已有头像可见时立即覆盖气泡内容。 */
    fun publishFeed(sessionId: String, text: String, kind: MascotNoticeKind): Boolean {
        if (destroyed) return false
        val cleaned = MascotText.clean(text) ?: return false
        feed.update(cleaned, kind, clock(), sessionId = sessionId)
        scheduleExpiry()
        if (activePrompt == null && avatarVisible()) refreshBubble()
        syncVisibility()
        return true
    }

    fun clearSession(sessionId: String?) {
        if (destroyed) return
        val feedMatched = state.clearSession(sessionId)
        val active = activePrompt
        val promptMatched = active != null && (sessionId == null || active.request.sessionId == sessionId)
        if (!feedMatched && !promptMatched) return
        // 会话结束/切换时清掉旧任务的显式表情，避免残留到新会话。
        state.mood.clear()
        if (promptMatched) {
            finishPrompt(active, MascotPromptResponse.Cancelled("session-ended"))
        } else {
            if (activePrompt == null) clearPanelContent()
            syncVisibility()
        }
    }

    fun clearFeed(sessionId: String?) {
        if (destroyed) return
        if (!state.clearFeed(sessionId)) return
        if (panelContent is ComposerCard) {
            refreshBubble()
            syncVisibility()
            return
        }
        if (activePrompt == null) {
            clearPanelContent()
            syncVisibility()
        }
    }

    fun collapse(): Boolean {
        if (destroyed || activePrompt != null) return false
        feed.clearShown()
        clearPanelContent()
        syncVisibility()
        return true
    }

    fun recall(): Boolean {
        if (destroyed || activePrompt != null) return false
        if (!feed.recall(clock())) return false
        scheduleExpiry()
        refreshBubble()
        syncVisibility()
        return true
    }

    fun setControlHooks(hooks: MascotControlHooks?) {
        this.hooks = hooks
        (panelContent as? BubbleCardView)?.let { bindControls(it.controls) }
        (panelContent as? ComposerCard)?.let { bindControls(it.controls) }
        if (panelAttached) positionPanel()
    }

    fun setPassThrough(on: Boolean) {
        if (passThrough == on) return
        passThrough = on
        applyTouchability(avatar, avatarParams)
        applyTouchability(panelRoot, panelParams)
    }

    fun setCaptureHidden(hidden: Boolean) {
        if (captureHidden == hidden) return
        captureHidden = hidden
        syncVisibility()
    }

    fun relayout() {
        if (destroyed) return
        // 调色板变化时重建普通气泡；授权卡片与输入框保留当前输入与状态。
        if (activePrompt == null && panelContent is BubbleCardView) {
            panelRoot.removeAllViews()
            panelContent = null
        }
        syncVisibility()
        if (avatarAttached) positionAvatar()
        if (panelAttached) positionPanel()
        if (activePrompt == null) {
            refreshBubble()
            syncVisibility()
        }
    }

    fun snapshot(): MascotStatusSnapshot {
        val shown = feed.shown
        val effectiveMood = state.mood.effective(activePrompt != null, shown?.kind)
        return MascotStatusSnapshot(
            visible = avatarVisible(),
            collapsed = !avatarVisible() || panelContent == null,
            autoVisible = visibility.autoVisible,
            manualVisible = visibility.manualVisible,
            bubbleVisible = activePrompt == null && panelContent is BubbleCardView && panelVisible(),
            noticeText = shown?.text,
            noticeKind = shown?.kind,
            promptKey = activePrompt?.request?.key,
            promptTitle = activePrompt?.request?.title,
            mood = effectiveMood,
            controlActive = hooks?.isActive() == true,
            paused = hooks?.isPaused() == true,
            lastNoticeText = feed.last?.text,
        )
    }

    fun presentPrompt(request: MascotPromptRequest, onResponse: (MascotPromptResponse) -> Unit): Boolean {
        if (destroyed) return false
        val existing = activePrompt
        if (existing != null) {
            // 同一请求重复发布保持现有输入；其他请求（不论优先级）交给调用方降级，绝不顶掉未处理请求。
            return existing.request.key == request.key
        }
        val panel = PromptPanel(request, onResponse)
        activePrompt = panel
        // 授权/反问强制显示头像与卡片（无需改动手动显示标记；结束后按原状态收回）。
        setPanelContent(panel.root)
        syncVisibility()
        if (!panelAttached) {
            activePrompt = null
            panelContent = null
            panelRoot.removeAllViews()
            syncVisibility()
            return false
        }
        panel.start()
        return true
    }

    fun dismissPrompt(key: String, reason: String = "cancelled") {
        val panel = activePrompt ?: return
        if (panel.request.key != key) return
        finishPrompt(panel, MascotPromptResponse.Cancelled(reason))
    }

    fun activePromptKey(): String? = activePrompt?.request?.key

    /** 已挂载窗口根（供宿主纳入截图隐藏与窗口归属探测）。 */
    fun attachedRoots(): List<View> = listOfNotNull(
        avatar.takeIf { avatarAttached },
        panelRoot.takeIf { panelAttached },
    )

    /** 调试/设备探针：按标签查找当前气泡/卡片/输入框中可见的按钮或输入框。 */
    fun findTextCenter(label: String): Pair<Int, Int>? {
        if (!panelAttached || panelRoot.visibility != View.VISIBLE) return null
        fun find(v: View): View? {
            if (v.visibility != View.VISIBLE) return null
            if (v is TextView && (v.text?.toString() == label || v.contentDescription?.toString() == label)) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        val view = find(panelRoot) ?: return null
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return (location[0] + view.width / 2) to (location[1] + view.height / 2)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        main.removeCallbacks(expireTick)
        activePrompt?.let { panel ->
            main.removeCallbacks(panel.tick)
            panel.finished = true
            val callback = panel.callback
            activePrompt = null
            runCatching { callback(MascotPromptResponse.Cancelled("destroyed")) }
        }
        closeIme()
        cancelGlide()
        endDrag()
        feed.reset()
        panelContent = null
        panelRoot.removeAllViews()
        if (avatarAttached) {
            runCatching { wm.removeView(avatar) }
            avatarAttached = false
        }
        if (panelAttached) {
            runCatching { wm.removeView(panelRoot) }
            panelAttached = false
        }
    }

    // ---- panel / bubble -----------------------------------------------------------------------

    private fun avatarVisible(): Boolean = visibility.avatarVisible(activePrompt != null, hostVisible)

    private fun panelVisible(): Boolean = panelAttached && panelRoot.visibility == View.VISIBLE

    private fun scheduleExpiry() {
        main.removeCallbacks(expireTick)
        val at = feed.expiresAt ?: return
        main.postDelayed(expireTick, (at - clock()).coerceAtLeast(1L))
    }

    private fun setPanelContent(view: View) {
        panelContent?.let { old -> if (old !== view) closeImeIfOwned(old) }
        panelRoot.removeAllViews()
        panelContent = view
        panelRoot.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (panelAttached) positionPanel()
    }

    private fun clearPanelContent() {
        if (activePrompt != null) return
        closeIme()
        panelContent = null
        panelRoot.removeAllViews()
        if (panelAttached) panelRoot.visibility = View.GONE
    }

    private fun refreshBubble() {
        if (activePrompt != null) return
        if (panelContent is ComposerCard) {
            (panelContent as ComposerCard).refreshMessages()
            return
        }
        val shown = feed.shown
        if (shown == null || !avatarVisible()) {
            clearPanelContent()
            return
        }
        val current = panelContent
        if (current is BubbleCardView) {
            current.bind(shown)
            if (panelAttached) positionPanel()
        } else {
            setPanelContent(BubbleCardView(shown))
        }
    }

    private fun syncVisibility() {
        if (destroyed) return
        val showAvatar = avatarVisible()
        val showPanel = panelContent != null && (activePrompt != null || showAvatar)
        if (showAvatar) {
            if (!avatarAttached) attachAvatar()
            if (avatarAttached) {
                avatar.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
                applyTouchability(avatar, avatarParams)
            }
        } else if (avatarAttached) {
            avatar.visibility = View.GONE
        }
        if (showPanel) {
            if (!panelAttached) attachPanel()
            if (panelAttached) {
                positionPanel()
                panelRoot.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
                applyTouchability(panelRoot, panelParams)
            }
        } else if (panelAttached) {
            panelRoot.visibility = View.GONE
        }
        val shown = feed.shown
        val promptActive = activePrompt != null
        avatar.mood = state.mood.effective(promptActive, shown?.kind)
        avatar.speaking = state.mood.speaking(promptActive, shown?.kind)
    }

    private fun attachAvatar(): Boolean {
        if (avatarAttached) return true
        val p = EdgeSnap.position(dock, size, size, area(), margin)
        avatarParams.x = p.x
        avatarParams.y = p.y
        avatarParams.flags = baseAvatarFlags() or
            (if (passThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        return try {
            wm.addView(avatar, avatarParams)
            avatarAttached = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "mascot avatar addView failed", e)
            false
        }
    }

    private fun attachPanel(): Boolean {
        if (panelAttached) return false
        positionPanel()
        panelParams.width = panelRoot.measuredWidth.coerceAtLeast(context.dp(120))
        panelParams.height = panelRoot.measuredHeight.coerceAtLeast(1)
        panelParams.flags = basePanelFlags() or
            (if (editing) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) or
            (if (passThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        return try {
            wm.addView(panelRoot, panelParams)
            panelAttached = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "mascot panel addView failed", e)
            false
        }
    }

    private fun baseAvatarFlags(): Int = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun basePanelFlags(): Int = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun applyTouchability(view: View, params: WindowManager.LayoutParams) {
        val next = if (passThrough) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        if (next != params.flags) {
            params.flags = next
            update(view, params)
        }
    }

    private fun positionAvatar() {
        val p = EdgeSnap.position(dock, size, size, area(), margin)
        avatarParams.x = p.x
        avatarParams.y = p.y
        update(avatar, avatarParams)
    }

    /** 把气泡/卡片贴在头像旁并夹在安全区内；输入态贴到屏幕上方，避免被软键盘遮挡。 */
    private fun positionPanel() {
        val a = area()
        val maxW = minOf(context.dp(PANEL_MAX_W_DP), (a.screenW - a.left - a.right - 2 * margin).coerceAtLeast(context.dp(160)))
        val maxH = (a.screenH - a.top - a.bottom - 2 * margin).coerceAtLeast(context.dp(120))
        panelRoot.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
        )
        val w = panelRoot.measuredWidth.coerceAtLeast(context.dp(140))
        val h = panelRoot.measuredHeight.coerceAtLeast(1)
        val minX = a.left + margin
        val maxX = (a.screenW - a.right - margin - w).coerceAtLeast(minX)
        val minY = a.top + margin
        val maxY = (a.screenH - a.bottom - margin - h).coerceAtLeast(minY)
        val (x, y) = if (editing) {
            ((a.screenW - w) / 2).coerceIn(minX, maxX) to minY
        } else {
            val avatarX = avatarParams.x
            val avatarY = avatarParams.y
            val naturalX = if (dock.side == Side.LEFT) avatarX + size - context.dp(12) else avatarX - w + context.dp(12)
            val px = naturalX.coerceIn(minX, maxX)
            val above = avatarY - gap - h
            val below = avatarY + size + gap
            val py = when {
                above >= minY -> above
                below <= maxY -> below
                // 两边都放不下时贴屏幕上方或下方，不盖住头像中心。
                avatarY > a.screenH / 2 -> maxY
                else -> minY
            }
            px to py.coerceIn(minY, maxY)
        }
        panelParams.width = w
        panelParams.height = h
        panelParams.x = x
        panelParams.y = y
        update(panelRoot, panelParams)
    }

    private fun update(view: View, params: WindowManager.LayoutParams) {
        try {
            if (view.isAttachedToWindow) wm.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "mascot update failed", e)
        }
    }

    private fun excludeSystemGestures(view: View) {
        if (Build.VERSION.SDK_INT < 29) return
        // 贴近屏幕边缘时不让拖动/停留被系统返回手势抢走。
        view.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(l, t, r, b))
        }
    }

    // ---- avatar touch / dock ------------------------------------------------------------------

    private fun onAvatarTouch(e: MotionEvent): Boolean {
        if (destroyed) return false
        if (e.actionMasked != MotionEvent.ACTION_DOWN && !touching) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (injectGuard.active()) return true
                cancelGlide()
                touching = true
                dragging = false
                downRawX = e.rawX
                downRawY = e.rawY
                startX = avatarParams.x
                startY = avatarParams.y
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { track(it, e) }
                avatar.isPressed = true
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.let { track(it, e) }
                val dx = e.rawX - downRawX
                val dy = e.rawY - downRawY
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    avatar.isPressed = false
                }
                if (dragging) {
                    val p = EdgeSnap.clampDrag(startX + dx.roundToInt(), startY + dy.roundToInt(), size, size, area())
                    avatarParams.x = p.x
                    avatarParams.y = p.y
                    update(avatar, avatarParams)
                    if (panelAttached) positionPanel()
                }
            }
            MotionEvent.ACTION_UP -> {
                tracker?.let { track(it, e) }
                avatar.isPressed = false
                val wasDragging = dragging
                if (wasDragging) {
                    val vx = tracker?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                    dock = EdgeSnap.dockFor(avatarParams.x, avatarParams.y, size, size, area(), margin, vx)
                    saveDock(dock)
                    glideToDock()
                } else if (e.eventTime - e.downTime >= ViewConfiguration.getLongPressTimeout()) {
                    avatar.performLongClick()
                } else {
                    avatar.performClick()
                }
                touching = false
                dragging = false
                endDrag()
                if (wasDragging && panelAttached) positionPanel()
            }
            MotionEvent.ACTION_CANCEL -> {
                avatar.isPressed = false
                if (dragging) {
                    dock = EdgeSnap.dockFor(avatarParams.x, avatarParams.y, size, size, area(), margin, 0f)
                    saveDock(dock)
                    glideToDock()
                }
                touching = false
                dragging = false
                endDrag()
            }
        }
        return true
    }

    private fun glideToDock() {
        val target = EdgeSnap.position(dock, size, size, area(), margin)
        cancelGlide()
        if (!OverlayMotion.on() || (target.x == avatarParams.x && target.y == avatarParams.y)) {
            avatarParams.x = target.x
            avatarParams.y = target.y
            update(avatar, avatarParams)
            if (panelAttached) positionPanel()
            return
        }
        val fromX = avatarParams.x
        val fromY = avatarParams.y
        glide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = GLIDE_MS
            interpolator = OverlayMotion.glide
            addUpdateListener {
                val f = it.animatedValue as Float
                avatarParams.x = (fromX + (target.x - fromX) * f).roundToInt()
                avatarParams.y = (fromY + (target.y - fromY) * f).roundToInt()
                update(avatar, avatarParams)
                if (panelAttached) positionPanel()
            }
            start()
        }
    }

    private fun cancelGlide() {
        glide?.cancel()
        glide = null
    }

    private fun track(t: VelocityTracker, e: MotionEvent) {
        val copy = MotionEvent.obtain(e)
        copy.setLocation(e.rawX, e.rawY)
        t.addMovement(copy)
        copy.recycle()
    }

    private fun endDrag() {
        tracker?.recycle()
        tracker = null
    }

    private fun readDock(): Dock {
        val side = if (prefs.getString(K_SIDE, null) == "left") Side.LEFT else Side.RIGHT
        return Dock(side, prefs.getFloat(K_Y, DEFAULT_Y).coerceIn(0f, 1f))
    }

    private fun saveDock(value: Dock) {
        prefs.edit().putString(K_SIDE, if (value.side == Side.LEFT) "left" else "right")
            .putFloat(K_Y, value.yFraction.coerceIn(0f, 1f)).apply()
    }

    // ---- IME ----------------------------------------------------------------------------------

    private fun openIme(input: EditText) {
        if (destroyed) return
        editing = true
        onEditing(true)
        panelParams.flags = panelParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        update(panelRoot, panelParams)
        if (panelAttached) positionPanel()
        input.requestFocus()
        input.post {
            if (editing && input.isFocused && !destroyed) {
                ime.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                if (panelAttached) positionPanel()
            }
        }
    }

    private fun closeImeIfOwned(old: View) {
        if (old is ViewGroup && containsEditText(old)) closeIme()
    }

    private fun containsEditText(view: View): Boolean {
        if (view is EditText) return true
        if (view is ViewGroup) for (i in 0 until view.childCount) if (containsEditText(view.getChildAt(i))) return true
        return false
    }

    private fun closeIme() {
        editing = false
        onEditing(false)
        if (panelAttached && panelContent != null) {
            val focused = panelRoot.findFocus()
            if (focused != null) {
                ime.hideSoftInputFromWindow(focused.windowToken, 0)
                focused.clearFocus()
            }
            panelParams.flags = panelParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            update(panelRoot, panelParams)
        }
    }

    // ---- prompt -------------------------------------------------------------------------------

    private inner class PromptPanel(
        val request: MascotPromptRequest,
        val callback: (MascotPromptResponse) -> Unit,
    ) {
        val deadline = clock() + request.timeoutMs
        val armedAt = SystemClock.elapsedRealtime() + ARM_MS
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            filterTouchesWhenObscured = true
        }
        val singles = HashMap<String, String>()
        val multi = HashMap<String, LinkedHashSet<String>>()
        val inputs = HashMap<String, EditText>()
        val optionButtons = HashMap<String, HashMap<String, TextView>>()
        private var countdown: TextView? = null
        private var errorView: TextView? = null
        private var submit: TextView? = null
        var finished = false
        var started = false
        val live: () -> Boolean = { !finished && !destroyed && activePrompt === this }

        val tick = object : Runnable {
            override fun run() {
                if (finished) return
                val left = deadline - clock()
                if (left <= 0) {
                    finish(MascotPromptResponse.Cancelled("timeout"))
                    return
                }
                countdown?.text = AppStrings.get(context, R.string.mascot_prompt_remaining, ((left + 999) / 1000).toInt())
                main.postDelayed(this, 500)
            }
        }

        init {
            build()
        }

        fun start() {
            if (started || finished) return
            started = true
            tick.run()
        }

        fun finish(response: MascotPromptResponse) {
            if (finished) return
            finished = true
            main.removeCallbacks(tick)
            finishPrompt(this, response)
        }

        private fun build() {
            if (request.title.isNotBlank()) {
                root.addView(TextView(context).apply {
                    text = request.title
                    textSize = 12.5f
                    setTextColor(palette().accent)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            countdown = TextView(context).apply {
                textSize = 11.5f
                setTextColor(palette().faint)
                gravity = Gravity.END
                setPadding(0, context.dp(2), 0, 0)
            }
            root.addView(countdown, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            if (request.body.isNotBlank()) {
                root.addView(TextView(context).apply {
                    text = request.body
                    textSize = 14.5f
                    setTextColor(palette().ink)
                    setLineSpacing(0f, 1.25f)
                    maxLines = 6
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, context.dp(8), 0, context.dp(4))
                })
            }
            if (request.actions.isNotEmpty()) buildActions() else buildQuestions()
            errorView = TextView(context).apply {
                textSize = 12f
                setTextColor(palette().danger)
                visibility = View.GONE
                setPadding(0, context.dp(4), 0, 0)
            }
            root.addView(errorView)
        }

        private fun buildActions() {
            val c = palette()
            var index = 0
            for (action in request.actions) {
                val primary = index == 0 || action.value in PRIMARY_VALUES
                index++
                val button = actionButton(action.label, primary, live, armedAt) { finish(MascotPromptResponse.Action(action.value)) }
                root.addView(button, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, context.dp(44),
                ).apply { topMargin = context.dp(if (index == 1) 10 else 6) })
            }
        }

        private fun buildQuestions() {
            for (question in request.questions) {
                root.addView(TextView(context).apply {
                    text = question.text
                    textSize = 14.5f
                    setTextColor(palette().ink)
                    typeface = Typeface.DEFAULT_BOLD
                    setLineSpacing(0f, 1.22f)
                    setPadding(0, context.dp(8), 0, context.dp(4))
                })
                if (question.choices.isNotEmpty()) {
                    val buttons = HashMap<String, TextView>()
                    optionButtons[question.qid] = buttons
                    for (choice in question.choices) {
                        val button = actionButton(choice.label, false, live, armedAt) {
                            select(question, choice.value)
                        }
                        buttons[choice.value] = button
                        root.addView(button, LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, context.dp(40),
                        ).apply { topMargin = context.dp(4) })
                    }
                }
                if (question.freeForm) {
                    val input = EditText(context).apply {
                        filterTouchesWhenObscured = true
                        hint = AppStrings.get(context, R.string.mascot_input_hint)
                        textSize = 14f
                        setTextColor(palette().ink)
                        setHintTextColor(palette().faint)
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                        filters = arrayOf(InputFilter.LengthFilter(MascotTiming.ANSWER_MAX_CHARS))
                        minLines = 1
                        maxLines = 3
                        setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                        background = fieldBackground()
                        setOnTouchListener { _, event ->
                            if (event.actionMasked == MotionEvent.ACTION_UP && live()) openIme(this)
                            false
                        }
                        setOnFocusChangeListener { _, focused ->
                            if (focused && live()) openIme(this)
                        }
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: Editable?) = updateSubmit()
                        })
                    }
                    inputs[question.qid] = input
                    root.addView(input, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = context.dp(6) })
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(10), 0, 0)
            }
            val skip = actionButton(AppStrings.get(context, R.string.mascot_skip), false, live, armedAt) {
                finish(MascotPromptResponse.Cancelled("dismissed"))
            }
            row.addView(skip, LinearLayout.LayoutParams(0, context.dp(42), 1f).apply { marginEnd = context.dp(8) })
            submit = actionButton(AppStrings.get(context, R.string.mascot_submit), true, live, armedAt) { submitAnswers() }
            row.addView(submit, LinearLayout.LayoutParams(0, context.dp(42), 1.2f))
            root.addView(row)
            updateSubmit()
        }

        private fun select(question: MascotPromptQuestion, value: String) {
            if (finished || !live()) return
            if (question.multiSelect) {
                val selected = multi.getOrPut(question.qid) { LinkedHashSet() }
                if (value in selected) selected.remove(value) else selected.add(value)
            } else {
                singles[question.qid] = value
                inputs[question.qid]?.setText("")
            }
            updateSubmit()
        }

        private fun rawAnswers(): Map<String, String?> {
            val out = LinkedHashMap<String, String?>()
            for (question in request.questions) {
                val text = inputs[question.qid]?.text?.toString()
                val answer = when {
                    question.multiSelect -> {
                        val selected = multi[question.qid].orEmpty()
                        if (selected.isEmpty()) null
                        else Json.write(question.choices.map { it.value }.filter { it in selected })
                    }
                    !text.isNullOrBlank() && question.freeForm -> text
                    else -> singles[question.qid]
                }
                out[question.qid] = answer
            }
            return out
        }

        private fun updateSubmit() {
            val button = submit ?: return
            val ready = request.normalizedAnswers(rawAnswers()) != null
            button.isEnabled = ready
            button.alpha = if (ready) 1f else 0.5f
            // 更新选项高亮。
            val c = palette()
            for (question in request.questions) {
                val buttons = optionButtons[question.qid] ?: continue
                for ((value, view) in buttons) {
                    val selected = if (question.multiSelect) value in multi[question.qid].orEmpty()
                    else singles[question.qid] == value && inputs[question.qid]?.text.isNullOrBlank()
                    styleButton(view, selected, true, c)
                }
            }
        }

        private fun submitAnswers() {
            if (finished || !live() || (submit?.isEnabled != true)) return
            val normalized = request.normalizedAnswers(rawAnswers())
            if (normalized == null) {
                errorView?.apply {
                    text = AppStrings.get(context, R.string.mascot_answer_required)
                    visibility = View.VISIBLE
                }
                return
            }
            finish(MascotPromptResponse.Answers(normalized))
        }
    }

    private fun finishPrompt(panel: PromptPanel, response: MascotPromptResponse) {
        if (activePrompt !== panel) return
        panel.finished = true
        main.removeCallbacks(panel.tick)
        activePrompt = null
        closeIme()
        panelContent = null
        panelRoot.removeAllViews()
        // 授权/反问结束后，若会话气泡仍在 5 秒内则恢复显示，否则只留吉祥物。
        if (feed.shown != null && avatarVisible()) refreshBubble() else clearPanelContent()
        syncVisibility()
        runCatching { panel.callback(response) }
        runCatching { onPromptReleased() }
    }

    // ---- cards / buttons ----------------------------------------------------------------------

    private fun openComposer() {
        val card = ComposerCard(composer())
        setPanelContent(card)
        syncVisibility()
        if (panelAttached) openIme(card.input) else clearPanelContent()
    }

    private inner class ComposerCard(val submit: ((String, (Boolean) -> Unit) -> Unit)?) : LinearLayout(context) {
        private val colors = palette()
        val controls = LinearLayout(context)
        private val listAdapter = object : BaseAdapter() {
            var items: List<MascotMessage> = emptyList()

            override fun getCount(): Int = items.size

            override fun getItem(position: Int): Any = items[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView as? LinearLayout ?: LinearLayout(context).apply {
                    orientation = VERTICAL
                    layoutParams = AbsListView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    setPadding(0, context.dp(2), 0, context.dp(2))
                    val bubble = TextView(context).apply {
                        textSize = 14f
                        setLineSpacing(0f, 1.25f)
                        setTextColor(colors.ink)
                        setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                    }
                    addView(bubble, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                }
                val bubble = row.getChildAt(0) as TextView
                bindMessageRow(row, bubble, items[position])
                return row
            }
        }
        private val history = object : ListView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val safe = area()
                val limit = minOf(context.dp(164), (safe.screenH - safe.top - safe.bottom) / 5)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }.apply {
            divider = null
            dividerHeight = 0
            clipToPadding = false
            setPadding(0, 0, 0, context.dp(10))
            adapter = listAdapter
            isVerticalScrollBarEnabled = false
        }
        val input = object : EditText(context) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && editing && isFocused) ime.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }.apply {
            filterTouchesWhenObscured = true
            hint = AppStrings.get(context, R.string.mascot_message_hint)
            setTextColor(colors.ink)
            setHintTextColor(colors.muted)
            textSize = 15f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(MascotTiming.ANSWER_MAX_CHARS))
            background = fieldBackground()
            setPadding(context.dp(12), 0, context.dp(12), 0)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND) { sendText(); true } else false
            }
        }
        private var pending = false
        private fun live() = !destroyed && panelContent === this && activePrompt == null && !injectGuard.active()

        init {
            orientation = VERTICAL
            filterTouchesWhenObscured = true
            background = cardBackground()
            minimumWidth = context.dp(296)
            val inset = context.dp(12)
            setPadding(inset, inset, inset, inset)
            val initial = currentMessages()
            listAdapter.items = initial
            history.visibility = if (initial.isEmpty()) View.GONE else View.VISIBLE
            addView(history, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            if (initial.isNotEmpty()) {
                history.post { if (listAdapter.count > 0) history.setSelection(listAdapter.count - 1) }
            }
            addView(input, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(46)))
            val row = LinearLayout(context)
            row.setPadding(0, context.dp(10), 0, 0)
            fun button(label: Int, primary: Boolean = false, action: () -> Unit) {
                val view = actionButton(AppStrings.get(context, label), primary, ::live, 0, action)
                row.addView(view, LayoutParams(0, context.dp(40), 1f).apply {
                    if (row.childCount > 0) marginStart = context.dp(6)
                })
            }
            button(R.string.mascot_hide) { hide() }
            button(R.string.mascot_collapse) { collapse() }
            button(R.string.mascot_submit, true) { sendText() }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            bindControls(controls)
        }

        private fun currentMessages(): List<MascotMessage> =
            conversation(feed.sessionId, feed.last?.text).filter { it.text.isNotBlank() }

        fun refreshMessages() {
            val next = currentMessages()
            if (next == listAdapter.items) return
            val follow = history.visibility != View.VISIBLE || !history.canScrollVertically(1)
            listAdapter.items = next
            listAdapter.notifyDataSetChanged()
            history.visibility = if (next.isEmpty()) View.GONE else View.VISIBLE
            if (next.isNotEmpty() && follow) {
                history.post { if (listAdapter.count > 0) history.setSelection(listAdapter.count - 1) }
            }
        }

        private fun bindMessageRow(row: LinearLayout, bubble: TextView, message: MascotMessage) {
            row.gravity = if (message.fromUser) Gravity.END else Gravity.START
            if (message.fromUser) {
                bubble.text = message.text
                bubble.movementMethod = null
                bubble.background = bubbleBackground(colors.accentSoft)
            } else {
                bubble.text = MascotMarkdown.render(message.text, colors, context.resources.displayMetrics.density)
                bubble.movementMethod = LinkMovementMethod.getInstance()
                bubble.highlightColor = Color.TRANSPARENT
                bubble.background = bubbleBackground(colors.tonal)
            }
            bubble.setTextColor(colors.ink)
        }

        private fun bubbleBackground(fill: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(14).toFloat()
            setColor(fill)
        }

        private fun sendText() {
            val text = input.text.toString().trim()
            if (!live() || pending || text.isEmpty()) return
            if (submit == null) {
                input.error = AppStrings.get(context, R.string.mascot_send_failed)
                return
            }
            input.error = null
            pending = true
            input.isEnabled = false
            submit(text) { ok ->
                if (panelContent === this && !destroyed) {
                    pending = false
                    if (ok) {
                        clearPanelContent()
                        refreshBubble()
                        syncVisibility()
                    } else {
                        input.isEnabled = true
                        input.error = AppStrings.get(context, R.string.mascot_send_failed)
                        openIme(input)
                    }
                }
            }
        }
    }

    private inner class BubbleCardView(notice: MascotNotice) : LinearLayout(context) {
        private val c = palette()
        private val textView = TextView(context).apply {
            textSize = 14f
            setTextColor(c.ink)
            setLineSpacing(0f, 1.22f)
            maxLines = 10
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(8), 0, 0)
        }
        private var boundText: String? = null

        init {
            orientation = VERTICAL
            background = cardBackground()
            setPadding(context.dp(13), context.dp(11), context.dp(13), context.dp(10))
            addView(textView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(controls, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            bind(notice)
        }

        fun bind(notice: MascotNotice) {
            if (boundText != notice.text) {
                textView.text = notice.text
                boundText = notice.text
            }
            bindControls(controls)
        }
    }

    private fun bindControls(controls: LinearLayout) {
        controls.removeAllViews()
        val h = hooks
        if (h == null || !h.isActive()) {
            controls.visibility = View.GONE
            return
        }
        controls.visibility = View.VISIBLE
        val armedAt = SystemClock.elapsedRealtime() + ARM_MS
        val live = { !destroyed && activePrompt == null && avatarVisible() && h.isActive() && controls.isShown }
        val pauseLabel = AppStrings.get(context, if (h.isPaused()) R.string.mascot_resume else R.string.mascot_pause)
        val pause = actionButton(pauseLabel, false, live, armedAt) { h.togglePause() }
        controls.addView(pause, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply { marginEnd = context.dp(6) })
        val stop = actionButton(AppStrings.get(context, R.string.mascot_stop), false, live, armedAt) { h.stop() }
        controls.addView(stop, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply { marginEnd = context.dp(6) })
        val back = actionButton(AppStrings.get(context, R.string.mascot_back), false, live, armedAt) { h.back() }
        controls.addView(back, LinearLayout.LayoutParams(0, context.dp(36), 1f))
    }

    /**
     * 受保护的点击按钮：与授权卡片相同的输入边界（首次防误触、注入手势期间拒绝、被遮挡拒绝、
     * 无障碍点击只在读屏探索开启时接受）。气泡/授权卡片里的按钮都用它。
     */
    private inner class GuardedTextView(
        context: Context,
        private val live: () -> Boolean,
        private val armedAt: Long,
        onPress: () -> Unit,
    ) : TextView(context) {
        private var rejected = false

        init {
            filterTouchesWhenObscured = true
            isClickable = true
            isFocusable = true
            gravity = Gravity.CENTER
            setOnClickListener { if (live()) onPress() }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val obscured = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                    MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
                rejected = !PromptInputPolicy.allows(
                    SystemClock.elapsedRealtime(), armedAt, live(), injectGuard.active(), obscured,
                )
            }
            if (rejected) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    isPressed = false
                }
                return true
            }
            return super.dispatchTouchEvent(event)
        }

        override fun performClick(): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (!PromptInputPolicy.allows(now, armedAt, live(), injectGuard.active(), false)) return false
            return super.performClick()
        }

        override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
            if ((action == AccessibilityNodeInfo.ACTION_CLICK || action == AccessibilityNodeInfo.ACTION_LONG_CLICK) &&
                (!live() || SystemClock.elapsedRealtime() < armedAt || injectGuard.active() ||
                    !a11y.isTouchExplorationEnabled)) {
                return false
            }
            return super.performAccessibilityAction(action, arguments)
        }
    }

    private fun actionButton(
        label: String,
        primary: Boolean,
        live: () -> Boolean,
        armedAt: Long,
        onPress: () -> Unit,
    ): TextView {
        val c = palette()
        val button = GuardedTextView(context, live, armedAt, onPress)
        button.text = label
        button.textSize = 13.5f
        button.typeface = Typeface.DEFAULT_BOLD
        button.maxLines = 2
        button.ellipsize = TextUtils.TruncateAt.END
        button.minimumHeight = context.dp(36)
        button.setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
        styleButton(button, primary, false, c)
        return button
    }

    private fun styleButton(button: TextView, selected: Boolean, isChoice: Boolean, c: OverlayPalette) {
        val fill = if (selected) c.accent else if (isChoice) c.surfaceTop else c.accentSoft
        val ink = if (selected) c.onAccent else if (isChoice) c.ink else c.onAccentSoft
        val bg = GradientDrawable().apply {
            cornerRadius = context.dpf(12f)
            setColor(fill)
            if (!selected) setStroke(context.dpf(1f).roundToInt(), if (isChoice) c.outline else Color.TRANSPARENT)
        }
        button.setTextColor(ink)
        button.background = RippleDrawable(ColorStateList.valueOf(c.ripple), bg, null)
        button.isEnabled = button.isEnabled
        if (!isChoice) button.alpha = 1f
    }

    private fun cardBackground(): GradientDrawable {
        val c = palette()
        return GradientDrawable().apply {
            cornerRadius = context.dpf(20f)
            setColor(c.surfaceTop)
            setStroke(context.dpf(1f).roundToInt(), c.hairline)
        }
    }

    private fun fieldBackground(): GradientDrawable {
        val c = palette()
        return GradientDrawable().apply {
            cornerRadius = context.dpf(10f)
            setColor(c.field)
            setStroke(context.dpf(1f).roundToInt(), c.outline)
        }
    }

    companion object {
        private const val TAG = "HermesA11y"
        private const val PREFS = "hermes_mascot_overlay"
        private const val K_SIDE = "side"
        private const val K_Y = "y"
        private const val DEFAULT_Y = 0.55f
        const val AVATAR_WINDOW_DP = 52
        private const val EDGE_DP = 8
        private const val GAP_DP = 4
        private const val SHADOW_PAD_DP = 6
        private const val PANEL_MAX_W_DP = 320
        private const val ARM_MS = 600L
        private const val GLIDE_MS = 220L
        private val PRIMARY_VALUES = setOf("continue", "allow", "once", "approve", "open")
    }
}
