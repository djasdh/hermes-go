package io.github.djasdh.hermes_go.assistant

import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession

/**
 * 默认数字助理的常驻服务声明。
 *
 * 只负责让系统识别本应用为数字助理；不读屏、不截屏、不启用热词、不做 ASR，
 * 也不提供锁屏语音助理入口。
 */
class HermesAssistantService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // 明确禁用辅助结构与截屏上下文，系统不会把读屏/截屏数据交给 Session。
        setDisabledShowContext(
            VoiceInteractionSession.SHOW_WITH_ASSIST or
                VoiceInteractionSession.SHOW_WITH_SCREENSHOT,
        )
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        // 不绕过锁屏：锁屏上的语音助理入口不启动任何界面。
    }
}
