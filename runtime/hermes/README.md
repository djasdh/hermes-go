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

对话页右上角的调节图标打开“连接方式”，可选 **本机** 或 **服务器**：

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


