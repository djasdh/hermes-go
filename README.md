# Hermes Go

面向 Android 的 Flutter 基础工程。当前入口用于检查本机手机操控能力；运行和测试都不需要 Agent、模型服务、账号或私有资源包。

## 开发

使用 Flutter 3.47.7（Dart 3.13.5）、JDK 17、Android SDK 36、Node.js 24.22.1 和 Python 3.11+。Linux 可用 `tooling/setup-toolchain.sh` 在用户目录安装工具链，再执行 `source tooling/env.sh`。已有工具链时直接使用 `PATH` 中的命令。

Widget 测试加载真实字体。准备 `NotoSansCJK-{Light,Regular,Bold}.ttc`，设置 `HERMES_TEST_FONT_DIR` 指向所在目录（默认 `/usr/share/fonts/noto-cjk`）。Ubuntu 使用 `fonts-noto-cjk` 和 `fonts-noto-cjk-extra`，目录为 `/usr/share/fonts/opentype/noto`。

在仓库根目录执行：

```sh
npm ci --prefix bridge
cd app
flutter pub get --enforce-lockfile
flutter analyze --no-pub
flutter test --no-pub
cd ..
tooling/build-apk.sh --debug -f arm64
```

ARM64 打包首次下载 [Release 依赖缓存](runtime/hermes/dependencies.lock.json)，以后优先复用本地已校验的文件。更新 Bridge 只重新打包当前 JS。依赖版本、离线用法和缓存发布见[运行时构建说明](runtime/hermes/README.md#release-依赖缓存)。

手机只保留一套随 APK 发布的运行时。启动 Hermes 时自动检查内置归档，内容变化才重新安装；更新成功后清理旧运行时。配置、会话和工作目录单独保存在用户目录。远程模式也使用这套运行时里的 Bridge，服务器上的 Hermes 由服务器端维护。

`-f x64` 用于 x86_64 模拟器，`-f all` 构建两个 ABI。产物在 `app/build/app/outputs/flutter-apk/`。`tooling/dev-run.sh` 用于 ARM64 真机覆盖安装和热重载。未配置 `app/android/key.properties` 时，本地 release 构建使用调试签名。

## 界面：Hermes 对话首页

进入 App 直接是唯一的 **Hermes 对话首页**，不再有独立宠物页或底部 Dock。

- 空会话中央的蓝色吉祥物会眨眼、跟随视线，单击挤压、双击庆祝、拖动后回弹；初始化、启动、连接与恢复会话时按设计稿做原地自转（主体固定、眼睛平视掠过、两侧压扁隐藏并从另一侧回到正前方）。进入对话后它移到顶栏（63dp），并在最新一轮用户消息下方保留 60dp 轮次头像；状态切换会完整播完已开始的最小动作，经标准圆与平视眼睛的中间姿态平滑进入最新状态，展示思考、流式回答、授权、工具与真实活跃子代理等状态；成功结束轻跳后待机，失败或停止不庆祝。已有对话中聚焦、输入或录音时末尾出现预备聚焦头像，旧轮头像 200ms 淡出收起，取消空草稿失焦恢复原位，发送后预备头像移到新用户消息之下、过程摘要与正文之前，历史轮次不占位。Live 页跟随通话状态倾听、说话。
- 底部胶囊输入条直接对话：空闲为胶囊，聚焦 / 输入时展开为卡片，带图片上传、模型选择、语音入口与发送 / 停止按钮；发送后显示用户气泡、复制图标与 locale 时间戳。思考与工具调用收进可展开的过程摘要行，思考面板标题栏保留计时与速率，输入框上方不再显示单独的 `Thinking...` 条。
- 历史、设置、模型、审批、命令、运行时与手机操控都收在顶栏 `⋯` 菜单里。
- **富文本回复**：助手消息支持语法高亮代码块（语言标签、复制、折叠、全屏、行号与自动换行）、LaTeX 公式、离线 Mermaid 图表、GitHub 提示卡片、可折叠内容、防剧透遮罩、荧光笔、上下标、键帽、颜色预览、Emoji 与脚注；点击网页链接会打开系统浏览器。详见 [docs/design/rich-text.md](docs/design/rich-text.md)。
- **智能画布**：`⋯` 菜单开关（默认开启）打开后，模型可用 ` ```hermes-canvas ` 在回答中输出可交互 HTML/SVG 图解，在消息流内联显示为玻璃卡片，并可全屏查看；内容运行在禁外网的沙箱 WebView 中，自动适配莱茵主题。
- **资源库**：`⋯` 菜单「资源库」本地记录所有对话记录与上传文件，支持搜索、只读查看对话、图片预览与本地删除。
- 界面默认使用莱茵橙主题（`AppAccent.rhine`），支持明暗模式和配色预设。吉祥物有独立的蓝色径向渐变和白色眼睛。
- Android 自适应图标、启动屏与悬浮头像使用蓝色吉祥物，主题图标和普通通知使用双眼镂空的单色剪影。

详见 [docs/design/pet-agent.md](docs/design/pet-agent.md)、[docs/design/smart-canvas.md](docs/design/smart-canvas.md)、[docs/design/resource-library.md](docs/design/resource-library.md)。

## 系统数字助理

在 Android 默认应用中将数字助理设为 Hermes Go，通过设备配置的助理手势或按键打开独立的「对话 / Live」页。它沿用主界面的当前会话。点击开始 Live 时才申请麦克风权限；需要当前 Hermes 配置可用的 GPT-Live 凭据。语音委托和回答由 [Desktop Live](docs/design/live.md) 处理。

## 边界

- `app/lib/phone/` 定义任务状态和原生通道契约，`app/lib/ui/phone/` 负责设置和权限入口。`hermes/phone` 发送请求，`hermes/phone/events` 推送状态。状态版本号避免旧查询覆盖新任务，停止操作绑定具体任务 ID。
- `app/android/app/src/main/` 实现 Android 宿主、无障碍服务、本地文字识别、后台操控与用户授权。详见[手机操控基础设施](docs/design/phone-control.md)。
- `app/android/app/src/main/.../phone/mascot/` 提供 Hermes 品牌吉祥物悬浮组件（`phone_mascot` 工具：显示/隐藏、正文自动同步/Live、反问、状态、收起；点按输入、长按隐藏、跟随当前应用主题）；仅主屏操控自动出现，接入当前会话回复/流式/工具进度与授权/反问，详见[吉祥物悬浮组件](docs/design/mascot-overlay.md)。
- `app/test/phone/` 用原生通道替身测试授权、错误降级和状态时序。`app/android/app/src/test/` 覆盖原生逻辑。真实服务连接、读屏以及后台显示需在设备上验证。
- `tooling/` 管理环境、版本号、打包、调试和手机测量数据。`app/tool/` 管理 Flutter 工程内的生成和测试工具。

在仓库根目录运行工具测试；首次执行 Android 测试前，先用上面的命令构建一次 APK，生成本地 Gradle 启动文件。

```sh
python3 -B -m unittest discover -s tooling -p 'test_*.py'
python3 -B -m unittest discover -s app/tool -p 'test_*.py'
cd app/android
./gradlew :app:testArm64DebugUnitTest
```

## 来源与许可

本项目从 [ccch1mneyyy/dsh-Go](https://github.com/ccch1mneyyy/dsh-go) v1.9.2 提取并修改，移除了原 Agent、产品业务与其他平台宿主。代码遵循 [AGPL-3.0](LICENSE)，原生组件及第三方代码说明见 [第三方声明](THIRD_PARTY_NOTICES.md)。
