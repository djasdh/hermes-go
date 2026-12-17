package io.github.djasdh.hermes_go.assistant

import android.app.Activity
import io.flutter.plugin.common.MethodChannel

/**
 * 原生与 Flutter 的 `hermes/assistant` 启动握手。
 *
 * - 助理入口（VoiceInteractionSession / ACTION_ASSIST）触发时记录一次待取启动。
 * - Dart 注册 `show` handler 后调用 `takeLaunch`，取走冷启动或热启动时漏掉的启动；
 *   每次 `takeLaunch` 最多消费一次启动，返回 true 后由 Dart 打开独立路由。
 * - handler 就绪后的热启动由原生调用 `show` 通知 Dart，Dart 的 `show` 会再取走这次启动。
 *   原生在收到 `show` 结果前不提前清掉待取状态，因此 `takeLaunch` 与 `show` 的先后顺序
 *   不会丢失启动，也不会重复交付。
 * - Dart 调用 `finish` 时，若助理打开前 App 在后台，则仅把任务放回后台；原本在前台则不动。
 *
 * 状态只在主线程读写（Activity 生命周期回调和 MethodChannel 都在主线程回调）。
 */
class HermesAssistantBridge {
    private var channel: MethodChannel? = null
    private var dartReady = false
    private var pendingLaunch = false
    private var showInFlight = false
    private var assistantActive = false
    private var returnToBackground = false

    fun attach(channel: MethodChannel) {
        this.channel = channel
        dartReady = false
        showInFlight = false
    }

    fun detach() {
        channel = null
        dartReady = false
        showInFlight = false
    }

    /** 收到一次助理启动 Intent。 */
    fun onAssistantIntent(wasForeground: Boolean) {
        if (!assistantActive) {
            returnToBackground = !wasForeground
            assistantActive = true
        }
        pendingLaunch = true
        dispatchShow()
    }

    /** Dart 注册完 `show` handler 后调用；返回是否有待交付的启动。 */
    fun takeLaunch(): Boolean {
        dartReady = true
        if (!pendingLaunch) return false
        pendingLaunch = false
        return true
    }

    /** Dart 关闭独立助理界面后调用；返回是否把任务移回了后台。 */
    fun finish(activity: Activity): Boolean {
        val background = returnToBackground
        assistantActive = false
        returnToBackground = false
        pendingLaunch = false
        if (!background) return false
        return activity.moveTaskToBack(true)
    }

    private fun dispatchShow() {
        if (!pendingLaunch || !dartReady || showInFlight) return
        val channel = channel ?: return
        showInFlight = true
        try {
            channel.invokeMethod("show", null, object : MethodChannel.Result {
                override fun success(result: Any?) {
                    showInFlight = false
                    // Dart 的 show handler 会再调用 takeLaunch 消费本次启动。
                    // 不在这里清 pendingLaunch：takeLaunch 可能先于/晚于 show 结果到达。
                    if (result != true && !pendingLaunch) pendingLaunch = true
                }

                override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
                    showInFlight = false
                    // 例如 handler 尚未真正就绪：保留待取状态，等 Dart 调 takeLaunch。
                    if (!pendingLaunch) pendingLaunch = true
                }

                override fun notImplemented() {
                    showInFlight = false
                    if (!pendingLaunch) pendingLaunch = true
                }
            })
        } catch (_: Exception) {
            showInFlight = false
            pendingLaunch = true
        }
    }
}
