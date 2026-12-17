package io.github.djasdh.hermes_go.assistant

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * AOSP `VoiceInteractionServiceInfo` 要求默认数字助理必须声明 recognitionService，
 * 否则该服务会被系统判定为无效。这里只提供空实现占位：不录音、不启动识别、不做 ASR。
 */
class HermesAssistantRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: RecognitionService.Callback) {
        callback.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(callback: RecognitionService.Callback) {
        // 没有进行中的监听。
    }

    override fun onCancel(callback: RecognitionService.Callback) {
        // 没有进行中的识别。
    }
}
