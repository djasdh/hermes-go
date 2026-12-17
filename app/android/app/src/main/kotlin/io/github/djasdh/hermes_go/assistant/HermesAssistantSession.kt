package io.github.djasdh.hermes_go.assistant

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession

/**
 * 数字助理会话：只负责把助理入口转成启动现有 MainActivity 的 Intent。
 *
 * 不处理 AssistStructure / 截屏回调，不请求 SHOW_WITH_SCREENSHOT，不绕过锁屏。
 */
class HermesAssistantSession(context: Context) : VoiceInteractionSession(context) {
    override fun onCreate() {
        super.onCreate()
        setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val keyguard = getContext().getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            finish()
            return
        }
        val intent = Intent(getContext(), AssistantEntryActivity::class.java)
        try {
            startAssistantActivity(intent)
        } catch (_: SecurityException) {
            // 助理角色刚刚被撤回，结束这次会话。
        } finally {
            finish()
        }
    }
}
