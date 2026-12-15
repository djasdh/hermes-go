# Desktop Live Voice 离线契约

`app/lib/live/live.dart` 是通话与聊天之间的协调层。一次 `LiveConversation` 绑定一通电话和一个已选定的 `sessionId`。外层负责创建或恢复会话、提供可见聊天历史、连接模型及管理音轨。切换聊天时，旧通话的回执仍属于原会话。

## 对接点

| 调用边界 | 数据 |
| --- | --- |
| `toLiveHistory` | 输入按时间升序的可见 `role`、`text`，输出 Desktop 的 `type: message` 和 `content` 数组。 |
| `onLiveEvent` | 输入 GPT-Live DataChannel 解码后的单个事件，含 `session.input_transcript.delta`、`session.output_transcript.delta`、`session.delegation.created` 等。 |
| `send` | 接收发往同一条 DataChannel 的 JSON 对象。`session.thinking.append` 表示进度，`session.commentary.append` 表示朗读内容。 |
| `request(method, params)` | 调用 Hermes 已有 RPC，异步返回 `result`，由外层处理 JSON-RPC 编号和传输错误。 |
| `onGatewayEvent` | 输入 Gateway `method: event` 的 **`params`**。在允许委托前订阅，提交仍在等待回执时也要转发。 |

`prompt.submit` 参数使用 `session_id`、`submission_id`、`text`、`surface: voice-live`、`voice_context`。`text` 是用户消息，`voice_context` 是当前轮辅助语境。原版 `gateway/session_surface.py:admit_surface` 将语境截到 6000 字符。`voice_turn` 会改变模型路由，不能用它替代 `surface`。

`delegation.id` 是实时模型的委托标识，`submission_id` 是调用方为本次提交生成的幂等键，`admission_id` 是 Hermes 受理后分配的标识。三者用途不同。`prompt.submit` 的回执不是最终回答。工具进度来自 `tool.start`，文本增量来自 `message.delta`，`message.complete` 提供最终文本。挂断通话与 `session.interrupt` 是两个操作。

## 行为证据与复现

移植对照版本：[NousResearch/hermes-agent caafe5389a](https://github.com/NousResearch/hermes-agent/tree/caafe5389ae585ef77387a962aee05b1bcf17029)，MIT。测试直接读取已提交的合成录制，不依赖本机 Hermes，不需要密钥。仅主动重新采样时需要对应安装目录、Node 26 和该安装的 Python 环境，在仓库根目录执行：

```sh
node tooling/capture_live.mjs /opt/hermes-agent
/opt/hermes-agent/venv/bin/python -B tooling/capture_live_gateway.py /opt/hermes-agent
node tooling/capture_live_segment.mjs /opt/hermes-agent
node tooling/authority_probe.mjs /opt/hermes-agent | diff - tooling/authority_probe_output.txt
git diff -- app/test/live/*.json
```

- `app/test/live/desktop.json` 保存参与录制的原版 TypeScript 文件散列与输入输出。在内存中执行原版会话、委托 hook、朗读清洗、停止词和 `submitParams`，用模拟媒体通道与聊天状态替代浏览器、React 和真实服务。按输入显式触发回复调度，不测真实定时精度。
- `app/test/live/gateway.json` 保存原版 `AdmissionReceipt`、`admit_surface` 结果和 `SessionEvents.publish` 实际产生的信封。固定任务标识和回放周期，工具与回答为合成输入。`gateway_test.dart` 额外模拟乱序、跨任务事件与挂断；这些扰动是测试条件，不是上游的录制输出。
- `gateway.json` 的 `startup` 由原版 `create_webrtc_session` 生成，替换凭证与 HTTP 发送函数后截取请求体。`segment_identity.json` 保存原版分段去重、封口及语音回传结果；中间文本由采样器按气泡组装。`tooling/authority_probe_output.txt` 保存原版 `acceptExecutionEvent` 对迟到事件的判定。
- 在 `app/` 执行 `flutter test --no-pub test/live`。只通过公开入口比对可观测输出，测试不调用内部实现。比对范围是录制覆盖的离线行为，不包括网络、音频质量和真人通话。
