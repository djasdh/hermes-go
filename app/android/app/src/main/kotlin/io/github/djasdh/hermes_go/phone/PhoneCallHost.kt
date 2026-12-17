package io.github.djasdh.hermes_go.phone

/**
 * 手机端点所需的 PhoneControl 最小能力。端点只负责本机传输与协议编解码；
 * 任务准入、PhoneCore 执行、用户授权、主开关和停止判定仍全部由 PhoneControl 持有。
 */
internal interface PhoneCallHost {
    /** 一次真实 runtime 启动：只重置调用方能力投影，不伪造授权。 */
    fun beginLaunch()

    /** 在端点关闭前获取本次调用的准入票据，执行时无需持有端点锁。 */
    fun admit(caller: PhoneCaller): PhoneCallAdmission

    /**
     * 精确的宿主 run 结束：同步提交 session/run 围栏，清理可异步完成。
     * 返回 null 表示已受理或无需受理；返回非 null 表示宿主拒绝（例如容量上限）的文本。
     */
    fun endRun(sessionId: String, runId: String, completion: String): String?

    /** 启动代结束时回收未完成的任务、后台屏与本代已结束回合记录。 */
    fun endLaunch()

    /**
     * 吉祥物工具调用（不占手机任务配额、不需要屏幕租约）。默认不可用；
     * PhoneControl 校验调用归属后转发到 PhoneRegistry.mascotHost。
     */
    fun mascot(caller: PhoneCaller, args: Map<String, Any?>): ToolOutput =
        ToolOutput("""{"ok":false,"reason":"unavailable","message":"吉祥物悬浮层当前不可用"}""", isError = true)
}

internal fun interface PhoneCallAdmission {
    fun run(name: String, args: Map<String, Any?>): ToolOutput
}
