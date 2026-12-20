# Hermes Go：stdio MCP 工具

从本目录启动，Python 3.11+，运行时只依赖标准库。协议为 UTF-8、每行一条 JSON-RPC 消息；`stdout` 只输出 MCP 响应。

```sh
python3 -m hermes_mcp --synthetic
```

`--synthetic` 显式选择进程内合成目标。它适合在没有手机、密钥或供应商账户的机器上验收。生产模式去掉这个参数，设备或供应商缺失时返回错误，不自动切到合成环境。

也可以用标准库打包为单文件，复制到其他目录直接运行。以下命令在 `tools/` 下执行：

```sh
mkdir -p ../dist
python3 -c 'import zipapp; zipapp.create_archive(".", "../dist/hermes-mcp.pyz", main="hermes_mcp.server:main", compressed=True, filter=lambda p: p.parent.name == "hermes_mcp" and p.suffix == ".py")'
python3 ../dist/hermes-mcp.pyz --synthetic
```

### 从终端试用

```sh
python3 -m hermes_mcp --synthetic <<'EOF'
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"smoke","version":"1"}}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"screen","arguments":{"mode":"tree"}}}
EOF
```

### 接入 Hermes Agent

在 `~/.hermes/config.yaml` 的 [`mcp_servers`](https://github.com/NousResearch/hermes-agent/blob/main/apps/docs/content/en/user-guide/features/mcp.md) 下添加以下配置。`cwd` 改为本目录的绝对路径。示例先连接合成目标；接入真设备时删除 `--synthetic` 并传入相应的宿主配置。

```yaml
mcp_servers:
  phone:
    command: python3
    args: ["-m", "hermes_mcp", "--synthetic"]
    cwd: /absolute/path/to/hermes-go/tools
    timeout: 660
    supports_parallel_tool_calls: false
```

### 工具与回执

以 `tools/list` 返回的 `inputSchema` 为准。下表使用服务端原始名字；Hermes 会自动添加服务名前缀，例如 `mcp_phone_screen`。

| 范围 | 名称 |
| --- | --- |
| 应用和系统 | `apps`、`open`、`intent`、`calendar_list`、`notify`、`clipboard`、`android_shell`、`diagnostics` |
| 屏幕与操作 | `screen`、`tap`、`tap_xy`、`type`、`scroll`、`key`、`collect`、`run`、`handoff` |
| 吉祥物 | `mascot`（显示/隐藏、正文自动同步/Live、反问、状态、收起；无手机操控任务时也可主动召唤） |
| 手机助理 | `photos_recent`、`photo_view`、`notify_user`、`recent_notices`、`map_open`、`reminder`、`public_lookup` |
| 媒体任务 | `get_media_result`、`resume_media` |

首个 `content` 块是 JSON 文本：成功为 `{"success":true,"data":{...}}`，工具失败为 `{"success":false,"error":{"code":"...","message":"...","effect":"..."}}`，同时置 `isError`。图片放在额外的 MCP `image` 块中。协议错误由 JSON-RPC `error` 返回。`effect` 为 `possible` 或 `applied` 时不可自动重放写操作。

**截图点击**：用 `screen({"mode":"image"})` 返回的 `observation` 和实际图片像素调用 `tap_xy`。例如原图上 `(42, 36)` 对应 `{"observation":"s7","x":42,"y":36}`，请将 `s7` 换成实际返回值。无需提供元素 ID 或画面文字。`tap` 则传同一份观测里的 `observation` 和元素 `id`。观测失效时应重新查看画面再决定下一步。模型参数中不传会话身份或设备凭据。

### 真机与授权宿主

如果设备上已有兼容 `PhoneBridge` 的宿主，可在 Hermes 的 `env` 中指定 `HERMES_PHONE_BRIDGE_CONFIG`，指向该宿主写入的私有 `bridge.json`。这是本机连接，进程需要能读到该文件并访问同一台设备上的套接字。Python 服务不会启动 APK、开启手机控制或授予 Android 权限。**只有 `hermes/phone` Flutter 通道的 APK 没有这个套接字**，这时需另外提供下面的授权执行器。兼容桥使用原生工具名和参数，保留 Android 侧的审批与截图有效期限制。原生工具只提供文字的场景，`data.text` 保留原始回执，不从文字推断未确认的操作结果。

手机桥握手使用 `hermesPhone: 1`，调用身份放在 `_meta["hermes-go/phone-caller"]`，回合结束使用 `hermes-go/phone-run-end`。独立部署的执行器与 Android 宿主需同步更新。

需要使用自己的设备执行器时，设置 `HERMES_DEVICE_COMMAND` 为 JSON 格式的 argv 数组，例如 `["/absolute/path/to/host"]`。它接管 18 个手机工具和 7 个个人助理工具，不影响媒体查询。每次调用启动一次宿主程序，向其 stdin 写一行 JSON。宿主输出一行 JSON 并退出；需要跨调用保存的观测应由设备持有。

```json
{"name":"notify_user","arguments":{"text":"会议即将开始"}}
```

```json
{"success":true,"data":{"posted":true}}
```

返回图片时在 `data` 同级附加 `image`，格式为 `{"type":"image","mimeType":"image/jpeg","data":"<base64>"}`。失败时使用 `{"success":false,"error":{"code":"PERMISSION_DENIED","message":"设备未授权","effect":"none"}}`。宿主负责用户授权、实际执行、观测范围和取消处理。相册、活动通知和公开信息核验需要实现相应能力的宿主；原有手机桥没有提供这四个入口。

| 宿主设置 | 默认值 |
| --- | --- |
| `HERMES_DEVICE_TIMEOUT` | 660 秒，外部命令的等待时间 |
| `HERMES_DEVICE_MAX_REQUEST`、`HERMES_DEVICE_MAX_RESPONSE` | 外部命令的请求、响应上限分别为 65536、8388608 字节 |
| `HERMES_PHONE_BRIDGE_CONFIG` | `/opt/hermes-go/phone/bridge.json`，兼容桥的私有端点配置 |
| `HERMES_PHONE_CONNECT_TIMEOUT_MS`、`HERMES_PHONE_TIMEOUT_MS` | 兼容桥连接与调用上限分别为 3000、660000 毫秒 |

### 提醒投递

配置了 `HERMES_DEVICE_COMMAND` 时，`reminder` 的创建、修改、列出、取消和实际调度都由外部执行器负责。否则使用本机 SQLite，默认放在 `$XDG_STATE_HOME/hermes-mcp/reminders.sqlite3`（未设置时使用 `~/.local/state` 作为状态根目录），可用 `HERMES_REMINDER_STORE` 指定文件。

本机模式下，`scheduled` 表示提醒记录已保存。需要调度器定期从本目录调用 `python3 -m hermes_mcp.backend --deliver-reminders`，使用同一个数据库和有权发送通知的宿主。该命令检查到期记录并尝试投递，MCP 进程自身不常驻轮询提醒。

### 媒体任务

`get_media_result` 单次查询；`resume_media` 轮询已有任务，不创建或取消供应商任务。传入的是供应商提交回执里的 `task_id`，不是本地进程号、`job_id` 或旧恢复标识 `rid`。查询端无法找回生成端未记录的 ID。

以 Ark 为例，在 `mcp_servers.phone` 下设置 `env`。换成实际任务 ID 和可写的绝对目录，密钥从宿主环境传入：

```yaml
    env:
      HERMES_MEDIA_ARK_API_KEY: "${HERMES_MEDIA_ARK_API_KEY}"
      HERMES_MEDIA_ALLOWED_TASKS: "ark:your-task-id"
      HERMES_MEDIA_DOWNLOAD_DIR: /absolute/path/to/media
```

阿里云任务使用 `aliyun` 和 `HERMES_MEDIA_ALIYUN_API_KEY`。只配置需要的供应商。`HERMES_MEDIA_ALLOWED_TASKS` 是以逗号分隔的 `provider:task_id` 清单，例如 `ark:abc,aliyun:def`。清单由宿主指定，修改后重新启动服务。`HERMES_MEDIA_MAX_DOWNLOAD_BYTES` 默认且最大 300 MiB。查询示例：

```json
{"name":"get_media_result","arguments":{"provider":"ark","task_id":"your-task-id","download":false}}
```

```json
{"name":"resume_media","arguments":{"provider":"ark","task_id":"your-task-id","timeout_ms":120000,"poll_interval_ms":5000,"download":true}}
```

`download` 默认值分别为 `false` 和 `true`。不下载时完成结果可能包含临时签名 URL；下载时使用宿主配置的目录。`timed_out:true` 表示本次等待时间已耗尽，原任务可能仍在运行。工具调用成功与任务完成是两个不同结果，请检查 `data.status`。

### 验收

```sh
python3 -m unittest discover -s tests -v
```

通过标准输入输出验收工具发现、合成调用、反例和畸形输入。合成结果用于检查协议与行为，不能证明真机权限、实际手势或供应商任务可用。

可选的互操作检查使用 `mcp==2.3.0` 和 `jsonschema==4.26.0`（均为 MIT，仅用于测试）。它用官方客户端读取工具目录、验证截图点击，再用独立的 JSON Schema 校验器筛选随机反例，检查生产分发是否拦截。两种运行方式任选其一：

```sh
python3 check_contracts.py
python3 check_contracts.py ../dist/hermes-mcp.pyz
```
