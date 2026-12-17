# Hermes Android 实时活动与 Desktop 联调

## 边界

协议基线为 `third_party/hermes-shared/NOTICE.md` 锁定的 `NousResearch/hermes-agent@446e305f`（MIT）。Bridge 继续直接使用 `@hermes/shared` 的 `GatewayClient`。通知对象的基线是同一提交的 `apps/desktop/electron/notification-types.ts`，属于 Desktop 的应用层，不能当成 Gateway RPC 参数。

`HermesRuntimeController` 把 `connection.state` 和 `desktop.changed` 交给 Android 主线程上的 `HermesNotifications`。它与 `HermesRuntimeService` 同寿命，独立于 Flutter 页面的创建与销毁。`HermesCoordinator` 按连接 epoch、Profile 和会话合并 Node 的版本化状态，漏帧用 `desktop.state` 补齐，再组合 `PhoneControl` 的快照。系统通知 4712 展示当前活动，优先级依次为待处理问题、活动回合、最近完成的回合；4711 是运行时前台服务。通知的停止任务和停止运行时有不同的作用域。

## 数据契约

保留 `HermesNotification` 的 `title`、`body`、`kind`、`sessionId`、`silent`、`actions[{id,text,activate?}]` 等字段。`HermesExtensions.desktop()` 可投影为原始 Desktop 结构。界面按钮 ID 只能选择本机为该次展示绑定的操作，不允许从扩展数据或按钮文本执行任意 RPC。

以下是本项目在 Android 适配边界定义的**可选**扩展，供隔离开发后联调；没有修改上游生成文件。注册表通过 `register` 注册命名空间、版本和验证器，`capabilities` 返回支持的版本，`extend` 检查冲突，`read` 忽略未知命名空间、损坏数据和未知版本。转发未知命名空间时保留其 JSON 数据。

```json
{
  "title": "Hermes Go · 操控中 · 主屏 · 计算器",
  "body": "正在核对计算结果",
  "sessionId": "example",
  "silent": true,
  "actions": [{"id":"pause","text":"暂停"},{"id":"stop","text":"停止操作"}],
  "extensions": {
    "hermes-go.phone": {"version":1,"data":{"taskId":41,"screen":"main","paused":false,"app":"计算器","statusRevision":10}},
    "hermes-go.android.live-update": {"version":1,"data":{"shortText":"操控中","ongoing":true,"promote":true,"startedAt":1797330000000}}
  }
}
```

`startedAt` 为 Unix 毫秒，`percent` 为可选的工具进度数据。通知按 `title`、`body`、`shortText` 和 `actions` 的原文和顺序展示，不把 `percent` 映射为进度条、进度环或下载分类。

`promote` 是请求提升的意图，最终是否提升由系统决定。Android 16 起使用 AndroidX Core 1.17.0（Apache-2.0）请求 [Live Updates](https://developer.android.com/develop/ui/views/notifications/live-update)。普通消息只更新通知；执行工具、操控手机、等待用户处理时请求提升。无提升能力时保留标准通知、按钮与内联回复。用户从聊天页铃铛进入通知或实时活动授权设置。划掉后本轮不重复发布。

## 吉祥物气泡与授权/反问

Android 无障碍服务连接时，`HermesNotifications` 还把当前显示会话的最近回复、流式文本与工具进度
同步给吉祥物悬浮组件（`PhoneRegistry.mascotHost`）：内容变化才刷新，新内容覆盖旧内容，
最后更新 5 秒后只在吉祥物保留头像的情况下隐藏气泡，点按可回看。会话授权/反问优先展示在吉祥物卡片，
复用本文件所述的通知动作限制、校验与 `desktop.answer` 回执/epoch 隔离；系统通知继续作为降级与锁屏入口。
实现见 [Hermes 吉祥物悬浮组件](mascot-overlay.md)。

## 回执和隔离

Desktop `src/store/native-notifications.ts` 的 `kind` 在授权、反问、完成、失败时分别为 `approval`、`input`、`turnDone`、`turnError`，仅进行态省略。`approve:<请求ID>` 和 `reject:<请求ID>` 映射为 `once` 和 `deny`。Android 系统 Intent 只持有随机票据和动作索引。

| 来源 | 请求 | 回复 |
|---|---|---|
| `state.prompts` | `approval` / `clarify` | `desktop.answer` 携带 `epoch`、`profile`、`session_id`、`execution_generation`、`prompt_id`、`requestId`、`kind` 和 `answer`。Node 按来源选择 canonical RPC 或传输层响应。 |
| 手机控制 | `PhoneControl` 的 `tasks` | 本地重新核对 `sessionId`、任务编号和所有者后调用暂停、恢复、停止或接管 |

单选使用原始选项值；批量问题使用原始 `qid`，多选答案是 JSON 字符串数组。`once/session/always/deny` 取自请求，按 `allow_session`、`allow_permanent`、`smart_denied` 和编辑范围收窄。通知最多显示三个操作。长期授权、完整编辑内容、目录和网络访问范围、复杂反问在聊天页处理。手机授权沿用既有应用、视觉和任务范围，不能借用 Agent 会话授权跳过手机确认。

流式 `turn_id/segment/offset` 用于 UTF-16 增量去重，不能用来推断手机任务 `runId`。`authority_epoch/execution_generation`、`replay_epoch/seq` 分别隔离执行者和回放。`*.settled`、`request.cancel`、终态及服务关闭撤销旧操作。连接恢复和 `session.replay_gap` 使用 `session.resume` 恢复 `prompts`；`open_requests` 的重投由官方客户端处理。应用内和系统通知共用请求对象和回执路由。

## 非真机复现

准备已启动、已解锁的 x86_64 Android 模拟器和工程 Android/Flutter 工具链，运行：

```sh
tooling/test-hermes-notifications.sh emulator-5580
adb -s emulator-5580 logcat -d -s HermesNativeTest:I
```

脚本校验模拟器身份，构建并安装 x64 Debug 和测试包，为模拟器授予普通通知权限。JVM 合成样本在 `app/android/app/src/test/resources/hermes/`。固定种子序列 fuzz 覆盖 4 × 2,400 步及两次 700 步确定性回放。设备测试模拟 JSON Lines 对端，经生产解析器、协调器、原生通知、系统 PendingIntent 和 RemoteInput 回到模拟 RPC；另有 512 组固定种子原生 Notification/Parcel 往返。错误报告包含种子和步骤。日志分别记录 `allowed`、`eligible`、`promoted` 和 `chip`，不要将收到通知等同于系统已提升。
