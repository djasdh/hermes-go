# Hermes 固定 JSON 样本

本目录提供 JVM 集成测试与 fuzz 共用的固定输入样本，全部为合成内容，不含真实凭据或用户数据。

## 来源与许可证

- Gateway 事件信封与 `ServerRequestMap` 形状核对自 `third_party/hermes-shared/src/gateway-events.ts`、`gateway-contract.generated.ts`，上游为 `NousResearch/hermes-agent` commit `446e305fe5508432c6980f06e43d92dab74d0ba0`（MIT）。
- Desktop 通知字段核对自同一提交的 `apps/desktop/electron/notification-types.ts`（MIT）：`title`、`body`、`silent`、`kind`、`sessionId`、`focusSessionId`、`tag`、`icon`、`activate`、`notifyId`、`actions[{id, text, activate?}]`。
- Android 专有扩展 `hermes-go.android.live-update`（version 1）与 `hermes-go.phone` 是 Hermes Go 自有的附加数据，位于标准 Desktop 字段之外。

## 文件

- `gateway_events.json`：标准 `GatewayEvent` 通知帧（含 `session_id`、`execution_generation`、`authority_epoch`、`replay_epoch`、`seq`、`payload`），覆盖流式文本、工具进度、审批、反问、取消、完成、错误、重放与通知事件。
- `gateway_server_requests.json`：`gateway.server_request` 帧（`requestId`、`method`、`params`），覆盖审批、目录授权、clarify、secret 与未知方法。
- `desktop_notifications.json`：Desktop `HermesNotification` 投影用例（有效与畸形输入），供 `HermesExtensions.desktop(input)` 契约测试使用。
- `phone_status.json`：推送到 `HermesCoordinator.phone(status)` 的状态快照，覆盖版本单调、任务归属、后台槽位、遗留协议与隐私清洗。

测试只读取这些文件，不依赖本机 Hermes 安装、网络或密钥。
