# Hermes Gateway 兼容性

2026-12-24 核查。建议 Hermes Go 先维护一套锁定上游提交的 Bridge，按能力处理差异；本机保留验证过的 Agent 与 Bridge 组合，远端按功能做兼容测试。现有证据不足以要求每个补丁版本都配一份 Bridge。

## 官方对第三方客户端的承诺范围

**官方明确支持第三方通过 WebSocket 接入 Gateway，但未见对整套 JSON-RPC 的跨版本向后兼容承诺。** NousResearch/hermes-agent 的 [v1.0.8](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/developer-guide/programmatic-integration.md#L37-L45) 和 [main（daa5815b）](https://github.com/NousResearch/hermes-agent/blob/daa5815b574c7d3ce1dec0a76947a8fb585b3b8d/apps/docs/content/en/developer-guide/programmatic-integration.md#L37-L45) 均明确写道，外部程序可以通过 WebSocket 使用与官方客户端相同的消息帧。`/api/ws` 协商成功、选中 `hermes-gateway-v1`，不能据此推断旧客户端的所有功能仍然可用。

最直接的证据是官方把一项变更标为 **“breaking for existing WebSocket integrations”**，并明确写出 **“There is no grace path”**。按文档，客户端每次连接收到 `gateway.ready` 后须通过 `client.capabilities` 声明 `{"server_requests": true}`。未声明的第三方客户端即使原本能处理 `approval`、`clarify` 等请求，网关也会立即让这些服务端发起的请求失败。影响的是这类交互，并非整个连接。[v1.0.8 原文](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/developer-guide/programmatic-integration.md#L143-L156) · [main 原文](https://github.com/NousResearch/hermes-agent/blob/daa5815b574c7d3ce1dec0a76947a8fb585b3b8d/apps/docs/content/en/developer-guide/programmatic-integration.md#L143-L156)

- **公开接入与可用方法。** [本地控制套接字](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/developer-guide/gateway-internals.md#L553-L559)只公开 `identify`、`resolve-profile` 和公开形式的 `session-ticket`，其余操作属内部接口，可能变化。官方也明确公开了 [`hermes gateway attach --json`](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/developer-guide/gateway-internals.md#L661-L695)，要求连接后先读 `runtime.describe` 确认 `session.create` 的参数。[集成指南](https://github.com/NousResearch/hermes-agent/blob/daa5815b574c7d3ce1dec0a76947a8fb585b3b8d/apps/docs/content/en/developer-guide/programmatic-integration.md#L84-L90)还说明，OpenRPC 的 `x-canonical-methods` 只列有专用消息模型的方法，不是可调用清单；旧处理器返回 `-32601` 应视为当前不可用。
- **`@hermes/shared` 是可复用的仓库内客户端。** [官方给出 Node 接入示例](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/developer-guide/programmatic-integration.md#L41-L65)，但包在 [v1.0.8](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/shared/package.json#L1-L24) 和 [main](https://github.com/NousResearch/hermes-agent/blob/daa5815b574c7d3ce1dec0a76947a8fb585b3b8d/apps/shared/package.json#L1-L24) 均为 `private: true`、`version: 0.0.0`，直接导出 TypeScript 源码。私有标记针对包的发布；[Python 模型生成 TypeScript 和 OpenRPC 的检查](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/tui_gateway/AGENTS.md#L46-L63)确保同一份源码中的契约同步，不能证明不同版本互通。
- **“stable surface” 指 HTTP API Server。** [v1.0.8](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/user-guide/features/api-server.md#L357-L379) 和 [main](https://github.com/NousResearch/hermes-agent/blob/daa5815b574c7d3ce1dec0a76947a8fb585b3b8d/apps/docs/content/en/user-guide/features/api-server.md#L357-L379) 用这句话描述 `GET /v1/capabilities` 所列的 API Server 能力，范围不延伸到 Gateway RPC。两者也不能直接互换：要继续操作由 CLI、TUI 或 Desktop 持有的会话，[官方要求通过 Gateway WebSocket 接入共享会话](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/user-guide/features/api-server.md#L501-L512)，OpenAI 兼容路由会返回 HTTP 409。

## 正式版之间实际改了多少

按[发布时间](https://github.com/NousResearch/hermes-agent/releases)取 `v0.22.7`、`v0.23.0`–`v0.23.6`、`v1.0.0`–`v1.0.8` 共 17 个正式版（2026-11-03 至 2026-12-20 UTC）。对比官方 OpenRPC 文件：[起点](https://github.com/NousResearch/hermes-agent/blob/v0.22.7/apps/shared/src/gateway-contract.openrpc.json) · [v0.23.6](https://github.com/NousResearch/hermes-agent/blob/v0.23.6/apps/shared/src/gateway-contract.openrpc.json) · [v1.0.0](https://github.com/NousResearch/hermes-agent/blob/v1.0.0/apps/shared/src/gateway-contract.openrpc.json) · [v1.0.4](https://github.com/NousResearch/hermes-agent/blob/v1.0.4/apps/shared/src/gateway-contract.openrpc.json) · [v1.0.8](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/apps/shared/src/gateway-contract.openrpc.json)。

| OpenRPC 分组 | 首版 → 末版条目数 | 有结构变化的相邻升级 | 删除名称数 |
| --- | ---: | ---: | ---: |
| `x-canonical-methods` 专用 RPC 模型 | 48 → 63 | 13 / 16 | 0 |
| `methods` 通用 RPC 模型 | 259 → 272 | 15 / 16 | 0 |
| `x-server-requests` 服务端请求 | 16 → 21 | 6 / 16 | 0 |
| `x-notifications` 通知 | 78 → 82 | 10 / 16 | 0 |

复核口径：通过 `gh api "repos/NousResearch/hermes-agent/contents/apps/shared/src/gateway-contract.openrpc.json?ref=$tag" -H 'Accept: application/vnd.github.raw+json'` 逐版取文件。各分组按 `name` 匹配，比较条目及递归引用的 `components.schemas`，排除说明性 `title`、`summary`、`description`、`examples` 和 `$comment`，保留模型的同名属性。新增、删除或任一条目结构不同即计一次升级有变化。不同分组有重名，不能相加。**这不是破坏性变更计数，也不是逐版本运行测试。** 同一请求在不同授权范围、后端配置和处理器上的行为仍可能不同。

`v1.0.0` 到 `v1.0.8` 的 8 次升级中，6 次专用模型有变化：新增 4 个方法，首尾共有的 59 个方法中 15 个的请求或结果模型有变化（含嵌套字段）。这些变化以新增字段为主。以下是每次对比上一个正式版的结果：

| 版本 | 新增专用方法数 | 已有专用方法模型变化数 | 例子 |
| --- | ---: | ---: | --- |
| [1.0.1](https://github.com/NousResearch/hermes-agent/blob/v1.0.1/apps/shared/src/gateway-contract.openrpc.json) | 0 | 5 | 会话信息新增 `approval_mode` |
| [1.0.2](https://github.com/NousResearch/hermes-agent/blob/v1.0.2/apps/shared/src/gateway-contract.openrpc.json) | 0 | 0 | — |
| [1.0.3](https://github.com/NousResearch/hermes-agent/blob/v1.0.3/apps/shared/src/gateway-contract.openrpc.json) | 0 | 3 | 提交和中途纠正可带 `voice_aside` |
| [1.0.4](https://github.com/NousResearch/hermes-agent/blob/v1.0.4/apps/shared/src/gateway-contract.openrpc.json) | 3 | 0 | `groups.list_all`、`prompt.history.add`、`prompt.history.list` |
| [1.0.5](https://github.com/NousResearch/hermes-agent/blob/v1.0.5/apps/shared/src/gateway-contract.openrpc.json) | 0 | 2 | `prompt.history.add` 结果新增必填 `remembered`，旧服务端可能不返回 |
| [1.0.6](https://github.com/NousResearch/hermes-agent/blob/v1.0.6/apps/shared/src/gateway-contract.openrpc.json) | 0 | 0 | — |
| [1.0.7](https://github.com/NousResearch/hermes-agent/blob/v1.0.7/apps/shared/src/gateway-contract.openrpc.json) | 0 | 4 | `prompt.submit` 新增可选 `interrupt_admission_id` |
| [1.0.8](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/apps/shared/src/gateway-contract.openrpc.json) | 1 | 9 | 新增 `prompt.recheck_detached_hold`；`prompt.submit` 可带 `reply_to` 和 `goal_resume` |

从 `v0.23.6` 到 `v1.0.8` 的 10 个正式版，源码都保留了 [登录提供方、密码登录和换票路由](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/hermes_cli/dashboard_auth/routes.py)、[`/api/ws`](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/hermes_cli/web_routers/chat_ws.py#L669-L683) 和 [`hermes-gateway-v1`](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/gateway/session_contract.py#L7-L9)。路由存在不能证明认证策略或代理行为一致。上述 `server_requests` 是文档记录的历史变更，未归因于样本中某次升级。

## 对 Hermes Go 的具体影响

- **当前基线。** [运行时清单](../../bridge/runtime.json)锁定 Agent `1.0.4` 和 Shared/Desktop 提交 [`446e305f`](https://github.com/NousResearch/hermes-agent/blob/446e305fe5508432c6980f06e43d92dab74d0ba0/apps/shared/src/gateway-contract.openrpc.json)。按上述口径，二者的专用 RPC、服务端请求、通知结构一致，但通用 RPC 有 6 个方法模型不同。应记录两边的确切来源，不能只记 `0.3.0` 宿主版本。
- **已经处理的差异。** [共享通道](../../third_party/hermes-shared/src/json-rpc-channel.ts#L751-L819)在收到 `gateway.ready` 时协商服务端请求；[客户端](../../third_party/hermes-shared/src/node/gateway-client.ts#L900-L922)读取 `runtime.describe`，[请求适配](../../third_party/hermes-shared/src/gateway-canonical.ts#L34-L60)仅在声明支持时发送 `client`。前述历史破坏性变更不代表当前审批已损坏。
- **实际兼容风险。** [Live 插话](../../bridge/src/desktop-live.ts#L128-L131)会向 `session.steer` / `session.redirect` 传 `voice_aside`。[1.0.2 的参数模型](https://github.com/NousResearch/hermes-agent/blob/v1.0.2/tui_gateway/contracts/canonical_sessions.py#L326-L331)没有该字段，[1.0.3 才加入](https://github.com/NousResearch/hermes-agent/blob/v1.0.3/tui_gateway/contracts/canonical_sessions.py#L327-L329)。若按原样送到 1.0.2 的 [canonical 分发器](https://github.com/NousResearch/hermes-agent/blob/v1.0.2/gateway/session_controls.py#L408-L417)，未知字段会触发 `4001 invalid_params`。这是源码推断，未对旧版实机复现。
- **验收建议。** [1.0.8 的 `runtime.describe`](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/gateway/session_controls.py#L715-L734)列出部分能力和创建参数，不包含完整方法表，也没有通用的 Agent 版本字段。优先依据明确能力，未声明的功能用跨版测试验证；区分方法不可用、参数不支持与网络故障。建议先覆盖 `1.0.2`、`1.0.3`、`1.0.4`、`1.0.8`，分别检查登录、建会话、流式提交、审批、重连恢复和 Live 插话。仅在出现难以用适配层兼容的分歧时引入第二套 Bridge。
