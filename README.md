# Hermes Go

面向 Android 的 Flutter 基础工程。当前入口用于检查本机手机操控能力；运行和测试都不需要 Agent、模型服务、账号或私有资源包。

## 开发

使用 Flutter 3.44.8（Dart 3.12.2）、JDK 17、Android SDK 36 和 Python 3。Linux 可用 `tooling/setup-toolchain.sh` 在用户目录安装工具链，再执行 `source tooling/env.sh`。已有工具链时直接使用 `PATH` 中的命令。

Widget 测试加载真实字体。准备 `NotoSansCJK-{Light,Regular,Bold}.ttc`，设置 `HERMES_TEST_FONT_DIR` 指向所在目录（默认 `/usr/share/fonts/noto-cjk`）。Ubuntu 使用 `fonts-noto-cjk` 和 `fonts-noto-cjk-extra`，目录为 `/usr/share/fonts/opentype/noto`。

在仓库根目录执行：

```sh
cd app
flutter pub get --enforce-lockfile
flutter analyze --no-pub
flutter test --no-pub
cd ..
tooling/build-apk.sh --debug -f arm64
```

`-f x64` 用于 x86_64 模拟器，`-f all` 构建两个 ABI。产物在 `app/build/app/outputs/flutter-apk/`。`tooling/dev-run.sh` 用于 ARM64 真机覆盖安装和热重载。未配置 `app/android/key.properties` 时，本地 release 构建使用调试签名。

## 边界

- `app/lib/phone/` 定义任务状态和原生通道契约，`app/lib/ui/phone/` 负责设置和权限入口。`hermes/phone` 发送请求，`hermes/phone/events` 推送状态。状态版本号避免旧查询覆盖新任务，停止操作绑定具体任务 ID。
- `app/android/app/src/main/` 实现 Android 宿主、无障碍服务、本地文字识别、后台操控与用户授权。手机操控由用户主动开启；无障碍授权和 Shizuku 或无线调试连接各自独立。后台能力取决于设备和 Android 版本。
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
