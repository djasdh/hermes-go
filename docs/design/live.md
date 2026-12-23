# 数字助理与 Desktop Live

首页顶栏的 Live 和系统数字助理共用 `LiveBinding`、媒体宿主与主界面的 `HermesChatController`。打开页面后手动点「开始 Live」。设置里的「系统默认数字助理」入口直接打开系统 `Settings.ACTION_VOICE_INPUT_SETTINGS`（数字助理应用设置）；Android 的 `ASSISTANT` 角色 `requestable=false`，`RoleManager.createRequestRoleIntent` 会被系统的 `RequestRoleActivity` 直接取消。在首页通话期间唤起助理可继续控制同一通话；退出最后一个语音页面或进入后台时挂断。Live 额外持有当前会话的共享 viewer。一次通话绑定 `epoch`、`profile`、`session_id`；通话结束释放自己的租约。仅 `session.interrupt` 中断任务，挂断语音不等同于停止任务。

## 职责

- Node Bridge 的 `DesktopLive` 挂载官方 `useVoiceLiveConversation` 和 `VoiceLiveSession`。上游版本来自 `bridge/runtime.json`，来源、许可证与同步步骤见 [Desktop NOTICE](../../third_party/hermes-desktop/NOTICE.md)。
- 会话历史来自 Desktop 可见消息。Live 委托通过同一 `DesktopRuntime.request` 提交 `prompt.submit`，使用 `surface: voice-live` 和 `voice_context`。提交确认不代表任务结束。官方 `collectUnspokenTurnSpeech` 从该会话中选择尚未朗读的回复。
- `DesktopHistory` 的 REST 传输复用本地 `native-http` 票据或远端密码登录的同源 Cookie。`POST /api/audio/voice-live/session` 交换 SDP，原样保留尾部 CRLF。返回 `release_id` 时交由原会话向同一后端的 `/api/audio/voice-live/release` 释放。
- Android 通过 `flutter_webrtc` 采集和播放音频，`LiveMediaHost` 只管理媒体句柄、通道与设备回调。原始音频不经过 Node 或 Flutter 消息通道。只有手动开始 Live 才开麦，离开前台时释放。

## 语音提供商设置

Live 设置页提供三个独立语音服务：默认的 Hermes Gateway（GPT-Live）、OpenAI 兼容（`openai`）与阿里云百炼（`aliyun`）。自定义提供商保存 API 前缀地址（例如 `https://api.openai.com/v1`，本机地址可用 `http://127.0.0.1:端口/v1`）、模型、音色和 API Key；保存后下一通通话生效。页面切换提供商时预填该服务的地址、模型和音色默认值。地址必须为 HTTPS 或本机 HTTP，页面不回显已保存的 Key。设置保存在 Node 数据目录的 `live-settings.json`（0600），网关探活、通话事件、界面状态与日志都不携带 Key。修改地址或切换自定义提供商时若未输入新 Key，会自动清除旧 Key，避免凭据被发送到新服务。旧版本保存的 `provider=openai` 百炼地址在读取时自动迁移为 `provider=aliyun`，保留地址、密钥与自定义字段；新写入不再按主机猜测提供商。

自定义端点由 Node 直接发起 Realtime WebRTC 协商，通话经标准 Realtime 事件与官方会话的 GPT-Live 事件做本机转换；业务委托、历史、朗读和 Desktop 状态仍走现有同一套 `DesktopLive`/`DesktopRuntime` 链条，不经过 Hermes Gateway 的 `/api/audio/voice-live/*`。官方会话所需工具调用由兼容适配层映射为标准 Realtime 工具调用，不向端点发送 GPT-Live 私有事件。

- OpenAI 兼容提供商调用 `POST <baseUrl>/realtime/calls`（typed multipart：SDP + session JSON）。
- 阿里云百炼提供商使用原始 SDP 协商 `POST <origin>/api/v1/webrtc/realtime?model=<model>`（原始 `application/sdp`）；页面可填写百炼业务空间或公共 `compatible-mode/v1` 地址，默认模型 `qwen3.8-omni-flash-realtime`、默认音色 `Tina`。WebRTC 的会话配置由 DataChannel 在 `session.created` 后发送 `session.update`，收到 `session.updated` 才注入历史并开始朗读；事件使用服务端创建的 `txt` 通道收发，输入转录兼容 `text` + `stash` 格式。

## Bridge v2

`desktop.live.start` 使用当前运行时会话 ID，返回 `{callId}`。`desktop.live.changed` 每次给出该通话的完整显示状态：`callId`、`profile`、`session_id`、`epoch`、`status`、`muted`、`caption`、`error`。`desktop.live.mute` 切换静音，`desktop.live.stopTurn` 提示模型立即回答，`desktop.live.end` 挂断。

`desktop.live.settings.get` 返回 `{provider, baseUrl, model, voice, hasApiKey}`；`desktop.live.settings.set` 接受这些字段以及可选 `apiKey`（省略保留、空串清除），返回同样的脱敏设置。这两个方法不要求 Desktop 连接，可在运行时启动后先保存设置；返回与事件中均不含密钥。

`desktop.live.media` 向设备发送 `open / answer / send / mute / silence / close`；设备用 `desktop.live.signal` 回传 `offer / answered / open / message / speaking / level / closed / error`。每帧带 `callId`，过期回执被丢弃。通道 `oai-events` 的文本由官方会话解码。

## 验证

在 `bridge/` 执行 `npm test`。`test/desktop-live.test.ts` 通过本地 HTTP、WebSocket 与合成媒体回执验证委托、回复与资源释放；`test/live-openai*.test.ts` 覆盖标准 OpenAI 与百炼方言的协商、事件翻译和设置映射。设备验收还需检查系统默认助理唤起、权限请求、音轨和实际听感。宿主通过 `bridge/runtime.json` 的 `desktop-live-settings` 与 `desktop-live-providers` 能力声明 Live 设置接口及独立提供商支持；启动时若已选版本缺少 APK 声明的能力，会自动安装并启用内置版本，旧版本目录保留用于失败回滚，运行时页也不允许切回缺少该能力的旧版本。
