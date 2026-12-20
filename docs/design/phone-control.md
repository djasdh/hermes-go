# 手机操控基础设施

Flutter 的 `PhonePanel` 通过 `PhoneChannel` 查询和更新本机配置。Android `PhonePlugin` 接收请求，`PhoneControl` 管理用户开关和任务状态。两端通过 `hermes/phone` 和 `hermes/phone/events` 通信。此边界不需要模型或远程会话。

- **授权**：应用开关和系统无障碍授权相互独立。后台显示还需要设备支持和用户选择的连接方式。`testScreen` 只作本机读屏检查，界面只提示结果，不显示或持久化屏幕文字。
- **控制浮层**：主屏操控的暂停、继续、停止和返回应用由吉祥物提供。返回应用前会暂停在主屏执行的任务。Hermes Go 在前台时，会话问题由聊天页显示，手机确认使用应用内对话框。
- **吉祥物**：以现有 Hermes 品牌形象做可组合通用组件（`phone/mascot/`），仅主屏操控自动出现
  （Hermes 退后台仍显示，后台虚拟屏不自动出现），也允许 Agent 无操控时通过 `phone_mascot` 工具主动召唤。
  接入当前会话最近回复、流式文本和工具 Live 进度（最后更新 5 秒后气泡消失，吉祥物保留）；
  点按打开输入框，用消息列表回看当前会话最近消息（支持 Markdown 渲染；主屏操控插话或发送当前 Hermes 会话），长按/输入框可隐藏，浮窗跟随当前应用主题；
  授权与反问优先保持至处理或失效，支持选项/输入/多选，并保留既有校验、回执、隔离与通知降级。
  详见 [Hermes 吉祥物悬浮组件](mascot-overlay.md)。
- **状态**：读取与推送共享 `statusRevision`。过期快照不得覆盖新任务。停止按钮使用显示时的任务 ID，由原生端再次核对。关闭主开关会终止任务并清理相关资源。
- **调度**：[执行计划](phone-runtime.md)由原生解析器与解释器处理。测试数据来自 `app/android/app/src/test/` 的本地驱动和时钟。

验证时先在未授权的模拟器上确认默认关闭、系统设置导航和取消行为。真机再分别验证无障碍服务连接、OCR 开关、后台通道断开及任务停止。JVM 模拟驱动的结果不能证明设备授权成功。

## 本机 Hermes 工具调用

### Python 原子调用

本机插件 1.3.0、远端插件 2.3.0 在 Hermes 1.0.4 的 `execute_code` 内提供以下调用方式。需要同时启用代码执行和手机工具，远端需部署完整新版插件并连接手机。`hermes_phone` 是会话内生成的模块，不是系统 Python 包。

```python
from hermes_phone import phone, PhoneError
import inspect

print(phone.tools())
print(inspect.signature(phone.apps))
print(phone.describe('apps'))
try:
    for keyword in ('设置', '相机'):
        print(keyword, phone.apps(query=keyword))
except PhoneError as exc:
    print(exc.code, exc.message, exc.effect)
```

短名称来自当前注册表去掉 `phone_` 前缀。旧方法使用关键字参数；对象方法可直接传入上一步的资源，图像可在 `images` 中读取。`effect` 为 `possible` 时操作可能已发生。脚本在远端执行时中间数据也会送往远端内核。新注册工具或参数变更后可重置内核或开启新会话刷新函数签名。

Hermes 1.0.4 没有公开的沙箱工具扩展点。`code_bridge.py` 在进程内包装 `_sandbox_tools_for` 和 `generate_hermes_tools_module`，按当前执行上下文取插件持有的注册项与会话授权交集，通过官方 `hermes_tools` RPC 计数和分发。持久套接字对手机操作关闭断线重发。适配依赖该版本内部接口及生成模板，升级 Hermes 时须重跑以下本机黑盒及[远端十项黑盒](remote-blackbox-test.md)。验证范围为本机执行内核和远端 Gateway 上的本地 Python 内核，独立 SSH、Docker 等文件 RPC 后端尚未验收。

```sh
HERMES_OFFLINE_SOURCE="$PWD/runtime/out/arm64-v8a/rootfs/opt/hermes-go/hermes-agent" \
  /path/to/hermes/venv/bin/python -B tooling/phone_code_blackbox.py
```

### 工具注册与部署

相册、视频、表情包、通知、联系人和日历的原子操作及组合示例，见[离线手机对象与调用链](offline-phone-tools.md)。

模型可见的手机工具统一从 `hermes_mcp.phone.TOOLS` 生成。插件安装阶段由 `render_manifest` 写入 `provides_tools`，无需另改 YAML。远端通过同一注册表获取定义并按名称分发，见[远端工具注入与黑盒测试](remote-blackbox-test.md)。

系统通知中的手机控制状态、授权和反问回执见 [Hermes Android 实时活动与 Desktop 联调](hermes-live-updates.md)。

ARM64 构建将 `tools/hermes_plugin`、`tools/hermes_mcp` 的生产分发代码及 `runtime/hermes/guest/phone_bootstrap.py` 打成独立的 `assets/hermes-phone.zip`。已有完整运行时的手机覆盖安装后，重启运行时即可更新插件，无需重新解压 Ubuntu。首次部署将 `hermes-phone` 加入当前配置的 `plugins.enabled`，保留用户已有的禁用项与同名自建插件。

Hermes 通过 `ctx.register_tool()` 注册 `phone` 工具集，默认用于本地 CLI 配置平台（含 GUI 会话）。`phone_*` 直接调用 `Backend.call()`；`tool_execution` 中间件传递会话、回合和调用标识。每个回合有独立的连接及观测缓存。`Device` 通过同 UID、令牌认证的抽象 Unix 套接字调用 `HermesPhoneEndpoint`，再由 `PhoneTaskSessions` 交给 `PhoneCore`。应用内不需要配置 `mcp_servers`，外部 stdio 服务的用法见 [工具说明](../../tools/README.md)。

验收时可在已配置模型的对话中要求“只用 phone_apps 查找系统设置，不要打开”，确认返回真实包名；关闭手机操控后重试应收到明确拒绝。读屏和点击还需用户在系统设置中授权无障碍服务。设备测试 `HermesPhoneEndpointDeviceTest` 在隔离模拟器中验证主开关、应用查询及已结束回合的拒绝行为。
