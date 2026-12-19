# 离线手机对象与调用链

Android 负责访问手机、校验权限和版本、运行本地 CPU 模型、保存索引和执行操作。Agent 自行决定查询、组合、循环、分支和解释结果。手机能力由普通 Hermes 工具和官方 `execute_code` 共用。使用远端 Gateway 时，脚本及其读到的数据会经过已连接的远端；离线推理在手机上完成。

## 在手机上准备离线检索

从首页「更多 → 设置 → 离线」进入：

1. **离线模型**：检索需要 EmbeddingGemma 2 740M；图片描述、文字识别和表情包理解另需 Gemma 4 E2B IT。两者均为 Apache-2.0。可以选择本地文件导入，或点击下载。默认在 5 秒预算内探测候选地址，优先国内来源；自定义 HTTPS 地址也必须提供同一版本的权重。下载或导入时须为临时文件和最终文件预留空间，按目录固定的大小与 SHA-256 校验。参见[下载源实测](../../tooling/offline_sources/README.md)。
2. **来源权限**：按需要授权。部分照片访问只覆盖已选资源；通知监听需在系统设置中开启。授权不足时无法访问的资源不等同于已删除。
3. **检索索引**：选择来源，按需调整自动同步、充电、低电量和温度策略。点击「同步」可主动启动。切换应用或息屏后允许继续建库；系统调度、温度、剩余电量和厂商后台限制可能延后执行。暂停后使用「继续」，重建会重新计算选定来源。
4. **本地存储**：查看分类占用。通知历史、图像标注和临时缓存可以分别清理；模型与索引分别在对应页面管理。

建库时，通知栏中的「Hermes Go 正在建立记忆」显示扫描或整理进度。可直接点「暂停」，再到「检索索引」点「继续」。锁屏和切换应用不会主动暂停建库；请勿在系统设置中强行停止 Hermes Go。若任务运行时看不到提示，请检查系统通知权限及「离线索引」通知渠道。通知用于展示进度，后台执行仍受 Android 调度限制。

```python
from hermes_phone import phone

print(phone.models.info('embedding'))
print(phone.permissions.list().items)
print(phone.index.status())
images = next(s for s in phone.index.sources() if s.id == 'image')
job = images.sync()  # 等价于 phone.index.sync(sources=['image'])
print(job.state)     # 本次回执；再次读取进度须调用 phone.index.status()
```

`job.pause()` 和 `job.resume()` 控制同一个后台任务。`phone.index.failures()` 查询失败记录。`phone.index.rebuild(sources=['image'])` 请求重建。后台任务不依赖当前 Agent 会话存活。

## 从一个对象开始

```python
from hermes_phone import phone, PhoneError
import inspect

print(phone.tools())
print(phone.describe('media'))
print(inspect.signature(phone.video.frame))
for video in phone.media.iter(types=['video'], limit=10):
    try:
        frame = video.frame(position_ms=0)
        print(video.display_name, frame.timestamp_ms, phone.vision.describe(frame).description)
        break
    except PhoneError as exc:
        if exc.code not in ('NOT_FOUND', 'CHANGED'):
            raise
```

`phone.video.frame(video, position_ms=0)` 等价于上述对象调用。读取 `frame.width` 或 `frame['width']` 不发请求。重新读取用 `phone.media.get(frame)`；SDK 自动递归提取资源的 `kind/ref/version`。不要自行构造文件路径、URI 或签名引用。帧和音频片段的 `source_ref` 指向原片；帧使用实际 `timestamp_ms`，音频使用 `[start_ms, end_ms)`。选择视频画面或声音后再调用 `phone.embed(frame)` 或 `phone.embed(video.audio(start_ms=0, end_ms=1000))`。

`page[0]`、切片、`len(page)` 和 `for item in page` 只读当前页。`page.iter()` 按 `next_cursor` 惰性翻页，每次请求占用官方工具预算。`phone.resources.resolve_batch([a, b, a])` 保序，逐项读取 `.ok`、`.resource` 或 `.error`。`PhoneError` 提供 `code/message/effect/details`；`effect == 'possible'` 时先回查实际结果。资源校验的 `exists` 可为 `None`，权限不足不等于删除。

## 原子与预组合工具

普通调用传 `phone_media(action='list', types=['image'])` 对应的参数；Python 调用 `phone.media.list(types=['image'])`。`phone_search` 直接接收 `query`，不带 `action`。`phone_calendar_list` 无 `action` 时保留原日期查询；Python 分组别名为 `calendar`。

| Python 入口 | 操作 |
| --- | --- |
| `models`、`permissions` | `list / info`；`list`。授权及模型安装在手机端操作 |
| `index` | `status / sources / sync / pause / resume / rebuild / failures` |
| `media` | `access / albums / list / images / videos / get / thumbnail / read`，原件读取最多 2 MiB |
| `video`、`audio` | `info / frame / frames / segment / audio`；`tracks / extract / segments`，音频单次区间最多 120 秒 |
| `calendar`、`contacts` | `events / get / attendees / reminders`；`list / get / find_by_email / find_by_phone / photo` |
| `notifications` | `status / active / list / get / stats / delete / prune`。系统监听需要用户授权；历史更新、划掉和清理分别处理 |
| `embedding` | `info / text / image / audio / similarity / batch`。`phone.embed` 为按输入分派的快捷方法 |
| `vectors` | `get / search / count / stats / sync`；自定义集合支持 `upsert / upsert_batch / delete / delete_batch` |
| `resources` | `validate / exists / can_read / resolve / validate_batch / resolve_batch` |
| `vision`、`annotation` | `describe / extract_text / recognize_meme / analyze`；`get / update / delete / reset / rebuild` |
| `search` | 文本、图片、帧、音频片段或向量查询；返回回源对象、分数、匹配模态和覆盖范围 |

```python
for event in phone.calendar.events(start_date='2026-12-19', end_date='2026-12-20').iter():
    for guest in event.attendees().iter():
        if guest.email:
            people = phone.contacts.find_by_email(email=guest.email)
            for person in people:
                print(person.display_name, [p.number for p in person.phones])
```

```python
page = phone.search('窗边的猫', sources=['image'])
print(page.coverage)
if page:
    photo = page[0]
    similar = phone.search(photo, sources=['image'], exclude_ids=[photo.ref])
    vector = phone.embed(photo)
    receipt = phone.vectors.upsert(vector, collection='examples', id='cat')
    print(phone.vectors.search(vector, collection='examples', limit=3).items)
    phone.vectors.delete(receipt)
```

首次统一搜索最多扫描 16 个来源条目。显式 `phone.vectors.sync(sources=['image'], batch_size=16)` 可分批继续，检查 `done`、`coverage` 和 `next_cursor`；发生权限、模型或解码错误时先处理原因。按视频采样参数返回匹配帧或音轨片段，不代表逐帧或完整长音轨覆盖。`vectors.search` 只查询已存向量。系统库回查原件并跳过失效资源。自定义集合由调用方管理，禁止覆盖系统集合。

```python
current = phone.annotation.get(photo)
updated = phone.annotation.update(photo, expected_revision=current.revision,
                                  changes={'tags': ['猫', '等下班']})
print(updated.revision, updated.index_status)
```

版本冲突时重新读取后决定是否修改。`reset` 恢复最近模型基线。缺嵌入模型时标注仍可保存，`pending_model` 表示未建索引；权重就绪后显式 `phone.annotation.rebuild(photo)`。

## 部署与数据

- [插件和执行链](phone-control.md)：本机 1.3.0、[远端](remote-blackbox-test.md) 2.3.0。注册表是 `tools/hermes_mcp/phone.py` 及 `phone_*.py`；`tooling/phone_catalog.py` 在构建时派生 Android 分组目录。远端目录独立携带 `sdk.version=1`，仅为已授权工具生成方法。
- [M01–M10](offline-search-contracts.md)：Android 私有 `files/models/embeddinggemma-2-740m-litert-lm.litertlm` 用于嵌入；同目录 `gemma-4-E2B-it.litertlm` 用于视觉理解。已按这些路径安装的权重可直接复用。
- `phone-vectors.db` 保存 sqlite-vec 精确检索数据及 7 天有效的嵌入引用；`phone-search-index.json` 保存扫描进度。`phone-notifications.db` 保存通知历史，`files/offline/annotations.json` 保存识别基线和显式修正。媒体和联系人回源读取。

## 复现验证

在仓库根目录设置 `HERMES_OFFLINE_SOURCE` 和 `HERMES_OFFLINE_PYTHON` 指向 Hermes 1.0.4 源码和解释器。运行 `python3 -B tooling/phone_chains/run.py --target local --cases all --seed 42 --report local.json`，再将目标换为 `remote`。两者执行同一份 `cases.py`，使用真实官方内核和生产 Device 协议，手机数据及模型由确定性夹具提供。

隔离 Android 36 模拟器安装 x64 Debug 和 androidTest APK，授予相册、联系人、日历读取以及发通知权限。用 `python3 -B tooling/phone_chains/prepare_video.py --serial emulator-5582` 生成三秒钟测试视频。`--target device --serial emulator-5582` 的 CH10、CH11、CH15 是 Android 原生端点子链；未映射的场景报告 BLOCKED。另运行 `PhoneObjectEndpointDeviceTest`、`PeopleActionsDeviceTest`、`NotificationActionsDeviceTest`、`SystemSourcesDeviceTest`、`VectorStoreDeviceTest`。系统通知回调测试需临时授权 `PhoneNotificationListener` 并在测试结束后恢复。真实 CPU 模型质量、ARM64 真机和独立 SSH/Docker 执行后端另行验收。
