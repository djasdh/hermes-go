# Hermes Go 无界面 Desktop 宿主

Android 在 PRoot 内运行 `node /opt/hermes-go/bridge/bridge.cjs`。Node 通过官方 `GatewayClient` 连接 Hermes Agent，维护会话、消息、队列、审批和恢复状态。Flutter 渲染聊天、收集输入；Kotlin 负责进程、后台服务、通知、锁屏动作和手机控制。二者订阅同一份 Desktop 状态。

## 构建与验证

```sh
cd bridge
npm ci
npm run typecheck
npm test
node scripts/smoke-local.mjs --hermes-bin /path/to/hermes
python3 scripts/smoke-turn.py --hermes-bin /path/to/hermes
```

Node 版本、协议、上游提交及宿主能力见 [runtime.json](runtime.json)。`npm test` 先打包 `dist/bridge.cjs`，再重放冻结样本，运行 WebSocket 和 JSON Lines 子进程测试。冒烟命令连接本机真实 Gateway，执行 `runtime.describe` 和 `session.list`。打包后按照 [Android Runtime 构建说明](../runtime/hermes/README.md) 生成 rootfs。纯 JS 变化也会改变 Runtime 版本。

`smoke-turn.py` 使用隔离的临时 HOME 和本地 HTTP 合成模型，在真实 Hermes Agent 1.0.4 上验证提交、澄清工具、回执、持久历史和重连。CLI 必须遵循传入的 `HERMES_HOME`。脚本打印测试目录供检查；该 Gateway 空闲退出后可清理目录。

`HeadlessRuntimeHost` 由 `src/headless-runtime.ts` 导出。构建时生成 `dist/bridge.meta.json`，记录宿主、官方模块、构建配置和产物的摘要。APK 构建会先运行 `tooling/prepare_runtime.py` 重新打包 Bridge，再根据构建记录判断是否可以复用 rootfs。

## JSON Lines v2

stdin、stdout 每行一个 UTF-8 JSON 对象；诊断输出走 stderr。启动首帧为 `bridge.ready`，包含 `protocolVersion`、`version`、`capabilities`、`pid`、`node`。请求 `id` 为字符串或数字，结果按 `id` 关联。依赖上一个结果时，等它返回再发送下一项。

```jsonl
{"type":"call","id":"1","method":"connect","params":{"mode":"local","hermesBin":"hermes"}}
{"type":"call","id":"2","method":"desktop.request","params":{"method":"session.resume","params":{"session_id":"s"}}}
{"type":"call","id":"3","method":"desktop.request","params":{"method":"prompt.submit","params":{"session_id":"s","text":"你好"}}}
{"type":"call","id":"4","method":"desktop.state","params":{"session_id":"s"}}
{"type":"call","id":"5","method":"desktop.unsubscribe","params":{"session_id":"s","consumer":"flutter"}}
```

| 方法 | 参数与返回 |
| --- | --- |
| `ping`、`status`、`logs` | 协议与进程版本、连接状态、诊断尾部（可设 `limit`）。 |
| `runtime.describe` | 返回宿主清单及当前 Node 进程信息。查询 Gateway 能力时使用 `desktop.request` 包装的 `runtime.describe`。 |
| `connect` | `local` 通过 `hermes gateway attach` 发现或启动本机 Gateway；`direct` 使用 `url` 和可选 `protocols`、`cookie`、`profileId`、`instanceId`。带 `cookie` 时要求 `url` 为无 query 的 `ws(s)://host[/prefix]/api/ws`，每次连接/重连向同源 `POST /api/auth/ws-ticket` 换取一次性票据；无 `cookie` 保留旧令牌直连。返回 `connected`、`canonical` 和本次连接的 `epoch`。 |
| `disconnect` | 释放客户端连接，关闭本地历史票据进程。 |
| `desktop.request` | `{method, params?, timeoutMs?, consumer?, display?, epoch?}`。会话创建、恢复、激活结果附带 `desktopState`；`session.detach` 释放该消费者。业务字段读取 `desktopState.state`。 |
| `desktop.subscribe` | `{session_id, profile?, consumer?}`，获取共享 viewer 并返回当前完整快照。 |
| `desktop.unsubscribe` | 同上。最后一个消费者释放才向 Gateway detach。忙碌或等待输入时由后台持有，直至结算。 |
| `desktop.state` | `{session_id, profile?, epoch?}`，返回当前快照或 `null`，不会新建 viewer。 |
| `desktop.live.start` | `{session_id, profile?, epoch?}`，绑定当前对话，返回 `{callId}`。实际连接结果通过 `desktop.live.changed` 发布。 |
| `desktop.live.mute`、`desktop.live.stopTurn`、`desktop.live.end` | 同一对话的静音切换、提示语音模型现在回答、挂断。可带 `callId` 排除过期操作。 |
| `desktop.live.signal` | Android 将 `desktop.live.media` 的 WebRTC 回执和数据通道原文交回对应 `callId`。详见 [Live](../docs/design/live.md)。 |
| `desktop.live.settings.get` | 返回脱敏的语音提供商设置 `{provider, baseUrl, model, voice, hasApiKey}`；不需要已连接 Desktop。 |
| `desktop.live.settings.set` | 保存默认 Gateway 或自定义 OpenAI 兼容 Realtime 服务设置；`apiKey` 省略时保留、空串清除，换地址未提供新密钥会清除旧密钥。结果不含密钥，下次通话生效。 |
| `desktop.history` | `{session_id, profile?, older?, limit?, epoch?}`，读取最新或更早一页，返回 `messages`、`pagination`、`tail`。更早页由 Node 合并到会话。 |
| `desktop.pending` | `{session_id, profile?}`，读取未确认的提交。只允许用户明确用原身份、原内容重试。 |
| `desktop.answer` | `{epoch, profile, session_id, kind, prompt_id, requestId, execution_generation, answer, answers?, reason?}`，返回布尔值。身份字段直接取自快照与 `state.prompts`。 |
| `desktop.respond` | 真实 `desktop.server_request` 的传输层应答：`{requestId, epoch?, result}` 或 `{requestId, epoch?, error:{code?,message}}`。审批与澄清使用 `desktop.answer`，不能用合成 `open_requests` 的 ID 回传。 |

`profile` 位于具体业务方法参数中，后续请求使用同一 Profile；消费者默认 `flutter`，临时读取必须用独立名称。`session.title`、`session.model` 等交给 `CanonicalDesktopProtocol`，`session.sidebar`（`pinned`）和 `session.delete` 由 shared 的 `createSessionMutationClient` 保留写入身份。`prompt.submit` 可省略 `submission_id`，由 Node 分配，传输层转为 `input_id`；`admission_id` 由服务端独立分配。

## 快照、增量和恢复

```jsonl
{"type":"result","id":"4","result":{"epoch":"e","profile":"default","session_id":"s","stored_session_id":"s","version":1,"state":{"busy":true,"messages":[],"prompts":[],"queue":[]}}}
{"type":"event","event":"desktop.changed","data":{"epoch":"e","profile":"default","session_id":"s","stored_session_id":"s","baseVersion":1,"version":2,"patch":{"busy":false},"messageStart":0,"messageTail":[{"role":"assistant","parts":[{"type":"text","text":"你好"}]}]}}
```

- `connection.state` 的 `connected` 帧携带 UUID `epoch`。重拨时旧授权和版本失效，Node 按 stored ID 自动恢复已持有的订阅。恢复失败发 `desktop.recoveryFailed`。错误帧为 `{type:"error",id,error:{code,message,data?}}`，`STALE_CONNECTION` 要求重新取得当前连接的状态。
- 每个 `(epoch, profile, session_id)` 的 `version` 严格递增。Node 淘汰会话缓存时保留最后发布的版本，重建时发送 `baseVersion=0` 的完整帧，版本继续递增。只有新连接才重置水位。
- 同一作用域内忽略 `version` 小于或等于当前水位的帧。更新的完整帧直接替换状态；增量帧要求本地版本等于 `baseVersion`，否则读 `desktop.state` 补齐。`patch` 按顶层键替换；若带 `messageStart`，保留原消息列表此前的条目，余下部分整体换为 `messageTail`。流式更新通常合并 30 ms，终态与交互立即发布。
- 历史冷恢复并发读取 REST 和 WS，比较持久行号；出现 HTTP 失败时可用 WS 存储行恢复。`state.historyTail.possiblyTruncated` 表示可读取更早页。`local` 使用 `hermes gateway tickets --serve` 签发一次性 `native-http` 票据；远端令牌模式使用 `protocols: []`、`…/api/ws?token=…`，REST 仅通过 `X-Hermes-Session-Token` 请求头发送令牌；远端 Cookie 模式从设置响应 `Set-Cookie` 更新会话，后续 REST/Live 与重连票据请求使用同源 `Cookie` 和 `Origin`，不跟随重定向。
- 待确认输入与运行中的消息尾部保存在 `$HOME/.hermes-go/desktop`，以服务端、Profile、会话隔离。Android 的 `$HOME` 绑定应用私有持久目录。传输中断不会触发自动重发。

## 来源

官方 [Desktop](../third_party/hermes-desktop/NOTICE.md)、[shared](../third_party/hermes-shared/NOTICE.md) 与 Nano Stores 为 MIT。提取与黑盒录制说明见 Desktop 来源记录。`node scripts/audit-desktop.mjs /path/to/apps/desktop/src --graph` 可查看模块依赖和浏览器边界。Bridge 自有代码沿用仓库许可证。
