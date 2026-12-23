# Hermes Go 本地运行时（P0-2 / P0-3）

Kotlin 侧的 `HermesRuntimeService` / `HermesRuntimeController` 负责托管一个
PRoot 进程；该进程内运行 Node Bridge（`bridge.cjs`）。本机模式通过官方
`hermes gateway attach` 连接或启动本地 Gateway，远程模式用已保存的登录会话换票连接服务器。

## 单运行时更新

Android 只运行当前 APK 内置的版本。发布时在 `bridge/runtime.json` 和依赖锁文件中固定经过验证的上游版本，
随 APK 一起更新。启动时按归档摘要和安装完整性判断是否需要更新；即使 Bridge 能力清单没有变化，
只要归档变化也会更新。归档相同时跳过解压，并清理之前积累的托管旧版本。

安装时先在临时目录解压、校验，成功后原子更新 `current` 再清理旧环境。安装失败保留原环境并报告错误，
下次启动重试。`versions/<id>` 是原子替换的内部目录，设置页仅显示当前运行时。`home/` 独立挂载，
清理运行时不涉及其中的配置、会话或工作目录。

## 宿主机目录

```text
files/hermes/
├── runtime/versions/<id>/   当前 Ubuntu rootfs + manifest（Node + Hermes + bridge.cjs）
├── runtime/current          已完成安装的 runtime id，原子替换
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
- `bridgeCall`：转发 `connect`、`desktop.request`、`desktop.state`、`desktop.history`、`desktop.answer` 等；详见 [Bridge v2](../../bridge/README.md)。

状态事件：

```json
{"type":"status","status":{"phase":"running","bridgeReady":true,"connection":"connected", ...}}
{"type":"bridge","event":"connection.state","data":{...}}
```

## 当前阶段边界

- Bridge v2 的客户端会话状态、交互、提交日志、队列和历史由 PRoot 内的 Node 持有。Flutter 与 Android 通知消费相同的 `desktop.changed`。连接、打包版本和能力清单以 `bridge/runtime.json` 为准；归档版本包含 Bridge 内容摘要。
- 需要先把 `bridge/dist/bridge.cjs` 和 Node/Hermes 放入 rootfs 的 guest 路径，
  `HermesRuntimePaths.installed` 才会为 true。
- 设备验证需要 ARM64 真机、PRoot 原生库和已解压的 rootfs；桌面端仍用
  `bridge/scripts/smoke-local.mjs` 验证 Bridge 协议。

## P0-3：构建运行时

`build_runtime.py` 是跨平台的 ARM64 rootfs 构建器：它只下载/解包，不执行
ARM64 代码，因此可以在 Windows/macOS/x86_64 Linux 上构建。

前置：

```text
bridge/src/（`bridge/runtime.json` 声明协议、来源和宿主版本）
bridge/dist/bridge.cjs + bridge/dist/bridge.meta.json（必须由当前 bridge/src 构建）
runtime/hermes/locks/hermes-1.0.4/requirements-linux-arm64.txt
runtime/hermes/locks/hermes-1.0.4/overrides.txt
Python 3.11+；仅从上游重建依赖包需要 uv 0.11.6
```

构建（推荐统一入口，先重打 bridge，再确保 runtime 与当前 bridge 一致）：

```bash
python3 tooling/prepare_runtime.py --abi arm64-v8a
# 或分开执行
node bridge/scripts/build.mjs
python3 runtime/hermes/build_runtime.py --abi arm64-v8a
# 复用已解压的 Hermes 源码
python3 runtime/hermes/build_runtime.py --abi arm64-v8a \
  --hermes-source /path/to/hermes-agent-1.0.4
```

`build_runtime.py` 会直接解析 `bridge/runtime.json` 和
`bridge/package.json`（纯 Python，不需要 Node）：`hostVersion`、`runtime`、
Hermes/shared commit、`nodeMinimumMajor`、`capabilities` 等都从 bridge manifest
自动读取，包版本或 engines 不一致会明确失败。`bridge/dist/bridge.cjs` 若没有
`bridge.meta.json` 或与当前 `bridge/src` 摘要不一致会被判定为过期并拒绝使用。

`--reuse-if-current` 只在 `runtime/out/<abi>/build-stamp.json` 证明 builder、
bridge 源码、bridge 产物、lock 文件和版本全部一致，且 archive/manifest/jniLibs
完整时才跳过；`tooling/prepare_runtime.py`、`tooling/build-apk.sh` 与 Gradle 的
`prepareHeadlessRuntime` 任务都走这一路径。缺失 Bridge 依赖或 lock 文件时会明确报错。

`runtimeVersion` 形如
`p0-3-hermes1.0.4-host0.3.0-node24.22.1-python3.14.11-9cdb169fbc132afb`，末尾是打包后
Bridge SHA-256 的前 16 位。同一宿主版本也能区分 JS 变化。Android 仅允许激活协议 v2 的运行时。

### Release 依赖缓存

[dependencies.lock.json](dependencies.lock.json) 固定每个资产的 Release 标签、文件名和 SHA-256。下载路径为 `runtime/.cache/release/<tag>/<file>`；手工把同名文件放入该目录也可以离线使用。每次使用前核对摘要，发生损坏时重新下载，不回退到浮动版本。

- `hermes-deps-arm64-v8a.zip` 包含 Ubuntu Base 24.04.5、Node.js 24.22.1、Python 3.14.11、Hermes Agent 1.0.4、锁定的 Python 包和四个原生库。`base.xz` 是 tar 前缀，不含 Bridge 或结束块。打包时添加只含当前 Bridge 和 tar 结束块的第二段 XZ 流，Android 的 `XZInputStream` 连续读取两段。最终归档仍校验完整 SHA-256。普通构建不需要解压到构建机的 `rootfs/`。
- `flutter-kotlin-maven.zip` 提供 Flutter 3.44.8 使用的 Gradle 9.3.1 Kotlin DSL 6.4.2 插件依赖（Kotlin 2.2.21）。CI 执行 `python3 tooling/kotlin_cache.py` 解包并加载 `tooling/kotlin-cache.init.gradle`。本机可设置 `HERMES_KOTLIN_MAVEN=$PWD/runtime/.cache/kotlin-maven` 后在 `app/android` 运行 `./gradlew -I ../../tooling/kotlin-cache.init.gradle :gradle:buildEnvironment --offline`。其他 Gradle、npm 和 Pub 依赖使用各自的 CI 缓存。

刷新依赖时先更新版本与锁文件。使用独立输出目录从上游构建，确认版本、许可及对应源码，再生成新资产：

```sh
node bridge/scripts/build.mjs
python3 runtime/hermes/build_runtime.py --from-source --out runtime/.cache/source-build
python3 runtime/hermes/dependency_cache.py runtime/.cache/source-build/arm64-v8a runtime/.cache/hermes-deps-arm64-v8a.zip
# 使用已完成 Flutter 构建的 Gradle 缓存；只读取指定版本的 Maven 模块
python3 tooling/kotlin_cache.py --pack runtime/.cache/flutter-kotlin-maven.zip --license /path/to/Apache-2.0.txt
```

将新标签、文件名和脚本打印的摘要写入 `dependencies.lock.json`，用新标签发布依赖包、对应源码、许可和 `SHA256SUMS`，保留旧资产供历史提交复用。仅修改 Bridge 不需要发布新缓存。

### 产物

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

`runtime/out`、`bridge/dist` 均在 `.gitignore` 中，不提交仓库。CI 中 APK 任务会先
`npm ci` 安装 Bridge 依赖并恢复 Release 缓存，然后由 `tooling/build-apk.sh` 的 arm64
preflight 按 bridge/src → bridge/dist → runtime archive + manifest 顺序构建。
本地直接执行 `flutter build apk --flavor arm64` 时，Gradle 的
`prepareHeadlessRuntime` 任务执行同一 preflight，因此过期或缺资产会先被修复，
前置依赖缺失则直接失败。

首次点击启动时：

```text
HermesRuntimeController.start
  → HermesRuntimeInstaller.installIfNeeded
  → 解压 assets/runtime/hermes-rootfs-arm64-v8a.tar.xz
  → files/hermes/runtime/versions/<runtimeVersion>/rootfs
  → 原子更新 files/hermes/runtime/current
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

从上游重建依赖包时，通过 `uv pip install --python-platform aarch64-unknown-linux-gnu`
交叉安装；`pillow` 由 `overrides.txt` 固定为 13.0.0，避免 Hermes 的
`browser-harness` 与主项目 Pillow 版本冲突。

## 旧版阶段记录（以下协议、产物摘要及设备验证仅对应当时版本）

### P0-3 构建验证（2026-12-16）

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

也就是说第二次启动会识别版本摘要并跳过重复解压。归档会在解包过程中重新计算
SHA-256，摘要不匹配时 staging 目录会被删除且不会切换 current 指针；替换已有版本
时会保留旧目录，提交或激活失败可回滚到旧版本。最终仍需要在 Android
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

## 远程服务器连接

在聊天页打开「更多 → 设置 → 连接」，选择 **本机** 或 **服务器**：

- 本机：`connect {mode:"local"}`，沿用 PRoot 内的 `hermes gateway attach`。
- 服务器：填服务器地址（`http://host:9120`、`https://host/prefix`、
  `wss://…` 或裸 `host:port`）、用户名和密码。公网使用 HTTPS。旧版令牌配置需重新登录。
- 「测试连接」检查密码登录、一次性票据以及 WebSocket 握手，不保存配置、不切换当前聊天。
  成功后可直接「保存并切换」。修改地址、用户名或密码后需要重新验证。

服务器端需启用 Webapp 的密码登录提供方，例如内置 `basic`：

```bash
# ~/.hermes/.env
HERMES_DASHBOARD_BASIC_AUTH_USERNAME=<用户名>
HERMES_DASHBOARD_BASIC_AUTH_PASSWORD_HASH=<密码哈希>
HERMES_DASHBOARD_BASIC_AUTH_SECRET=<稳定的会话签名密钥>
hermes webapp --host 0.0.0.0 --port 9120 --no-open
```

客户端通过 `GET /api/auth/providers` 发现密码登录提供方，向 `POST /auth/password-login`
提交用户名和密码。使用返回的会话 Cookie 调用 `POST /api/auth/ws-ticket`，再以
`hermes-gateway-v1` 和 `hermes-gateway-ticket.<ticket>` 子协议连接 `/api/ws`。
每次重连重新申请票据。反向代理须转发这些路径并支持 WebSocket 升级。

远程模式的测试连接和 Bridge 拨号均发送 Webapp 的 HTTP(S) 同源 `Origin`。本机原生拨号不带该头。
`bridge/runtime.json` 中的 `gateway-remote-cookie-ticket` 表示 Bridge 支持远程换票。排查 `1006` 时可用
`adb logcat -s HermesRuntime:I` 查看握手失败的 HTTP 状态码或网络错误类型。

在 `app/` 下可单独验证真实远端（不保存凭据，不发聊天消息）。通过环境变量提供
`HERMES_TEST_REMOTE_URL`、`HERMES_TEST_REMOTE_USERNAME` 和 `HERMES_TEST_REMOTE_PASSWORD` 后运行：

```bash
flutter test --no-pub test/runtime/hermes_connection_config_test.dart --plain-name '真实远端'
```

原生侧改动：

- `HermesConnectionConfig` 保存服务器地址、用户名、工作目录等配置，使用 Android Keystore
  保护登录会话，不保存密码。会话失效时重新登录；
- `HermesRuntimePlugin` 增加 `getConnectionConfig` / `setConnectionConfig`；
- `HermesRuntimeController.connectWithConfig()` 按模式构造 `connect` 参数，
  配置变更时 `disconnect` → 重新 `connect`；
- 远程模式 `session.create` 不传 `cwd`（除非用户显式填写），本机仍默认
  `/root/workspace`。

历史记录（2026-12-16）：重建了 rootfs 资产以带上修复后的 `bridge.cjs`（112.0 MiB，
archiveBytes 117,433,404，sha256
`35f848a7335f9aa0762a96003a87d02132ea88cb096ddff58e72e6a2c65be8af`），
并修复 `ensureInstalled`：此前已安装时直接返回、不比较 `version.json` 的
`archiveSha256`，导致升级 APK 后新的 rootfs 资产不会生效；现在摘要不一致会
重新解压（实测 ~25s），`.hermes` 配置保留。

## 控制 UI：模型 / API Key、历史会话、命令面板、授权（2026-12-16）

对话页不再需要用户手输 slash 命令：底部有模型条和 `＋` 命令面板，右上角有历史会话
和设置入口（设置分「连接 / 模型 / 授权」三页）。控制状态仍全部走官方 Gateway RPC
（本机 PRoot 与远程服务器共用一套）。实现文件：

- `app/lib/runtime/hermes_control_models.dart`：RPC 返回值的类型化投影与脱敏（含会话摘要）；
- `app/lib/runtime/hermes_chat_controller.dart`：模型、历史会话、命令、审批状态机；
- `app/lib/ui/hermes/hermes_model_sheet.dart`、`hermes_history_sheet.dart`、
  `hermes_command_sheet.dart`、`hermes_settings_sheet.dart`、`hermes_chat_page.dart`。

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

- `＋` 打开底部面板，固定快捷操作：新建会话、历史会话、停止任务、切换模型、压缩上下文、设置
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

### 历史会话

按 Hermes Desktop/TUI 的 canonical Gateway 协议实现，全部走 Gateway RPC，不在本地另建
会话数据库；对话页右上角历史图标或 `＋` 面板的「历史会话」打开历史面板：

- **列表与合并**：canonical 模式下同时拉取
  `session.list {scope:"live", limit:40, picker:true}` 与
  `session.list {scope:"stored", limit:40, picker:true}`，live 在前、按 id 去重后合并。
  当前 live 会话不会被 `scope:"stored"` 返回，因此两步合并是必需的。旧网关不支持
  `scope`/`picker` 时回退到 `session.list {limit:40}` 并在客户端本地过滤。
- **搜索与翻页**：搜索框 300ms 防抖，把标题/ID 查询作为 `query` 传给 stored scope
  （live 行本地过滤）；`next_cursor` 作为 `loadMore` 的 `cursor` 继续翻页，结果按 id
  去重追加。历史面板也支持下拉刷新和加载更多。
- **恢复快照与卡片**：`session.resume` 返回的 `messages` 还原气泡（user/assistant/tool/
  system，跳过 `display_kind:"hidden"`，tool 行保留 name/context/args）；`prompts` 补回
  待处理审批/澄清卡片。`open_requests`（server→client 请求）按 `method:"approval"`/
  `"clarify"` + `params` 解析，保留请求帧 `id` 作为 `bridgeRequestId`，回答走
  `gateway.respond`（clarify 批量问题带 `questions[].qid` 映射）；`request.cancel` 会
  移除对应卡片。canonical 审批/澄清回答分别使用精确参数集
  `approval.respond {session_id, execution_generation, prompt_id, choice}` 与
  `clarify.respond {session_id, execution_generation, prompt_id, answer}`；旧网关
  （`canonical:false`）才回退到旧 `request_id`/`all` 形状。
- **切换与连接恢复**：切换会话前会沿用 TUI/Desktop 的 `adoptAttachment` 行为，用
  `session.detach {session_id, subscription_id, end_reason:"tui_close"}` 释放旧的
  viewer hold（best-effort），旧 runtime id 事件被忽略；被取代的 resume/新建会话响应
  会立即释放它拿到的临时 attachment。连接断开再恢复时，记录
  `_sessionNeedsReattach` 并在重连后按 stored id 自动重新 `session.resume`；旧 runtime
  已不存在时清除陈旧状态并回退到最近会话恢复。静默刷新历史列表保持当前搜索
  `sessionsQuery` 不被清空。
- **自动恢复**：首次连接且当前没有会话时调用 `session.most_recent {}`，有结果则
  `session.resume` 最近会话；请求进行中发送消息/新建会话会先等待这次恢复结束。
  用户点「新建会话」后会在当前连接内抑制自动恢复，避免相同连接保存配置时又把旧会话
  拉回来。
- **重命名**：沿用 TUI/Desktop 的 `session.mutate {operation:"rename"}`，只带
  `expected_revision`，不带 `expected_generation`。当前会话直接提交；非当前 stored
  行先 `session.resume` 读取 revision，再提交 `session.mutate`，最后 `session.detach`
  释放临时 attachment。
- **删除**：canonical 模式按 TUI `useSessionDelete` 流程：先
  `session.resume {session_id}` 获取 `revision`、`execution_generation` 和
  `subscription_id`，再发
  `session.mutate {operation:"delete", expected_revision, expected_generation, payload:{}}`；
  非当前会话删除失败时 `session.detach` 释放临时 attachment；删除当前会话会清空本地
  对话并显示「会话已删除」通知。旧网关回退到 `session.delete`。
- **注意**：canonical `session.list` 的 `scope:"stored"` 只列可恢复历史，当前 live
  会话必须经 live scope 取得；`session.mutate rename` 属 metadata 修改，不要求
  generation fence；delete 属整体 lineage 删除，必须携带两项 fence。

### 图片上传

对话输入区左侧新增「上传图片」按钮（模型条右侧的 `+` 保留为命令面板入口），
支持通过 Hermes 的 canonical 附件协议随消息发送图片：

- **原生选图**：`app/android/.../ChatImagePicker.kt` 通过 `hermes/app` 的
  `pickImages` 方法打开系统照片选择器（Android 13+ 使用 `ACTION_PICK_IMAGES`
  多选并带 `EXTRA_PICK_IMAGES_MAX`，旧系统回退 `ACTION_GET_CONTENT`）；读取后在
  后台线程做 EXIF 旋转、长边限制 2048px、压缩为 JPEG/PNG 字节返回，避免直接
  把相册原图（如 HEIC/超大图）传给 Bridge。
- **待发送托盘**：`app/lib/ui/hermes/hermes_pending_images.dart` 在输入框上方
  展示缩略图、文件名与移除按钮；最多 4 张、单张最多 10 MB，客户端按魔数校验
  PNG / JPEG / GIF / WebP 并规范化文件名。发送期间显示上传中遮罩；新建会话、
  删除当前会话或切换连接会清空待发送图片。
- **发送协议**：`HermesChatController.send` 支持「图片 + 文字」与「仅图片」
  （无文字时使用兜底提示 `看看这张图片里有什么？`）。先 `session.create` /
  当前会话确保已附加，再逐张调用
  `image.attach_bytes {session_id, filename, content_base64}` 获取 `path`/`mime`；
  canonical 连接随后在 `prompt.submit` 中携带
  `attachments:[{path, mime}]`，旧网关不传该字段，沿用 `image.attach_bytes`
  的暂存队列。图片附加失败时保留待发送图片并跳过 `prompt.submit`，提示服务端
  错误原因。
- **气泡与恢复**：乐观用户气泡显示「图片」/「图片 × N」徽标；恢复会话时沿用
  Hermes 返回的 transcript 文本（含 `[Image attached at: ...]` 路径提示）。真机
  实测 `deepseek-flash` 能正确识别上传的几何测试图内容。

### 会话同步、置顶与排队消息（2026-12-17）

继续借鉴 Desktop 的会话控制逻辑：

- **`session.updated` 事件同步**：`_handleGatewayEvent` 在按当前会话过滤事件之前
  先处理全局 `session.updated`，对当前会话单调采纳 revision（旧 receipt 不回退
  标题/版本），并同步历史列表中对应会话的标题、置顶状态；`delete`/`archived`/
  `hidden` 结果会移除本地行。`session.title` 仍作为当前会话重命名首选 RPC，
  失败时回退到 `session.mutate operation=rename`。
- **置顶（`session.mutate operation=sidebar`）**：当前会话直接提交
  `{pinned: bool}`（仅 revision fence，无 generation fence）；非当前 stored 行
  走 `session.resume → session.mutate(sidebar) → session.detach`。控制器把置顶行
  稳定排序到列表前面，历史卡片菜单提供「置顶 / 取消置顶」。网关同样支持
  `sidebar` 的 unread/archived/hidden 字段，但 canonical `session.list` picker
  暂不返回归档/未读列表，移动端暂只暴露置顶。
- **临时草稿会话**：尚无服务端会话时 `hasProvisionalSession` 为真，历史面板在
  「新建会话」下方显示「新会话 · 当前 · 尚未发送消息」草稿行（设备重启/首次安装
  无历史时也会出现）；草稿行可重命名，`renameProvisionalSession` 先
  `session.create` 再调用 `session.title` 即时落库并插入当前列表行，避免空会话
  无法命名。
- **运行中排队消息**：canonical 会话在 `turnRunning` 时发送改为
  `prompt.submit {queued: true}`（支持同时携带图片 `attachments`），对话页在
  运行中且输入框有内容/待发送图片时显示「排队发送」按钮，键盘发送同样走排队；
  排队消息以「排队中」用户气泡和输入框上方的排队条展示，可点 `×` 调用
  `prompt.cancel {session_id, admission_id}` 取消。`session.info` 的 `pending`
  队列增量会同步排队状态并通过 `prompt.receipt` 对账被移除的 admission
  （取消则移除气泡，开始/完成则转为普通消息）；`session.resume` 快照中的
  `pending` 也会还原为排队气泡。新建会话前会 best-effort 取消当前会话排队项
  再 interrupt；旧网关（`canonical == false`）保持运行中不可发送。
- **搜索口径与坏 cursor 恢复**：live 行改用 `matchesPickerQuery`，与 canonical
  stored picker 一致：只匹配标题/ID，并支持去除 `-_. ` 标点后的标题匹配，不再
  用 preview/source/model/cwd 等本地字段产生与 stored 行不一致的结果；`loadMore`
  遇到失效 cursor（`invalid_params` 指向 cursor 等）会自动清空 cursor 并重载第一页。

### 会话导出分享、幂等删除与日期分组（2026-12-17）

- **导出与分享**：历史面板卡片菜单新增「导出」，命令面板新增 `/export`「导出会话」。
  控制器 `exportSession` 调用 canonical `session.export {session_id, format:"md", redact:false}`；
  当前会话直接用 runtime id，非当前 stored 行走 `session.resume → session.export → session.detach`。
  `hermes_share.dart` 通过 `hermes/app` 的 `shareText`（`Intent.ACTION_SEND` + 系统分享面板）
  分享 Markdown，分享不可用时回退到剪贴板并提示；旧网关返回「不支持导出会话」，
  空会话/空内容给出明确错误。
- **幂等删除**：`deleteSession` 把 `not_found`（reason/code 4001/4007/404）视为已删除，
  清理本地行与当前会话状态（当前会话回退到临时草稿并提示「会话已删除」）。
- **运行中删除保护**：非当前行 `running:true` 时直接拒绝并提示
  「会话正在运行，请先停止任务再删除会话」，不触发 `session.resume`。
- **历史分组**：历史列表按「置顶 / 今天 / 昨天 / 7 天内 / 30 天内 / 更早」显示分组标题，
  置顶行单独成组排在前面；卡片菜单的「置顶」与分组标题不再产生歧义。

### Runtime 薄接口（OpenRPC 契约直通，2026-12-17）

上游 Hermes v1.0.4 的 Gateway 契约本身就是机器可读的（`apps/shared/src/gateway-contract.openrpc.json`）。
本轮不再按 UI 功能逐个手写 RPC，而是直接套用这份契约：

- **契约与生成器**：`tooling/contracts/hermes-gateway-v1.0.4.openrpc.json` 固定上游契约副本；
  `tooling/gen_hermes_contract.py` 生成 `app/lib/runtime/hermes_gateway_contract.g.dart`
  （271 个方法、62 个 canonical 方法、21 类 server request、81 个通知，含参数/结果顶层字段与摘要），
  `--check` 与 `tooling/test_gen_hermes_contract.py` 校验生成物未过期。
- **传输门面 `HermesGatewayClient`**（`app/lib/runtime/hermes_gateway_client.dart`）：
  直接包 `HermesRuntimeClient`，提供 `call(method, params)` / `callRaw(method, params, timeout)`
  （`timeoutMs` 透传 Bridge）、`respond` / `respondError`、`notifications` 与 `serverRequests` 流、
  `describe` / `capabilities` / `supports` 能力缓存（旧网关缺 `runtime.describe` 时返回空），
  以及 `hermesRpcCode` / `hermesRpcReason` / `hermesRpcData` 错误提取。
- **域 Facade `HermesRuntimeApi`**（`app/lib/runtime/hermes_runtime_api.dart`）：
  `sessions`、`models`、`profiles`、`config`、`tools`、`commands`、`approvals`、`cron`、`projects`、
  `rollback`、`subagents`、`attachments`、`plugins`、`vault`、`learning`、`info`，全部只是参数映射并返回原始 JSON，
  不复制 Hermes 行为；`plugins.call` 按 `runtime.describe` 的 `plugin-rpc-v1` 能力门控，
  `call` / `callRaw` 作为任意 RPC（含插件命名空间）的兜底入口。Facade 覆盖会话后台/旁问/分支/回滚/附件、
  队列控制（`prompt.replace_queued` / `prompt.resume_queue` / `prompt.steer_queued` / `prompt.resolve_unknown`）、
  `session.control` / `session.control.read`、MCP 全生命周期（增删、测试、状态、API Key、OAuth）、
  定时任务增删改查、项目文件夹、档案资产、文件/PDF/媒体附件、凭证库 vault、学习图谱 learning 等本地基础能力。
- **聊天控制器接入**：`HermesChatController._gatewayRequest` 与 `gateway.respond` 已改走
  `HermesGatewayClient`，原有聊天/历史/排队/审批行为与测试保持不变。
- **运行时能力页**：设置面板新增第 4 个标签「运行时」（`hermes_runtime_page.dart`），
  既展示原始 JSON 探针，也提供直接操作的薄入口：
  - 工具集：读取 `tools.list`，开关调用 `tools.configure enable/disable`（带当前会话 id）；
  - 技能：`skills.manage list/search/install` 与 `skills.reload`；
  - MCP：`mcp.servers.list/add/test/remove`；
  - 定时任务：`cron.manage list/add/pause/resume/remove`（含已暂停任务）；
  - 项目：`projects.list/create/set_active/add_folder/archive/delete`；
  - 配置档案：`profiles.list/describe/create`；
  - 当前会话：`session.branch`、`session.worktrees`、`rollback.list/restore` 检查点、
    `subagent.list/steer/tail/interrupt`；
  - 配置与维护：`config.set`（按 JSON 自动解析布尔/数字/对象/字符串）、`reload.env`、`reload.mcp`；
  - 只读探针：`runtime.describe`、`gateway.capabilities`、`setup.status`、`ping`、`config.show`、
    `usage.bars`、`session.list`、`prompt.history.list`、`plugins.list`、`mcp.servers.status`、`subagent.roster`、
    `vault.list`、`insights.get`、`browser.manage status`；
  - 自定义 RPC：输入任意 OpenRPC 方法名与 JSON 参数直接调用并显示原始返回（带契约参数提示），
    未单独做卡片的 `vault.*`、`learning.*`、`session.worktrees`、插件 RPC 等均可从这里直接使用。

### 验证记录

- `flutter analyze --no-pub`：无问题。
- 全量 Flutter 测试：**803 项全部通过**（薄接口与运行时操作页共 23 项：`hermes_gateway_client_test.dart` 7 项、
  `hermes_runtime_api_test.dart` 7 项、`hermes_gateway_contract_test.dart` 3 项、
  `hermes_runtime_page_test.dart` 6 项）；`tooling/test_gen_hermes_contract.py` 2 项通过。
- Android debug（arm64）薄接口版本：build `2026121700`（versionCode `12170232`），产物
  `app/build/app/outputs/flutter-apk/app-arm64-debug.apk`。Xiaomi Mi 10 Pro（Android 13，本机模式）实测：
  设置面板显示 4 个标签；「运行时」页加载真实 `tools.list`（工具开关列表包含 a2a、bot_room、browser 等
  运行时 toolsets，绑定当前会话时提示“修改当前会话所在档案并重建代理”）；底部「自定义 RPC」以
  `runtime.describe` / `{}` 执行成功，返回真实 `instance_id`、`profile_id: /root/.hermes`、
  `authority_epoch: 5` 与 `plugin-rpc-v1` 等能力列表。
- 批 2 全量 Flutter 测试：**780 项全部通过**（批 2 新增 8 项：`hermes_export_delete_test.dart` 7 项
  覆盖导出当前/非当前会话、空会话与旧网关、删除幂等与运行中拦截；`hermes_history_sheet_test.dart`
  在原有 7 项上补充分组标题断言与导出分享 1 项）。其余批 1 新增/更新 21 项：
  - `test/runtime/hermes_advanced_history_test.dart` 14 项：picker 搜索口径、
    失效 cursor 自动重载、置顶排序与 `sidebar` 变更、`session.updated` 跨会话
    更新与当前 revision 单调采纳、临时草稿与 `session.title` 重命名/回退、运行中
    排队提交/取消/回执对账/快照恢复/带图排队；
  - `test/runtime/hermes_session_summary_test.dart` +3 项：`matchesPickerQuery`；
  - `test/ui/hermes_history_sheet_test.dart` 7 项：新增临时草稿行重命名与置顶菜单；
  - `test/ui/hermes_queued_prompts_test.dart` 1 项：排队条渲染与取消；
  - `test/runtime/hermes_history_test.dart` +1 项：当前会话优先 `session.title`
    及不支持时回退 `session.mutate rename`。
- 图片上传相关 9 项：
  - `test/runtime/hermes_image_attach_test.dart` 8 项：图片格式/大小/数量校验与
    文件名规范化、移除待发送图片、canonical `image.attach_bytes` → `prompt.submit`
    附件顺序与参数、仅图片发送的兜底提示、旧网关不传 `attachments`、附加失败
    保留图片且不提交、新建会话清空待发送图片；
  - `test/ui/hermes_pending_images_test.dart` 1 项：待发送缩略图渲染与移除。
- 历史会话相关新增 37 项：
  - `test/runtime/hermes_history_test.dart` 17 项：canonical live+stored 列表与去重、query/cursor 翻页、旧网关回退、恢复快照与待处理审批、`open_requests`（含 batch clarify→`gateway.respond`）、首次连接自动恢复、新建会话抑制自动恢复、`tui_close` 释放旧 attachment、resume 遇运行中拒绝、stale resume 释放 attachment、重连按 stored id 重新 attach、rename 无 generation fence、非当前会话 attach→rename→detach、delete 双 fence 与失败 detach、当前会话删除重置、带 field 的 `invalid_params` 不误退旧网关及 query 200 字符校验；
  - `test/runtime/hermes_session_summary_test.dart` 15 项：canonical/legacy 会话行解析、显示标题/预览、来源映射（含 `local` → 本机）、时间戳秒/毫秒兼容、搜索匹配（含映射后的来源标签）、`copyWith`；
  - `test/ui/hermes_history_sheet_test.dart` 5 项：列表渲染与「当前」徽标、搜索防抖、点击恢复、菜单重命名、删除确认。
- 既有验证覆盖仍通过：模型/命令/审批解析、`session.mutate` + `profiles.configure` 默认模型流程、Key 不泄露、审批队列与对账、`/new` 旧事件隔离、命令结果/prefill、相同连接保存不丢会话、YOLO 无 scope 等。
- Android debug（arm64）构建成功：批 2 为 build `2026121700`（versionCode `12170110`），已安装到
  Xiaomi Mi 10 Pro（Android 13）并启动到对话页；产物
  `app/build/app/outputs/flutter-apk/app-arm64-debug.apk`（批 1 为 versionCode `12170041`）。
- Windows Hermes v1.0.4 Webapp 探针验证了 `model.options`、`session.mutate`
  `model`/`rename`/`compress preview`、`profiles.configure`、`commands.catalog`、
  `approval.pending`、`config.set approvals.mode` 以及 session YOLO 不传 scope 的返回。
- 真机 OPPO PKB110（build `2026121618`，本机模式）已验证：模型面板加载
  `deepseek/deepseek-chat` + DeepSeek、切换到 `deepseek-v4-pro`（同时设为默认）后
  模型条更新且面板关闭、API Key 服务商搜索/展开/空值校验。
- 真机 OPPO PKB110（build `2026121623`，本机模式）完成历史会话面板回归：
  - 首次连接自动恢复最近会话「友好问候」（6 条消息）；历史面板展示 live+stored 会话、
    「当前」徽标、时间/消息数/来源，`local` 来源显示为「本机」；
  - 搜索 `date` 防抖过滤出 3 条匹配会话，`datezzz` 显示「没有匹配的会话」，点清除按钮
    恢复完整列表；搜索 `local` 时 live 行在本地命中来源字段；
  - 点击另一条会话 `uname -a` 后恢复消息并关闭面板，重新打开历史面板时「当前」徽标
    已移动到该会话；
  - 新建会话并发送一条消息生成持久化临时会话，重命名成功；删除先弹确认框，点「取消」
    保留记录，点「删除」后从列表移除并提示「会话已删除」；
  - 命令面板快捷操作「历史会话」入口可打开同一历史面板；
  - 测试结束后已删除临时会话并恢复「友好问候」。
- 真机 OPPO PKB110（build `2026121700`，本机模式）完成图片上传回归：
  - 输入区左侧「上传图片」按钮打开系统照片选择器，选中测试图后返回并显示
    「待发送图片 · 1/4」缩略图，点「×」可移除；
  - 仅图片发送（无文字）自动使用兜底提示，助手准确描述测试图内容（深蓝背景、
    橙红圆、黄色矩形、底部 `HERMES TEST` 文字）；重启后会话恢复可见用户消息与
    回复；
  - 图片 + 文字（`Describe image please`）发送成功，用户气泡显示「图片」徽标，
    助手同样准确识别图片并回复；测试临时会话已删除并恢复「友好问候」。
- 真机回归（OPPO PKB110 断开后改用全新安装的 Xiaomi Mi 10 Pro，Android 13，
  build `2026121700`，本机模式）：
  - 首次启动完成 rootfs 安装并连接「本机 Hermes · 已连接」；无历史会话时打开
    历史面板显示临时草稿行「新会话 · 当前 · 尚未发送消息」；
  - 通过草稿行菜单重命名为 `draft_title_ok`，`session.title` 成功即时落库，
    面板刷新为「draft_title_ok · 当前 · 刚刚 · App」；
  - 卡片菜单「置顶」调用 `session.mutate sidebar` 成功，行内出现置顶图标，菜单
    切换为「取消置顶」，再次点击可取消；
  - 删除当前会话后历史面板重新回到临时草稿行「新会话」；
  - Mi 10 Pro 为全新安装且未配置 AI 提供方，发送消息会直接返回未连接模型提示，
    因此运行中排队/取消交互未在该机实际触发（已由运行时单元测试覆盖）；测试
    会话已删除，应用停留在干净的临时草稿状态。


