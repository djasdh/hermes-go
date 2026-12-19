# Android 后台索引验收（CH41–CH52）与契约

本目录是独立设备黑盒运行器与 `androidTest` 探针的测试资料，**不包含生产实现**。
本轮（2026-12-19）只新增测试文件，不启动模拟器、不触碰真机、不修改主仓和生产代码。

## 安全边界

- 运行器必须显式传入 `--serial emulator-XXXX`；不接受空串、不自动枚举设备。
- 序列号不以 `emulator-` 开头时，在发出任何 `adb` 命令前直接 `BLOCKED`。
- preflight 再读取 `ro.kernel.qemu`，不等于 `1` 一律 `BLOCKED`，不安装、不执行 instrumentation。
- 每条 adb 命令都是 `adb -s <serial> ...`，Python 侧只用参数数组、不经过 shell。
- 探针在设备内再次检查 `Build.HARDWARE/FINGERPRINT/PRODUCT/MODEL` 的模拟器特征，非模拟器直接失败。
- 不提供 `--start-emulator`、`--force` 或自动选择设备能力；运行器不会触碰已连接的真机。

## 运行命令

```bash
# 1) 运行器白盒单测（注入假 adb；不占用模拟器、不访问真机）
python3 -B -m unittest tooling.offline_acceptance.test_runner -v

# 2) 本轮可运行的静态 RED（OfflineManagement 尚未合入）
python3 -B tooling/offline_acceptance/contract_red.py

# 3) 明确指定隔离模拟器时才允许执行（本轮未执行，未启动模拟器）
python3 -B tooling/offline_acceptance/runner.py \
  --serial emulator-5582 --cases all \
  --report /tmp/opencode/offline-acceptance-report.json

# 4) 只编译 androidTest Kotlin，不安装、不启动模拟器（本轮已执行）
cd app && /home/umr/flutter-3.47.7/bin/flutter pub get --offline --enforce-lockfile
cd android && ./gradlew :app:compileX64DebugAndroidTestKotlin --offline --console=plain
```

设备构建（后续具备模拟器时执行，本轮未执行）：

```bash
# 构建并安装 x64 Debug APK 与 androidTest APK；只对明确指定的模拟器 serial 安装。
cd app && /home/umr/flutter-3.47.7/bin/flutter build apk --debug --flavor x64
cd android && ./gradlew :app:assembleX64DebugAndroidTest
adb -s emulator-5582 install -r ../build/app/outputs/flutter-apk/app-x64-debug.apk
adb -s emulator-5582 install -r ../build/app/outputs/apk/androidTest/x64/debug/app-x64-debug-androidTest.apk
cd ../.. && python3 -B tooling/offline_acceptance/runner.py --serial emulator-5582 --cases all
```

> 上表为后续命令模板；本轮没有启动模拟器，也没有执行设备安装/运行。

## 被测反射契约

生产类（未来合入）：

```kotlin
package io.github.djasdh.hermes_go.offline
class OfflineManagement(context: Context) {
    fun call(method: String, args: Map<String, Any?>): Map<String, Any?>
}
```

探针通过 `Class.forName`、`getConstructor(Context::class.java)` 与
`getMethod("call", String::class.java, Map::class.java)` 反射调用；缺少类或方法时
测试直接失败（RED），不会跳过。测试根目录固定在

`context.filesDir/offline-acceptance/<offline_token>/{files,cache,no_backup,databases}`，

用 `ContextWrapper` 隔离数据库/文件/模型，不破坏已安装应用的业务数据。阶段一/阶段二
由运行器传入同一个 `offline_token`，从而在真实进程回收后继续读取同一持久化目录。

### 方法清单

`models.list`、`models.info`、`permissions.list`、`index.status`、`index.sync`、
`index.pause`、`index.resume`、`index.rebuild`、`index.clear`、`index.configure`、
`index.failures`、`storage.stats`。

### 字段契约

通用：

- 列表一律放在 `items: List<Map<String, Any?>>`；`index.status` 的来源列表在 `sources`。
- 数值计数/字节数均为非负整数（Kotlin `Int/Long`，探针接受 `Number`）。
- `state` 等枚举值不合法、字段缺失、返回非 `Map` 都直接失败。
- 匿名参数用 `args = emptyMap()`。

#### `models.list` / `models.info`

`models.list` 返回 `items`，模型 id 固定且按此顺序：

`embedding`、`vision`。

每个模型行至少包含：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | String | `embedding` 或 `vision` |
| `available` | Boolean | `true` 当且仅当 `state == "ready"` |
| `state` | String | `ready` / `missing` / `invalid` / `error` |
| `size_bytes` | Long | 模型文件字节数，`>= 0` |

`models.info` 参数 `{"id": "embedding" | "vision"}`，返回与列表行同名的顶层字段，且
`id/available/state/size_bytes` 与 `models.list` 中该行一致。

#### `permissions.list`

返回 `items`，权限 id 固定且按此顺序：

`images`、`videos`、`audio`、`contacts`、`calendar`、`notifications`、`listener`。

每个权限行至少包含：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | String | 上述固定 id |
| `state` | String | `granted` / `partial` / `denied`，必须与系统真实授权一致 |
| `granted` | Boolean | `state != "denied"` |

系统状态映射（Android 13/14+ 媒体部分授权）：

- `images`/`videos`：完整媒体权限为 `granted`；仅 `READ_MEDIA_VISUAL_USER_SELECTED` 为 `partial`；否则 `denied`（Android 12 及以下检查 `READ_EXTERNAL_STORAGE`）。
- `audio`：`READ_MEDIA_AUDIO`，旧版本 `READ_EXTERNAL_STORAGE`。
- `contacts`：`READ_CONTACTS`；`calendar`：`READ_CALENDAR`；`notifications`：`POST_NOTIFICATIONS`（Android 13+）。
- `listener`：`NotificationManager.isNotificationListenerAccessGranted` 对应 `PhoneNotificationListener`（旧版本兼容 `enabled_notification_listeners`）。

#### `index.status`

顶层字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `state` | String | `idle` / `running` / `paused` / `waiting_model` / `permission_denied` / `error` |
| `running` | Boolean | 后台索引是否运行中 |
| `paused` | Boolean | 用户暂停状态；`state == "paused"` 当且仅当 `paused == true` |
| `pending_model` | Boolean | 缺少嵌入模型等待时为 `true`；`state == "waiting_model"` 时必须为 `true` |
| `sources` | List | 固定七行、按序：`image`、`video`、`audio`、`contact`、`calendar`、`notification`、`annotation` |

每个来源行：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | String | 上述固定来源 id（注意单数 `image/contact/...`） |
| `enabled` | Boolean | 是否启用该来源 |
| `state` | String | `idle` / `ready` / `running` / `paused` / `waiting_model` / `permission_denied` / `error` |
| `permission` | String | `granted` / `partial` / `denied` |
| `total` | Long | 已发现来源条目总数，`>= 0` |
| `indexed` | Long | 已完成向量索引条目数，`>= 0` 且 `indexed <= total` |
| `pending` | Long | 待处理条目数，`>= 0` |
| `failed` | Long | 失败条目数，`>= 0` |

来源权限联动（固定）：

| 来源 `sources[].id` | `permissions.list` 权限 id |
| --- | --- |
| `image` | `images` |
| `video` | `videos` |
| `audio` | `audio` |
| `contact` | `contacts` |
| `calendar` | `calendar` |
| `notification` | `listener` |
| `annotation` | 本地标注，无系统权限联动 |

#### 索引控制方法

以下方法返回与 `index.status` 同结构的 Map（含 `sources`）：

- `index.sync(args)`：可选 `sources: List<String>`（来源行 id）、`limit: Int`。启动/继续后台同步；暂停中调用必须保持 `paused == true`，不得暗自解除暂停。
- `index.pause(args={})`：暂停后台工作，返回 `paused == true`、`state == "paused"`。
- `index.resume(args={})`：恢复后台工作，返回 `paused == false`；无模型时保持等待模型而非抛出/伪造完成。
- `index.rebuild(args)`：可选 `sources: List<String>`，清空指定/全部来源索引并重新排队；返回状态快照。
- `index.clear(args={})`：清空索引元数据/向量/进度，**必须保留**来源配置（`enabled_sources`）、模型清单、权限状态、系统原件和通知历史；返回状态快照，其中各来源 `total/indexed/pending/failed` 归零。
- `index.configure(args)`：参数键
  - `enabled_sources: List<String>`（来源行 id）
  - `auto_incremental: Boolean`
  - `batch_size: Int?`
  返回状态快照，并持久化配置（新实例/进程重启后 `sources[].enabled` 保持）。
- `index.failures(args={})`：返回 `items`；每行至少 `source`（来源行 id）、`message`（非空 String）；可选 `at: Long >= 0`、`retryable: Boolean`。

#### `storage.stats`

返回顶层字段（均非负 Long）：

`index_bytes`、`vector_bytes`、`model_bytes`、`cache_bytes`、`total_bytes`，
且 `total_bytes >=` 任一分项。

## CH41–CH52 覆盖矩阵

| 章节 | 探针方法（`OfflineManagementDeviceTest`） | 覆盖点 |
| --- | --- | --- |
| CH41 | `testCh41ModelsContract` | `models.list/info`；id `embedding`/`vision`；`size_bytes`/状态一致性 |
| CH42 | `testCh42PermissionsMatchSystem` | `permissions.list` 七项 id 与系统真实授权逐项对齐 |
| CH43 | `testCh43IndexStatusSources` | `index.status.sources` 固定七行、字段类型、来源权限联动 |
| CH44 | `testCh44SyncPauseResume` | `index.pause/resume/sync` 状态机；暂停期间不得解除暂停 |
| CH45 | `testCh45RebuildClearConfigure` | `index.configure/rebuild/clear`；配置持久化；清空不删系统原件/模型 |
| CH46 | `testCh46FailuresAndStorage` | `index.failures` 列表结构；`storage.stats` 分项与总量 |
| CH47 | `testCh47NoModelWait` | 空模型目录 + 真实 MediaStore 图片；`pending_model/waiting_model`，`indexed=0`，不伪造完成 |
| CH48 | `testCh48HomeStart` → 宿主 `KEYCODE_HOME` → `testCh48HomeVerify` | 真实 Home 后索引状态/进度保持或等待 |
| CH49 | `testCh49LockStart` → 宿主 `KEYCODE_SLEEP`/`KEYCODE_WAKEUP`/`wm dismiss-keyguard` → `testCh49LockVerify` | 真实锁屏/唤醒后的继续与恢复 |
| CH50 | `testCh50ProcessStart` → 宿主 `am kill`（必要时 debug `run-as kill -9`）→ `testCh50ProcessVerify` | 真实进程回收（阶段二断言 PID 变化）、断点不丢失、自动恢复 |
| CH51 | `testCh51PermissionStep` 五次（宿主 `pm revoke/grant` 切换 `READ_MEDIA_IMAGES`、`READ_CONTACTS`） | 权限拒绝/授予/撤销联动 `permissions.list`/`index.status`，并恢复原授权 |
| CH52 | `testCh52AutoIncremental` | 新增真实 MediaStore 图片后不调用 `sync`，自动增量发现/队列更新；无模型仍等待 |

说明：

- CH47–CH52 的 MediaStore 夹具在探针内真实写入并在 `finally` 删除；不使用硬编码返回或模拟证据。
- 无模型时测试不伪造向量索引；有模型时同一断言分支要求索引真实进展（`indexed >= 1`）。模型缺失时的“等待模型”本身是设计要求。
- CH48–CH50 需要宿主前置授予 `READ_MEDIA_IMAGES` 以发现夹具；运行器会快照原权限并在结束后恢复。
- CH51 运行器在 `finally` 恢复所有被改动的运行时权限；无法读取权限原状态时直接 `BLOCKED`，不猜测。
- 运行器把每一步 adb 命令、退出码、stdout/stderr 与 instrumentation 原始输出写入 JSON 报告；任何缺失/超时/崩溃均记为 FAIL/BLOCKED，绝不补写 PASS。

## 官方资料调研（2026-12-19）

- Android 14 部分照片/视频访问与 `READ_MEDIA_VISUAL_USER_SELECTED`：
  <https://developer.android.com/about/versions/14/changes/partial-photo-video-access>
- MediaStore 共享媒体访问与权限：
  <https://developer.android.com/training/data-storage/shared/media>
- `NotificationListenerService` 必须在 `onListenerConnected()` 后操作，`getActiveNotifications` 只返回活动通知、不能恢复已划掉历史：
  <https://developer.android.com/reference/android/service/notification/NotificationListenerService>
- Doze / App Standby 与测试建议：
  <https://developer.android.com/training/monitoring-device-state/doze-standby>
- 后台工作（WorkManager 为持久后台工作推荐方案；进程死亡/重启后继续）：
  <https://developer.android.com/develop/background-work>
- Activity/进程生命周期与后台限制：
  <https://developer.android.com/guide/components/activities/process-lifecycle>
- adb `am`（含 `am kill` / `am instrument`）：
  <https://developer.android.com/tools/adb>
