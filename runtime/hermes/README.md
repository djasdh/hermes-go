# Hermes Go 本地运行时（P0-2 / P0-3）

Kotlin 侧的 `HermesRuntimeService` / `HermesRuntimeController` 负责托管一个
PRoot 进程；该进程内运行 Node Bridge（`bridge.cjs`），Bridge 再通过官方
`hermes gateway attach` 连接/启动 Hermes Gateway。

## 宿主机目录

```text
files/hermes/
├── runtime/rootfs/          Ubuntu rootfs（Node + Hermes + bridge.cjs）
├── home/                    -> guest /root
│   ├── .hermes/             HERMES_HOME
│   └── workspace/
├── support/
│   ├── empty/               -> guest /sys/fs/selinux
│   └── shm/                 -> guest /dev/shm
├── logs/                    bridge / runtime 日志
└── ...
cache/hermes-proot/          PROOT_TMP_DIR
```

## Guest 契约

```text
/opt/hermes-go/bin/node              Node.js 可执行文件
/opt/hermes-go/bin/hermes            Hermes CLI（Bridge 调用 gateway attach）
/opt/hermes-go/bridge/bridge.cjs     由 bridge/scripts/build.mjs 生成
/root                                -> files/hermes/home
/root/.hermes                        HERMES_HOME
/root/workspace                      工作目录
```

PRoot argv 由 `HermesCommandBuilder.kt` 生成，使用 APK 的
`nativeLibraryDir/libproot.so`、`libproot-loader.so`，并绑定：

```text
-b files/hermes/home:/root
-b cache/hermes-proot:/tmp
-b files/hermes/support/empty:/sys/fs/selinux
-b files/hermes/support/shm:/dev/shm
```

Bridge 进程的 stdin/stdout 就是 JSON Lines 协议；Kotlin 只做转发和生命周期管理，
不重新实现 Hermes Gateway 协议。

## Flutter 通道

```text
MethodChannel  hermes/runtime
EventChannel   hermes/runtime/events
```

- `getStatus` / `start` / `stop` / `getLogs`
- `bridgeCall`：转发 `connect`、`gateway.request`、`gateway.respond` 等

状态事件：

```json
{"type":"status","status":{"phase":"running","bridgeReady":true,"connection":"connected", ...}}
{"type":"bridge","event":"connection.state","data":{...}}
```

## 当前阶段边界

- P0-2 只实现宿主侧进程托管和通道，不包含 rootfs 打包脚本。
- 需要先把 `bridge/dist/bridge.cjs` 和 Node/Hermes 放入 rootfs 的 guest 路径，
  `HermesRuntimePaths.installed` 才会为 true。
- 设备验证需要 ARM64 真机、PRoot 原生库和已解压的 rootfs；桌面端仍用
  `bridge/scripts/smoke-local.mjs` 验证 Bridge 协议。

## P0-3：构建运行时

`build_runtime.py` 是跨平台的 ARM64 rootfs 构建器：它只下载/解包，不执行
ARM64 代码，因此可以在 Windows/macOS/x86_64 Linux 上构建。

前置：

```text
bridge/dist/bridge.cjs
runtime/hermes/locks/hermes-1.0.4/requirements-linux-arm64.txt
runtime/hermes/locks/hermes-1.0.4/overrides.txt
uv（交叉安装 aarch64 wheels）
```

构建：

```bash
python runtime/hermes/build_runtime.py --abi arm64-v8a
# 或复用已解压的 Hermes 源码
python runtime/hermes/build_runtime.py --abi arm64-v8a \
  --hermes-source /path/to/hermes-agent-1.0.4
```

产物：

```text
runtime/out/arm64-v8a/assets/runtime/hermes-rootfs-arm64-v8a.tar.xz
runtime/out/arm64-v8a/assets/runtime/hermes-manifest.json
runtime/out/arm64-v8a/jniLibs/arm64-v8a/libproot.so
runtime/out/arm64-v8a/jniLibs/arm64-v8a/libproot-loader.so
runtime/out/arm64-v8a/jniLibs/arm64-v8a/libtalloc.so
runtime/out/arm64-v8a/jniLibs/arm64-v8a/libandroid-shmem.so
```

Gradle 的 `arm64` flavor 会把 `runtime/out/arm64-v8a/assets` 和
`runtime/out/arm64-v8a/jniLibs` 加入 APK，并启用
`useLegacyPackaging=true`，让 PRoot 能从 `nativeLibraryDir` 执行。

首次点击启动时：

```text
HermesRuntimeController.start
  → HermesRuntimeInstaller.installIfNeeded
  → 解压 assets/runtime/hermes-rootfs-arm64-v8a.tar.xz
  → files/hermes/runtime/rootfs
  → HermesBridgeProcess (PRoot)
```

根文件系统里的关键内容：

```text
/opt/hermes-go/bin/node
/opt/hermes-go/bin/hermes
/opt/hermes-go/bridge/bridge.cjs
/opt/hermes-go/hermes-agent
/opt/hermes-go/pylib
/opt/hermes-go/python
```

运行时依赖通过 `uv pip install --python-platform aarch64-unknown-linux-gnu`
交叉安装；`pillow` 由 `overrides.txt` 固定为 13.0.0，避免 Hermes 的
`browser-harness` 与主项目 Pillow 版本冲突。

## P0-3 构建验证（2026-12-16）

本机实际构建结果：

```text
archive:       112.0 MiB
uncompressed:  609,334,304 bytes
archive sha256:658bdb142bba4c25497724827cc72e7904a4808bf2eb8dadd58bafa9ec733291
ELF machine:   183 (AArch64) for node / python / proot / talloc / loader
```

Kotlin `HermesRuntimeInstaller` 已用完整 archive 做过 JVM 解压冒烟：

```text
installed=true
paths.installed=true
binary=123377224
python=15226256
bridge=222487
again=false
```

也就是说第二次启动会识别版本摘要并跳过重复解压。最终仍需要在 Android
ARM64 真机上验证 PRoot 执行、Gateway 启动和后台保活。

## P0-3 真机验证（2026-12-16）

设备：OPPO PKB110，Android 16，arm64-v8a。

构建与安装：

```text
flutter build apk --debug --flavor arm64 --target-platform android-arm64
app-arm64-debug.apk ≈ 191 MiB
adb install -r -d app-arm64-debug.apk
```

首次启动（debug intent）：

```bash
adb shell am start -n io.github.djasdh.hermes_go/.MainActivity --ez hermes.start true
```

结果：

```text
files/hermes/runtime/rootfs            557 MB
files/hermes/runtime/version.json      写入成功
libproot.so                            PID 9824
node /opt/hermes-go/bridge/bridge.cjs  PID 9839
python3.14 -m hermes_cli.main gateway  PID 9870
```

Bridge 日志：

```text
state idle -> connecting
attached shared gateway start url=ws://127.0.0.1:44809/api/ws profile=/root/.hermes
state connecting -> connected
local gateway connected: {connected=true, state=connected, canonical=true,
  profileId=/root/.hermes, instanceId=e7415606303844209a9b68a30070066e}
```

同时验证：

- `hermes.stop` 后 PRoot / Node / Python 进程全部退出
- 再次 `hermes.start` 跳过重复解压，重新连接成功
- 按 Home 后 Foreground Service 保持运行，PRoot / Bridge / Gateway 仍在

仍待补齐：通知栏任务状态、Flutter 聊天 UI 的 start/stop 按钮、
安装进度和错误展示。设备测试入口暂时使用 MainActivity 的 debug extra：

```text
--ez hermes.start true
--ez hermes.install true
--ez hermes.stop true
```

## P0-4 真机对话验证（2026-12-16）

Flutter 侧新增 `HermesHomePage`（底部“对话 / 手机”）和
`HermesChatController`，直接复用 Kotlin 的 `hermes/runtime` 通道，不经过
任何自造协议：

```text
session.create  {source: "gui", cwd: "/root/workspace"}
prompt.submit   {session_id, text, submission_id}
```

`submission_id` 是必需的：v1.0.4 的 `SessionControls.submission` 会把多余或
缺失的字段判为 `invalid_params`，报错只返回 `{reason: invalid_params}`。

事件按 `session_id` 过滤后映射成消息：`message.start` / `message.delta` /
`message.complete` → assistant 气泡，`tool.start` / `tool.progress` /
`tool.complete` → 工具卡片，`approval.request` / `clarify.request` 以及
`gateway.server_request` → 审批卡片。

真机结果（`uname -a`）：

```text
user:      uname -a
assistant: Linux localhost 6.6.118-android15-8-gebdfad32d749-ab15099304-4k
           #1 SMP PREEMPT Thu Mar 26 19:01:13 UTC 2026 aarch64 ...
           aarch64 Linux, Android 15 kernel — likely a Termux/proot-style
           environment on an ARM Android device.
tool:      terminal "Linux localhost 6.6.118-..."
```

其余已跑通的交互：

- 多工具回合：写 `hi.py` 并运行，依次出现两个 `terminal` 卡片，第二个输出 `hello`。
- clarify 回环：`clarify.request`（经 `gateway.server_request`）→ 卡片“需要补充信息”
  → 点选 `B` → `gateway.respond` → assistant 继续输出 `You chose B.`，
  `clarify` 卡片完成。
- 停止：长回答流式中点停止按钮，`session.interrupt` 成功，assistant 以
  `Operation interrupted: waiting for model response...` 结束，随后新回合正常。
  `interrupt` 必须带上 `execution_generation`，否则 Gateway 返回
  `stale_generation`；该值来自事件信封的 `execution_generation` 或
  `prompt.submit` 返回值，控制器会持续跟踪。
- 工具结果展示：`tool.complete` 的 `result` 是 JSON 字符串（如
  `{"output": ..., "exit_code": 0, "error": null}`），先解析再只展示 output，
  非零退出码追加 `[exit N]`。
- assistant 文本支持围栏代码块、行内代码和粗体，流式过程中未闭合的围栏按普通
  文本显示。

说明：默认配置下 `rm -rf` 也没有触发 `approval.request`，审批卡片本身与
clarify 共用 `gateway.server_request` → `gateway.respond` 的代码路径，
但审批分支尚未在真机上单独触发过。

### rootfs DNS（关键修复）

PRoot 内的 `/etc/resolv.conf` 与 `/etc/hosts` 是空文件，glibc 会退回到
`127.0.0.1:53`，于是模型调用全部失败：

```text
httpx.ConnectError: [Errno -3] Temporary failure in name resolution
openai.APIConnectionError: Connection error.
```

`HermesRootfsNetwork` 在每次 `start` 前从
`ConnectivityManager.getLinkProperties(activeNetwork).dnsServers` 读取当前
网络（含 VPN/tun）的 DNS，按 IPv4 优先写入 rootfs 的 `/etc/resolv.conf`，
并补上 `hosts`；没有可用地址时回退到 `223.5.5.5 / 119.29.29.29 / 8.8.8.8`。
写入结果会出现在运行日志：

```text
rootfs resolvers: 198.18.0.2, 114.114.114.114, 223.5.5.5
```

### 设备侧配置

`files/hermes/home/.hermes/` 需要 `config.yaml`、`.env`、`auth.json`。
`auth.json` 只保存凭据指纹，真正的 key 必须在 `.env` 里（例如
`DEEPSEEK_API_KEY=...`），否则 Gateway 能启动但无法推理。

## 远程服务器连接（2026-12-16）

对话页右上角的调节图标打开“设置”面板（「连接」/「模型」/「授权」三页）；对话页底部还有模型条与 `＋` 命令按钮。详细控制 UI 见下一节。连接页可选 **本机** 或 **服务器**：

- 本机：`connect {mode:"local"}`，沿用 PRoot 内的 `hermes gateway attach`。
- 服务器：填服务器地址（`http://host:9120`、`https://host/prefix`、
  `wss://…` 或裸 `host:port`）和会话令牌。`resolveGatewayUrl` 会把地址规范化成
  `ws(s)://host[:port][/prefix]/api/ws?token=<token>`，原生侧以
  `connect {mode:"direct", url, protocols: [], profileId, instanceId}` 直拨。

服务器端（Hermes v1.0.4，官方 “Remote machine” 方式）：

```bash
# ~/.hermes/.env
HERMES_DASHBOARD_SESSION_TOKEN=<随机长令牌>
# 非 loopback 绑定会自动启用鉴权门，token 插件随之注册
hermes webapp --host 0.0.0.0 --port 9120 --no-open
```

协议要点：远程 token 网关接受 WebSocket 时不会回显 `hermes-gateway-v1`
子协议，而 Node `ws` 在客户端提供了子协议、服务端却没选时会以
`Server sent no subprotocol` 握手失败（表现为 1006）。因此远程模式显式传
`protocols: []` 表示不带子协议拨号；`DirectAttachProvider` 保留显式空数组，
只有省略 `protocols` 时才默认 `hermes-gateway-v1`。本机 attach grant 自带的
子协议列表（含一次性 ticket）不变。

原生侧改动：

- `HermesConnectionConfig`（`hermes_connection` SharedPreferences）保存
  mode/url/connectUrl/token/cwd/profileId；
- `HermesRuntimePlugin` 增加 `getConnectionConfig` / `setConnectionConfig`；
- `HermesRuntimeController.connectWithConfig()` 按模式构造 `connect` 参数，
  配置变更时 `disconnect` → 重新 `connect`；
- 远程模式 `session.create` 不传 `cwd`（除非用户显式填写），本机仍默认
  `/root/workspace`。

真机验证（2026-12-16）：手机（192.168.31.100）连接 Windows 上
`hermes webapp --host 0.0.0.0 --port 9120`（`token_auth_success`）→
Bridge `connected=true, canonical=true` → 发送 `run hostname`，服务器
terminal 工具返回 `LAPTOP-A083P6KS` 并流式回复；再切回本机后 `run date`
正常。切换时输入 token 只存在应用私有配置里，日志中的连接 URL 已去掉 query。

同一轮重建了 rootfs 资产以带上修复后的 `bridge.cjs`（112.0 MiB，
archiveBytes 117,433,404，sha256
`35f848a7335f9aa0762a96003a87d02132ea88cb096ddff58e72e6a2c65be8af`），
并修复 `ensureInstalled`：此前已安装时直接返回、不比较 `version.json` 的
`archiveSha256`，导致升级 APK 后新的 rootfs 资产不会生效；现在摘要不一致会
重新解压（实测 ~25s），`.hermes` 配置保留。

## 控制 UI：模型 / API Key、命令面板、授权（2026-12-16）

对话页不再需要用户手输 slash 命令：底部有模型条和 `＋` 命令面板，右上角设置分
「连接 / 模型 / 授权」三页。控制状态仍全部走官方 Gateway RPC（本机 PRoot 与远程
服务器共用一套）。实现文件：

- `app/lib/runtime/hermes_control_models.dart`：RPC 返回值的类型化投影与脱敏；
- `app/lib/runtime/hermes_chat_controller.dart`：模型、命令、审批状态机；
- `app/lib/ui/hermes/hermes_model_sheet.dart`、`hermes_command_sheet.dart`、
  `hermes_settings_sheet.dart`、`hermes_chat_page.dart`。

### 模型与 API Key

- 模型条显示当前模型，点开面板时调用
  `model.options {include_unconfigured:true, session_id?}`；已配置服务商展开可选模型，
  未配置的 `api_key` 服务商可搜索、展开并填写 API Key，`oauth`/`aws` 等只提示去
  Hermes 端登录后刷新，不伪造 Key 输入。
- `model.save_key {slug, api_key}` 把 Key 写入**当前连接的 Hermes**（手机 PRoot 或
  服务器 `.hermes/.env`）；Key 只存在于输入框与这次 WS 请求中，不写入 Flutter
  配置、不进日志，失败提示不回显 Key。移除凭据用 `model.disconnect`（二次确认）。
- 切换当前会话模型用 `session.mutate {operation:"model", payload:{model, provider}}`。
  Hermes v1.0.4 canonical owner 会拒绝 `config.set key=model`
  （`use_session_mutation_model`）。控制器维护 `expected_revision` /
  `expected_generation`，遇到 `revision_conflict` / `stale_generation` 自动刷新 fence
  并重试一次；遇到 `confirmation_required` 时弹出价格/风险确认，再用 `confirm` 令牌重试。
- “同时设为默认模型”通过 `profiles.list` 找到默认 profile 后调用
  `profiles.configure {name, model, provider}` 持久化到 `config.yaml`；失败时保留
  会话内切换并提示“仅本次会话”。
- 注意 v1.0.4 中 `model.options` 返回的是规范化模型名（如 `deepseek-v4-pro`），默认
  `deepseek/deepseek-chat` 是别名；切换器的还原值以 `session.mutate` 返回的
  `model/provider` 为准。

### 命令面板

- `＋` 打开底部面板，固定快捷操作：新建会话、停止任务、切换模型、压缩上下文、设置
  会话标题。其余命令来自 `commands.catalog {session_id?}`，按类别折叠并支持搜索；
  过滤 `desktop` 为 `terminal`/`messaging` 的命令和由客户端接管的命令
  （`/new` `/reset` `/stop` `/model` `/compress` `/compact` `/title`
  `/approvals` `/yolo` `/approve` `/deny` 等）。
- 专用映射：`/new` 本地重置会话（旧的 session 事件会被忽略，下一次发送自动
  `session.create`）；`/stop` → `session.interrupt`；`/compress` →
  `session.mutate operation=compress`（v1.0.4 对 `slash.exec /compress` 返回
  `unsupported_command`）；`/title` → `session.mutate operation=rename`（该服务端
  没有 `session.title` 方法）。
- 其余命令按 `commands.catalog` 的 `slash_exec` 元数据选择 `slash.exec` 或
  `command.dispatch`，遇到 `4018` 或 `unsupported_command` 时在两者间回退。返回结果
  统一处理：`exec`/`plugin` 渲染成可折叠命令结果卡；`prefill` 回填输入框；
  `send`/`skill` 用 `message` 提交、用 `display` 作为气泡文本；`alias` 解析目标后
  重跑（最多 4 层）。
- 输入框仍只发送自然语言。以 `/` 开头时会在输入框上方提示使用命令面板；如果命中
  已知命令，直接点发送会被拦截并打开命令面板预填搜索，避免误把 slash 文本当提示词。

### 授权

- 支持两条来源：`gateway.server_request`（`approval.request` / `clarify.request`，
  通过 `gateway.respond` 回复）和 `gateway.event`（`approval.request` /
  `clarify.request`，通过 `approval.respond` / `clarify.respond` 回复）。待处理请求
  进入队列，显示在输入框上方，带命令代码块、描述、path/access、host、工具名、风险
  标记与复制命令按钮。
- 授权按钮由服务端 `choices` 决定：`once` 允许一次、`session` 本会话允许、`always`
  始终允许、`deny` 拒绝；拒绝可展开选填原因。提交中禁用按钮，失败在卡片内显示；
  `approval.settled` / `clarify.settled` / 取消事件只移除匹配 prompt。重连时
  `approval.pending` 补拉未决审批并与本地队列-backed 审批对账，同时发送
  `approval.received` 启动队列计时。
- 设置→授权页：`config.set {key:"approvals.mode", value:"manual|smart|off"}` 写全局
  审批模式；“本会话自动批准（YOLO）”用
  `config.set {session_id, key:"yolo", value:"on|off"}`。**不要传 `scope`**：实测
  v1.0.4 传 `scope` 会走全局 yolo 分支并改写 `approvals.mode`（`off`/`manual`），
  而 session 级 yolo 走 `gateway.session_busy_controls.yolo_config`，不改变全局模式。
  YOLO 在新建会话、切换连接或重启后恢复关闭。`/approve`、`/deny`、`/yolo`、
  `/approvals` 不在命令面板出现，分别由授权卡与设置页提供。

### 验证记录

- `flutter analyze --no-pub`：无问题。
- `HERMES_TEST_FONT_DIR=... flutter test test/runtime/hermes_control_ui_test.dart
  test/runtime/hermes_connection_config_test.dart
  test/runtime/hermes_runtime_status_test.dart`：19 项通过（模型/命令/审批解析、
  `session.mutate` + `profiles.configure` 默认模型流程、Key 不泄露、审批队列与对账、
  `/new` 旧事件隔离、命令结果/prefill、相同连接保存不丢会话、YOLO 无 scope 等）。
- Windows Hermes v1.0.4 Webapp 探针验证了 `model.options`、`session.mutate`
  `model`/`rename`/`compress preview`、`profiles.configure`、`commands.catalog`、
  `approval.pending`、`config.set approvals.mode` 以及 session YOLO 不传 scope 的返回。
- 真机 OPPO PKB110（build `2026121618`，本机模式）已验证：模型面板加载
  `deepseek/deepseek-chat` + DeepSeek、切换到 `deepseek-v4-pro`（同时设为默认）后
  模型条更新且面板关闭、API Key 服务商搜索/展开/空值校验。
- 受测试期间 ADB 断开限制，**命令面板、授权卡片和远程模式的新 UI 尚未完成真机复测**；
  最终已包含 review 修复的 APK 为 build `2026121619`，待设备重新连接后补测。


