# 远端 Webapp 黑盒测试（手动）

`tooling/test_remote_blackbox.py` 用仓库内真实的 Node Bridge（JSON Lines 公开协议）连接远端 Hermes Webapp，按 Hermes Go 本机行为检查远端适配。测试**默认跳过**，不进入 CI、常规单元测试、Flutter/Gradle 构建或编译；只有显式设置环境变量才会真正联网执行。

## 注入方式和部署

选用 [Hermes 原生插件接口](https://hermesagent.com/docs/developer-guide/plugins/)：服务器用 `ctx.register_tool` 注册同一套手机 schema，模型、工具目录和开关因此共享 `phone` 工具集。仅修改 Bridge 返回的目录或提示词无法给模型提供可执行的 handler。`ctx.request_client` 通过已认证的会话 WebSocket 发送 `plugin.request`，普通对话和 Live 共用这条路径。手机无需开放入站端口，也无需把 `bridge.json` 交给服务器。服务器会收到工具结果，包括可能的屏幕内容；只连接可信服务器。同一会话有多个查看端时由 Hermes 按连接顺序选择一个，不能指定物理设备。

1. 在仓库根目录运行 `python3 -B tooling/package_remote_phone.py dist/remote`，生成 `dist/remote/hermes-phone/`。打包器拒绝覆盖已有目录。将整个目录复制到远端目标 profile 的 `plugins/hermes-phone/`，不要与本机版同名插件混装。
2. 在该 profile 的 `config.yaml` 中将 `hermes-phone` 加入 `plugins.enabled`，保留已有条目，确认 `plugins.disabled` 未禁用它，然后重启 Gateway，新建对话。使用模型、权限和索引对象方法需要将旧插件整体升级到 2.3.0。协议兼容的工具变更可通过更新 App 并重连同步；SDK 或协议升级需同步更新远端插件。
3. Hermes 1.0.4 的 `tools.configure` 可能只识别 TUI 会话。仅默认 profile 的已持有远端会话单独切换 `phone` 且返回 `session not found` 时，Bridge 才改用 profile 级配置；它影响该 profile 的 CLI/GUI。插件在列出和执行时复核显式开关，阻止已缓存的旧 handler 继续执行。已有会话若创建时就不含该工具集，启用后请新建会话。

客户端仅处理已持有会话上的实时 `hermes-phone/phone.call`，复用本机参数校验、手机操控权限及回执转换。重放请求被拒绝，断链后不自动重试可能已执行的操作。

### 注册表和 shared 插入点

手机工具定义以 `tools/hermes_mcp/phone.py` 的 `TOOLS` 为来源。本机安装时生成 `provides_tools`，远端连接时由同一注册表导出模型可见的 Schema。远端包包含插件入口、元数据、`code_bridge.py` 和 `phone_sdk.py`，不携带 `tools.json`。新增手机业务时实现其执行逻辑、加入手机表并补测试即可。

`@hermes/shared` 的 Node `GatewayClient` 用事件通知监听器，多个监听器之间不会按返回值短路。因此在 Bridge 的单个 `request` 入口先交给扩展分发器，未接管的请求再进入原来的审批、澄清等流程。工具发现是另一个方向：每次直连建立后，Bridge 经同一客户端发送 `plugin.hermes-phone.catalog`，在会话创建和恢复前等待同步。远端只接受 `phone_` 命名空间，校验完整清单后按差异注册、替换或注销。同步失败发出 `phone.catalog.unavailable` 通知，普通聊天可继续。

工具目录按 Hermes profile 共享，以最后一次成功同步为准，断线不删除目录；执行仍需当前会话有可用客户端。不同版本手机如需独立目录，请使用不同 profile。已有会话可能缓存模型工具定义，变更后用新会话验证。

### 网关已连接，但找不到 `phone_*` 或 `hermes_phone`

「测试连接」只验证登录和 WebSocket 握手。保存并连接后，在「设置 → 运行时」查看「远端手机工具」：

- 远端没有提供接口时，先在「插件列表」检查当前档案能否看到已启用、无加载错误的 `hermes-phone`。`hermes-mobile-app-connector` 的 `mobile_device` 工具集不提供本项目的 `plugin.hermes-phone.catalog`。安装远端包后重启 Gateway，再让手机重新连接。
- 清单注册成功只表示远端确认了工具数量。检查 `phone` 和 `code_execution` 工具集均已启用，新建会话后让 `execute_code` 执行 `from hermes_phone import phone; print(phone.tools())`。仅在脚本沙箱内测试，服务器普通 Python 解释器里没有这个动态模块。
- 离线黑盒使用临时档案，默认主动安装插件。它验证安装后的调用链，不能代替目标服务器的部署检查。

## 覆盖范围

| 用例 | 检查内容 | 本机行为依据 |
| --- | --- | --- |
| `test_01_phone_tool_definitions_injected_on_remote` | `tools.list` / `tools.show` 与本机安装阶段生成的手机工具清单一致，包含 `phone_apps`，排除 `phone_diagnostics`。 | `runtime/hermes/guest/phone_bootstrap.py`、`tools/hermes_plugin/`、`docs/design/phone-control.md`。 |
| `test_08_catalog_refresh_without_redeploy` | 在隔离 Gateway 替换工具目录，拒绝越界名称，验证重连恢复手机清单。 | 仅离线临时环境运行。 |
| `test_09_execute_code_hermes_phone_returns_phone_apps_receipt` | 官方 `execute_code` 导入 `hermes_phone`，调用一次 `phone.apps()`，校验回执、调用预算计数及合成设备收到的会话身份。 | [Python 调用](phone-control.md#python-原子调用) |
| `test_10_execute_code_hermes_phone_disabled_no_receipt` | 关闭手机工具集后重复执行，必须拒绝且不得向合成手机发出请求，最后恢复启用。 | 同上 |
| `test_02_phone_tool_call_returns_real_device_receipt` | 让远端会话模型调用 `phone_apps`，检查 `tool-call` 结果里的成功回执、设备原文和解析后的真实应用包名；真机模式拒绝离线夹具包名。 | 本机 `phone_apps` 返回 `success/data` 信封和 Android 应用列表；不能只验证模型说了什么。 |
| `test_03_phone_tool_switch_configuration` | 用 `tools.configure` 禁用/启用当前会话的 `phone` 工具集，检查 `changed/unknown`、`tools.list.enabled` 与 `tools.show` 同步变化。 | `runtime/hermes/README.md` 中 `tools.configure` 用法与 `docs/design/phone-control.md` 的本机开关行为。 |
| `test_04_live_settings_persist_and_redact_secret` | `desktop.live.settings.get/set` 默认值、保存、`hasApiKey` 脱敏、私有文件 `0600`、重启 Bridge 后保留且不回显密钥。 | `docs/design/live.md`、`bridge/src/live-settings.ts`、`bridge/test/live-settings.test.ts`。 |
| `test_05_live_delegation_reaches_remote_session` | 配置本机 OpenAI 兼容 Realtime 端点，`desktop.live.start/signal` 协商 SDP，并从实际 `/v1/realtime/calls` multipart 请求中校验 `session.type/model/audio.output.voice` 与 `hermes_delegate` 工具参数；`hermes_delegate` 委托写入远端会话并等待远端助手回复、结果帧和挂断释放；密钥不进事件/日志/请求体。 | `docs/design/live.md`、`bridge/src/live-openai.ts`、`bridge/test/desktop-live-openai.test.ts`。 |
| `test_06_reconnect_restores_remote_session_and_configuration` | 经可断开的 TCP 代理连接远端，强制断链后自动重连、恢复已持有的会话和 Live 设置，再检查 `phone` 工具集仍在且配置未丢。 | `bridge/README.md`、`bridge/test/desktop-runtime.test.ts` 的重连/租约语义。 |
| `test_07_live_delegation_phone_apps_receipt` | 复用 `test_05` 的自定义 Realtime 建连和 Live 委托链路，以及 `test_02` 的 `phone_apps` 回执校验助手；在远端会话中委托模型调用 `phone_apps`，检查 Live 委托回合内的工具回执（真实设备信封、设备原文和包名）并等待 `function_call_output` 回传。 | `docs/design/live.md`、`docs/design/phone-control.md`、`bridge/src/live-openai-wire.ts`。 |

## 前提与运行

1. 准备 **Node.js 24+**，先构建 Bridge 产物（仓库已有依赖锁，不新增依赖）：

   ```sh
   npm ci --prefix bridge
   npm run build --prefix bridge
   ```

2. 准备一个 Hermes v1.0.4 Webapp 监听器，例如：

   ```sh
   HERMES_DASHBOARD_SESSION_TOKEN=<随机长令牌> hermes webapp --host 0.0.0.0 --port 9120 --no-open
   ```

   远端模型需支持工具调用；`test_02` 的默认提示是“只调用 `phone_apps` 查询手机应用列表，不要打开应用”，可用 `HERMES_REMOTE_PROMPT` 覆盖。`phone_apps` 需要手机操控主开关已开启（不需要无障碍授权）。

3. 在仓库根目录显式开启测试；令牌只放环境变量，不要写进命令行、脚本或日志：

   ```sh
   HERMES_REMOTE_BLACKBOX=1 \
   HERMES_REMOTE_URL=http://192.168.1.10:9120 \
   HERMES_REMOTE_TOKEN='<会话令牌>' \
   python3 -B -m unittest discover -s tooling -p 'test_remote_blackbox.py' -v
   ```

   也可指定单个方法：

   ```sh
   HERMES_REMOTE_BLACKBOX=1 HERMES_REMOTE_URL=... HERMES_REMOTE_TOKEN=... \
   python3 -B tooling/test_remote_blackbox.py -v \
     RemoteBlackboxTests.test_01_phone_tool_definitions_injected_on_remote
   ```

环境变量：

| 变量 | 说明 |
| --- | --- |
| `HERMES_REMOTE_BLACKBOX=1` | 唯一总开关；不设置时全部跳过。 |
| `HERMES_REMOTE_URL` | 远端根地址，支持 `http(s)://host[:port][/prefix]` 或 `ws(s)://.../api/ws`；测试自动补 `/api/ws`。 |
| `HERMES_REMOTE_TOKEN` | Webapp 会话令牌；也可已包含在 URL 的 `?token=` 中。 |
| `HERMES_REMOTE_PROFILE` | 可选，连接 Profile，默认 `default`。 |
| `HERMES_REMOTE_PROMPT` | 可选，替换 `test_02` 中让模型调用 `phone_apps` 的提示。 |
| `HERMES_REMOTE_RPC_TIMEOUT`、`HERMES_REMOTE_PROMPT_TIMEOUT` | 可选，RPC/等待模型回合的秒数（默认 45/180）。 |
| `HERMES_BRIDGE_ENTRY`、`HERMES_NODE` | 可选，覆盖 Bridge 产物路径或 Node 可执行文件。 |
| `HERMES_REMOTE_PHONE_FIXTURE=1` | 只在客户端启动假手机桥，断言请求次数、会话身份和夹具包名。**不能**证明真实手机回执。 |

## 真机手动验收步骤

自动化脚本驱动的是测试进程里的 Node Bridge。Android 的 `HermesPhoneEndpoint` 使用应用同 UID 的抽象 Unix socket，普通主机进程读不到设备私有的 `bridge.json`。如果远端适配把手机工具放在客户端连接上，请把测试 Bridge 放到能访问该端点的环境（例如设备 PRoot 内，或用 `HERMES_PHONE_BRIDGE_CONFIG` 指向可访问的真实桥接配置）；如果适配只在 Hermes Go App 连接远端时生效，则按以下手动步骤验证真机回执，并用后面的离线方式验证自动化链路：

1. 安装并启动 Hermes Go，在设置 → 连接选择“服务器”，填写远端地址、用户名和密码，保存并切换；确认网关已连接且手机工具清单已注册。
2. 打开“手机操控”主开关（`phone_apps` 不需要无障碍授权），在对话中发送：“只用 phone_apps 查找系统设置，不要打开任何应用。”确认工具卡片/回复返回真实系统包名（例如 `com.android.settings` 或厂商设置包名），而不是模型编造文字。
3. 关闭“手机操控”主开关后重试同一请求，确认收到明确拒绝（不是成功回执）；再打开开关恢复正常。
4. 在设置 → 运行时（或通过 `tools.configure`/`tools.list`）禁用 `phone` 工具集，确认手机工具从工具目录消失且模型不再调用；再启用确认恢复 `plugin.yaml` 声明的全部 `phone_*` 定义。
5. Live：在 Live 设置页保存一个自定义 OpenAI 兼容提供商（地址、模型、音色、API Key），确认页面只显示“已保存密钥”且不回显 Key；用远端会话开始 Live，委托一句带唯一标记的请求，确认助手回复回到对话且音频/事件正常；挂断后释放会话。不要把真实 Key 贴到 shell 历史或日志里。
6. 重连：保持远端会话和已保存的 Live 设置，短暂断开 Wi‑Fi/移动网络或重启远端 Webapp，确认 Bridge 自动重连、会话自动恢复、Live 设置在重连后仍在且手机工具仍可用；旧连接上的审批/操作不能被沿用。

## 可复现离线验证

### 1. 运行全部十项，再用 `--baseline` 对照

先构建 Bridge。离线脚本在临时 HOME 启动官方 Hermes 1.0.4 Gateway/Webapp、安装上述插件、配置本地合成模型和客户端假桥，自动打开黑盒开关，结束后清理临时目录和令牌。默认使用官方工具延迟加载，`--eager` 验证直接调用。

```sh
python3 -B tooling/remote_blackbox_offline.py \
  --python /path/to/hermes-venv/bin/python \
  --hermes-source /path/to/hermes-agent
```

默认应为 10 项通过。追加 `--baseline` 跳过插件部署，预期 `test_08`、`test_09`、`test_10` 因缺少工具集失败，其他用例如下：

- `test_01`、`test_02`、`test_03`、`test_06`、`test_07` 失败，失败点为 `TODO(远端适配)`：`test_01/02/03/06` 停在“远端 `tools.list` 未注入 `phone` 工具集”的断言（`test_06` 会先验证断链重连和会话恢复确实通过）；`test_07` 先走完 Live 委托，再在没有 `phone_apps` 工具调用回执处真实 RED。
- `test_04`、`test_05` 通过，证明 Bridge 的 Live 配置/脱敏/持久化、SDP 协商、远端 Live 委托和挂断链路本身可用。
- 命令退出码为 `1` 是真实 RED，不是测试脚本故障；不要把该命令作为 CI 门禁。

只运行部分用例可加 `--test <方法名>`（可重复）。也可直接运行默认跳过的常规测试确认未误启用：

```sh
python3 -B -m unittest discover -s tooling -p 'test_remote_blackbox.py' -v
```

### 2. 离线夹具（手机协议对端）

夹具模式由客户端 `FakePhoneBridgeServer` 接收实际 `tools/call`。重连测试在恢复后再次发起模型调用。回执固定含 `com.example.fixture`，真机模式拒绝该包名。`--fake-phone-host` 仅用于独立检查旧命令行夹具。

也可单独检查夹具宿主输出：

```sh
printf '%s\n' '{"name":"apps","arguments":{}}' | python3 -B tooling/test_remote_blackbox.py --fake-phone-host
```

## 凭据脱敏与限制

- 令牌和 Live Key 只从环境变量或测试临时文件读取；错误信息、Bridge stderr、事件断言失败信息都经过脱敏替换；测试会扫描 Bridge 原始输出/事件和假 Realtime 请求体，确认密钥未泄露。测试临时目录在结束后删除。
- 真机回执结论必须来自真实手机；离线夹具只验证协议和断言链路。`test_02`、`test_07` 需要远端模型愿意调用工具且具备真实手机工具路由。
- `test_05`、`test_07` 使用本机假 Realtime 端点，不验证远端 GPT-Live 供应商密钥；远端模型仍需可用以产生委托回复。
- `test_06` 的断链代理只转发 TCP 字节以模拟网络中断；若远端前面有严格要求原始 Host 或 TLS 客户端证书的网关，可能需要改用直连远端并手动重启服务来验证重连。
- 当前远端未适配时，禁止通过改断言、加 `skip`/`xfail` 或伪造回执让测试变绿；应等远端适配后让同一批断言真实通过。
