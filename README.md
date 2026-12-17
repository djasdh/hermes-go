# Hermes Go

面向 Android 的 Flutter 基础工程。当前入口用于检查本机手机操控能力；运行和测试都不需要 Agent、模型服务、账号或私有资源包。

## 开发

使用 Flutter 3.44.8（Dart 3.12.2）、JDK 17、Android SDK 36、Node.js 24.22.1 和 Python 3.11+。Linux 可用 `tooling/setup-toolchain.sh` 在用户目录安装工具链，再执行 `source tooling/env.sh`。已有工具链时直接使用 `PATH` 中的命令。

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

`-f x64` 用于 x86_64 模拟器，`-f all` 构建两个 ABI。产物在 `app/build/app/outputs/flutter-apk/`。`tooling/dev-run.sh` 用于 ARM64 真机覆盖安装和热重载。未配置 `app/android/key.properties` 时，本地 release 构建使用调试签名。

## 界面：R-01 宠物 Agent

主界面由三个标签组成：**R-01**（宠物首页）、**对话**（Hermes 聊天）、**手机**（手机操控面板），底部是悬浮玻璃 Dock。

- R-01 是用《明日方舟》特别映像 [莱茵生命_访问] 的视觉语言设计的软体宠物 Agent：眼睛会跟着手指 / 鼠标移动，会眨眼、变形（弧线、＞＜、∞ 标志里的 + 与 −），被摸、被戳、被拖动都有对应物理与触觉反馈。
- 首页输入条先处理宠物自己的小把戏（展示眼睛、换配色、晚安……），其余任务通过 `promptRelay` 直接送进「对话」标签；对话忙碌时宠物进入「思考」环境态。
- 默认配色为新增的 `AppAccent.rhine`（莱茵橙），其余预设仍可在首页右上角 `⋯` 面板里切换；系统暗色即「机密形态」。
- Android 自适应图标（背景 / 前景 / 单色主题图标）、Android 12+ 启动屏与通知小图标都换成了 R-01 的向量资源。

详见 [docs/design/pet-agent.md](docs/design/pet-agent.md)。

## 边界

- `app/lib/phone/` 定义任务状态和原生通道契约，`app/lib/ui/phone/` 负责设置和权限入口。`hermes/phone` 发送请求，`hermes/phone/events` 推送状态。状态版本号避免旧查询覆盖新任务，停止操作绑定具体任务 ID。
- `app/android/app/src/main/` 实现 Android 宿主、无障碍服务、本地文字识别、后台操控与用户授权。详见[手机操控基础设施](docs/design/phone-control.md)。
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
