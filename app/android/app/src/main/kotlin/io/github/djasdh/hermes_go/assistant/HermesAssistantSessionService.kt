package io.github.djasdh.hermes_go.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** 为每次助理会话创建轻量 Session；界面由 MainActivity 的 Flutter 独立路由承载。 */
class HermesAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        HermesAssistantSession(this)
}
