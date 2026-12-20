package io.github.djasdh.hermes_go.phone.mascot

/**
 * 吉祥物宿主接口：把可组合的吉祥物组件（[MascotOverlay]）与具体调用来源解耦。
 *
 * - 无障碍服务连接时由 ControlOverlay 注册到 [io.github.djasdh.hermes_go.phone.PhoneRegistry.mascotHost]；
 * - Agent 工具（phone_mascot）经 PhoneControl 调用本接口；
 * - Hermes 会话通知（HermesNotifications）经本接口推送当前会话的回复/流式/工具进度与授权/反问。
 *
 * 所有方法线程安全；耗时等待（如 ask）由调用方在桥接线程完成，不能在主线程阻塞。
 */
internal interface MascotHost {
    /** 主屏操控的自动显示：true 自动出现，false 撤下自动显示（授权/反问仍保留）。 */
    fun setAutoVisible(on: Boolean)
    fun setHostVisible(visible: Boolean) {}

    /** Agent 主动召唤：显示吉祥物；text 非空时同时显示一条气泡。 */
    fun show(mood: MascotMood?, text: String?, sessionId: String? = null): Boolean

    /** 隐藏吉祥物；有待处理授权/反问时保持该卡片并返回 false。 */
    fun hide(): Boolean

    /** Live 文本：设置气泡内容（新内容覆盖旧内容），并确保吉祥物可见。最后更新 5 秒后气泡消失。 */
    fun updateLive(text: String, kind: MascotNoticeKind, mood: MascotMood?, sessionId: String? = null): Boolean

    /** 收起气泡但保留吉祥物；有待处理授权/反问时不收起并返回 false。 */
    fun collapse(): Boolean

    /** 当前状态快照（工具 status 与调试使用）。 */
    fun status(): Map<String, Any?>

    /**
     * 当前会话的实时更新（最近一句回复/流式文本/工具进度）。新内容覆盖旧内容，
     * 最后更新 5 秒后气泡消失；不主动把隐藏的吉祥物弹出来。
     */
    fun publishFeed(sessionId: String, text: String, kind: MascotNoticeKind): Boolean

    /** 会话连接断开或切换：清空气泡并撤回该会话的授权/反问；sessionId 为空时清空全部。 */
    fun clearSession(sessionId: String? = null)

    /** 仅清除气泡（会话没有新内容/断线），不影响授权、反问或工具反问等待。 */
    fun clearFeed(sessionId: String? = null)

    /**
     * 展示授权或反问。返回 false 表示当前有更高优先级/同级的待处理卡片或浮层不可用，
     * 调用方必须降级到既有通知/卡片路径，不能丢失请求。
     *
     * [onResponse] 在主线程回调一次；之后该请求失效（被处理、取消或超时）。
     */
    fun presentPrompt(request: MascotPromptRequest, onResponse: (MascotPromptResponse) -> Unit): Boolean

    /** 请求来源已失效（会话结算、任务停止、断线）：仅撤回同一 key 的卡片并回调取消。 */
    fun dismissPrompt(key: String, reason: String = "cancelled")

    /** 当前正在展示的授权/反问 key；没有则为 null。 */
    fun activePromptKey(): String?

    /** 当前手机操控的暂停/继续/停止/回到应用按钮；未操控时传 null。 */
    fun setControlHooks(hooks: MascotControlHooks?)

    /** Hermes Go 当前主题同步后按新调色板重建普通气泡。 */
    fun refreshTheme() {}

    /** 派发输入手势期间让全部吉祥物窗口不可触摸，避免拦截真实操作。 */
    fun setPassThrough(on: Boolean)

    /** 截屏期间隐藏全部吉祥物窗口。 */
    fun setCaptureHidden(hidden: Boolean)

    /** 服务销毁：撤回所有待处理请求并移除窗口。 */
    fun destroy()
}

/**
 * 吉祥物上的手机操控快捷操作，由 ControlOverlay 绑定到当前显示的任务（使用任务守卫）。
 * 未操控时 [isActive] 为 false，按钮不显示。
 */
internal interface MascotControlHooks {
    fun isActive(): Boolean
    fun isPaused(): Boolean
    fun togglePause()
    fun stop()
    fun back()
}

internal class MascotStatusSnapshot(
    val visible: Boolean,
    val collapsed: Boolean,
    val autoVisible: Boolean,
    val manualVisible: Boolean,
    val bubbleVisible: Boolean,
    val noticeText: String?,
    val noticeKind: MascotNoticeKind?,
    val promptKey: String?,
    val promptTitle: String?,
    val mood: MascotMood?,
    val controlActive: Boolean,
    val paused: Boolean,
    val lastNoticeText: String?,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "visible" to visible,
        "collapsed" to collapsed,
        "auto" to autoVisible,
        "manual" to manualVisible,
        "bubble" to bubbleVisible,
        "text" to (noticeText ?: lastNoticeText),
        "kind" to noticeKind?.wire,
        "prompt" to promptKey,
        "promptTitle" to promptTitle,
        "mood" to mood?.wire,
        "controlling" to controlActive,
        "paused" to paused,
    )
}
