# 数字助理与 Desktop Live

首页顶栏的 Live 和系统数字助理共用 `LiveBinding`、媒体宿主与主界面的 `HermesChatController`。打开页面后手动点「开始 Live」。在首页通话期间唤起助理可继续控制同一通话；退出最后一个语音页面或进入后台时挂断。Live 额外持有当前会话的共享 viewer。一次通话绑定 `epoch`、`profile`、`session_id`；通话结束释放自己的租约。仅 `session.interrupt` 中断任务，挂断语音不等同于停止任务。

## 职责

- Node Bridge 的 `DesktopLive` 挂载官方 `useVoiceLiveConversation` 和 `VoiceLiveSession`。上游版本来自 `bridge/runtime.json`，来源、许可证与同步步骤见 [Desktop NOTICE](../../third_party/hermes-desktop/NOTICE.md)。
- 会话历史来自 Desktop 可见消息。Live 委托通过同一 `DesktopRuntime.request` 提交 `prompt.submit`，使用 `surface: voice-live` 和 `voice_context`。提交确认不代表任务结束。官方 `collectUnspokenTurnSpeech` 从该会话中选择尚未朗读的回复。
- `DesktopHistory` 的 REST 传输复用本地 `native-http` 票据或远端会话令牌。`POST /api/audio/voice-live/session` 交换 SDP，原样保留尾部 CRLF。返回 `release_id` 时交由原会话向同一后端的 `/api/audio/voice-live/release` 释放。
- Android 通过 `flutter_webrtc` 采集和播放音频，`LiveMediaHost` 只管理媒体句柄、通道与设备回调。原始音频不经过 Node 或 Flutter 消息通道。只有手动开始 Live 才开麦，离开前台时释放。

## Bridge v2

`desktop.live.start` 使用当前运行时会话 ID，返回 `{callId}`。`desktop.live.changed` 每次给出该通话的完整显示状态：`callId`、`profile`、`session_id`、`epoch`、`status`、`muted`、`caption`、`error`。`desktop.live.mute` 切换静音，`desktop.live.stopTurn` 提示模型立即回答，`desktop.live.end` 挂断。

`desktop.live.media` 向设备发送 `open / answer / send / mute / silence / close`；设备用 `desktop.live.signal` 回传 `offer / answered / open / message / speaking / level / closed / error`。每帧带 `callId`，过期回执被丢弃。通道 `oai-events` 的文本由官方会话解码。

## 验证

在 `bridge/` 执行 `npm test`。`test/desktop-live.test.ts` 通过本地 HTTP、WebSocket 与合成媒体回执验证委托、回复与资源释放。设备验收还需检查系统默认助理唤起、权限请求、音轨和实际听感。升级已有安装时，若手动选择的旧运行时没有 `desktop-live` 能力，需要停止运行时并安装 APK 自带版本。
