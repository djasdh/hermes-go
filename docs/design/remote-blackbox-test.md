# 远端 Webapp 黑盒测试（手动）

`tooling/test_remote_blackbox.py` 用仓库内真实的 Node Bridge（JSON Lines 公开协议）连接远端 Hermes Webapp，按 Hermes Go 本机行为检查远端适配。测试**默认跳过**，不进入 CI、常规单元测试、Flutter/Gradle 构建或编译；只有显式设置环境变量才会真正联网执行。

当前官方远端 Webapp 尚未适配手机工具注入，所以手机工具相关用例会真实 RED（断言失败），不是 `xfail`、`expectedFailure` 或伪造失败；Live/重连等已有链路仍会按真实结果通过或失败。

## 覆盖范围

| 用例 | 检查内容 | 本机行为依据 |
| --- | --- | --- |
| `test_01_phone_tool_definitions_injected_on_remote` | `tools.list` / `tools.show` 注入 `phone` 工具集，包含与运行时仓库 `tools/hermes_plugin/plugin.yaml` 声明一致的全部 `phone_*` 工具（以该清单为单一基准，不硬编码名称或数量）且不含 `phone_diagnostics`；清单解析为空或遗漏 `phone_apps` 时测试直接失败。 | `runtime/hermes/guest/phone_bootstrap.py`、`tools/hermes_plugin/`、`docs/design/phone-control.md`。 |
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
| `HERMES_REMOTE_PHONE_FIXTURE=1` | 离线夹具标记：测试会在本地 Node Bridge 进程设置 `HERMES_PHONE_BRIDGE_CONFIG` 与 `HERMES_DEVICE_COMMAND`，但手机工具在远端 Hermes Python 插件中读取这两个变量，测试进程无法代设；必须由远端进程自行指向本文件提供的假手机对端才生效。**不能**证明真实手机回执。 |

## 真机手动验收步骤

自动化脚本驱动的是测试进程里的 Node Bridge。Android 的 `HermesPhoneEndpoint` 使用应用同 UID 的抽象 Unix socket，普通主机进程读不到设备私有的 `bridge.json`。如果远端适配把手机工具放在客户端连接上，请把测试 Bridge 放到能访问该端点的环境（例如设备 PRoot 内，或用 `HERMES_PHONE_BRIDGE_CONFIG` 指向可访问的真实桥接配置）；如果适配只在 Hermes Go App 连接远端时生效，则按以下手动步骤验证真机回执，并用后面的离线方式验证自动化链路：

1. 安装并启动 Hermes Go，在设置 → 连接选择“服务器”，填远端地址和令牌；确认状态显示远端已连接。
2. 打开“手机操控”主开关（`phone_apps` 不需要无障碍授权），在对话中发送：“只用 phone_apps 查找系统设置，不要打开任何应用。”确认工具卡片/回复返回真实系统包名（例如 `com.android.settings` 或厂商设置包名），而不是模型编造文字。
3. 关闭“手机操控”主开关后重试同一请求，确认收到明确拒绝（不是成功回执）；再打开开关恢复正常。
4. 在设置 → 运行时（或通过 `tools.configure`/`tools.list`）禁用 `phone` 工具集，确认手机工具从工具目录消失且模型不再调用；再启用确认恢复 `plugin.yaml` 声明的全部 `phone_*` 定义。
5. Live：在 Live 设置页保存一个自定义 OpenAI 兼容提供商（地址、模型、音色、API Key），确认页面只显示“已保存密钥”且不回显 Key；用远端会话开始 Live，委托一句带唯一标记的请求，确认助手回复回到对话且音频/事件正常；挂断后释放会话。不要把真实 Key 贴到 shell 历史或日志里。
6. 重连：保持远端会话和已保存的 Live 设置，短暂断开 Wi‑Fi/移动网络或重启远端 Webapp，确认 Bridge 自动重连、会话自动恢复、Live 设置在重连后仍在且手机工具仍可用；旧连接上的审批/操作不能被沿用。

## 可复现离线验证

### 1. 验证“未适配远端”的真实 RED

仓库提供 `tooling/remote_blackbox_offline.py`：在临时目录启动一份**未适配的官方 Hermes 1.0.4 Gateway/Webapp**，配置本地合成 OpenAI 兼容模型，再运行本测试文件。它不写真实 HOME、不访问外网，结束后清理临时目录和令牌。

```sh
python3 -B tooling/remote_blackbox_offline.py \
  --python /path/to/hermes-venv/bin/python \
  --hermes-source /path/to/hermes-agent
```

在未适配远端上的可复现预期：

- `test_01`、`test_02`、`test_03`、`test_06`、`test_07` 失败，失败点为 `TODO(远端适配)`：`test_01/02/03/06` 停在“远端 `tools.list` 未注入 `phone` 工具集”的断言（`test_06` 会先验证断链重连和会话恢复确实通过）；`test_07` 先走完 Live 委托，再在没有 `phone_apps` 工具调用回执处真实 RED。
- `test_04`、`test_05` 通过，证明 Bridge 的 Live 配置/脱敏/持久化、SDP 协商、远端 Live 委托和挂断链路本身可用。
- 命令退出码为 `1` 是真实 RED，不是测试脚本故障；不要把该命令作为 CI 门禁。

只运行部分用例可加 `--test <方法名>`（可重复）。也可直接运行默认跳过的常规测试确认未误启用：

```sh
python3 -B -m unittest discover -s tooling -p 'test_remote_blackbox.py' -v
```

### 2. 离线夹具（手机协议对端）

在远端已具备手机工具注入能力的环境，且远端 Hermes 进程以 `HERMES_DEVICE_COMMAND`（指向本文件的 `--fake-phone-host`）或 `HERMES_PHONE_BRIDGE_CONFIG`（指向可达的假桥）启动时，可设置 `HERMES_REMOTE_PHONE_FIXTURE=1` 运行全部用例，验证工具定义、调用转发、回执解析、开关配置、Live 和重连的完整测试逻辑。注意测试为本地 Node Bridge 设置的同名环境变量**不会**传给远端 Hermes，不能替代远端进程自己的配置；`--fake-phone-host` 与 `FakePhoneBridgeServer` 只提供协议对端，是否可达取决于远端环境。夹具回执固定含 `com.example.fixture`，真机模式会拒绝它，避免把离线夹具误报为真机验收。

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
