# Hermes 吉祥物悬浮组件

以[蓝色吉祥物](pet-agent.md)作为 Android 原生悬浮头像，
做成不依赖具体会话/操控业务的通用悬浮组件，并同时提供 Agent 可调用的原生工具接口。

## 组件分层

- `phone/mascot/MascotModel.kt`：纯 Kotlin 模型，无 Android 依赖。
  - `MascotFeedState`：气泡内容状态机。新内容总是覆盖旧内容并重新计时；最后更新 5 秒后气泡消失，
    保留 `last` 供输入框预览与回看；`recall` 可重新展示并重新计时；`collapse` 只隐藏气泡。
  - `MascotToolCodec` / `MascotAskSpec`：严格解析 `phone_mascot` 工具参数，逐动作限制字段。
  - `MascotPromptRequest` / `MascotAnswerRules`：授权（按钮）与反问（问题）的统一结构；
    支持选项单选、自由输入、单题多选（答案规范为 JSON 字符串数组）。
- `phone/mascot/MascotAvatarView.kt`：在 52dp 透明窗口内用 Canvas 绘制 44dp 蓝球，独立于桌面图标的安全区。`MascotAvatarArt.kt` 计算呼吸、眨眼、思考、工作、歪头、笑眼与说话轮廓；窗口不可见或系统关闭动画时停帧。
- `MascotMoodState`：授权和反问优先显示等待，工具进度自动显示工作，其他情况使用显式表情。Live 或回复气泡触发说话动画，依据是气泡类型，并非麦克风音量。
- `phone/mascot/MascotOverlay.kt`：窗口/触摸/键盘/倒计时的组合实现。
  - 头像窗口与气泡/卡片窗口分离，均为 `TYPE_ACCESSIBILITY_OVERLAY`，常规不抢焦点。
  - 头像可拖动并吸附左右边缘（复用 `EdgeSnap`），位置持久化在独立偏好文件
    `hermes_mascot_overlay`。
  - 点按头像打开消息输入框：用 `ListView` 展示当前会话最近的可见用户/助手消息（最多 20 条，
    自动滚到最新，支持流式更新），助手消息按 Markdown 渲染（标题、粗斜体、删除线、荧光笔、
    行内/围栏代码、链接、列表、引用、分隔线、表格），用户消息以气泡展示；
    主屏操控中发送为插话，否则发送到当前 Hermes 会话，再次点按收起；
    长按头像或输入框里的「隐藏」直接隐藏吉祥物，输入框也提供「收起」。
  - 浮窗调色板来自 Hermes Go 当前实际主题（`ColorScheme`：明暗模式、强调色与中性色），
    经 `hermes/dynamic_color` 的 `overlay` 方法同步并持久化，主题切换时即时重排；
    `debugDark` 探针仍可强制明暗。
  - 通知按钮和授权/反问按钮统一使用受保护点击：`PromptInputPolicy`（刚出现防误触、注入手势期间、
    被遮挡窗口拒绝）与读屏探索条件；注入手势期间窗口通过 `setPassThrough` 不可触摸，
    截屏期间通过 `setCaptureHidden` 隐藏，窗口根纳入宿主的截图隐藏回执。
  - 仅在输入回答或输入消息时临时去掉 `FLAG_NOT_FOCUSABLE` 并弹出软键盘，提交/取消/销毁时立即恢复；
    输入态窗口贴到安全区上方，避免被键盘遮挡，并让手机操控暂停注入动作。
- `phone/mascot/MascotHost.kt`：宿主接口，把组件与具体来源解耦；`ControlOverlay` 连接无障碍
  服务时注册到 `PhoneRegistry.mascotHost`，断开/销毁时清除并取消待处理项。

## 显示规则

- **前后台切换**：Hermes Go 可见期间收起普通吉祥物和后台屏预览，聊天页处理会话授权和反问。
  退到后台后恢复尚未处理的问题，已回答或手动关闭的问题不重弹。短暂失焦不触发切换。
- **自动出现**：仅主屏操控。`ControlOverlay` 在显示中的主屏任务状态存在、且不是后台虚拟屏
  （`onBackground()`、后台窗口/后台虚拟屏预览均排除）时启用自动显示。
  Hermes Go 退到后台、其他应用在前台时无障碍浮层照常显示；后台虚拟屏任务不自动弹出。
- **Agent 主动召唤**：无手机操控任务时，Agent 可调用 `phone_mascot` 的 `show` /
  `live` / `ask` 主动显示吉祥物或交互；正文随流式/回复/工具进度自动同步，无需额外 `say`
  动作；`hide` 隐藏，`collapse` 收起气泡保留吉祥物。
- **用户主动隐藏**：长按头像，或点按头像打开输入框后按「隐藏」；有待处理授权/反问时保留卡片不隐藏。
- 授权与反问不受自动显示开关限制：有待处理授权/反问时强制显示头像与卡片，处理或失效后按原状态收回。

## 气泡与会话接入

`HermesCoordinator.mascotFeed()` 从当前显示会话投影：
- 流式文本优先，其次是工具进度（`percent` 映射为文字「正在执行工具 · NN%」，不伪造进度条），
  最后是最近一句 Agent 回复；
- `HermesNotifications.render()` 仅在内容签名变化时调用 `publishFeed`，不因无关状态刷新重置 5 秒计时；
- 新内容覆盖旧内容；到期只隐藏气泡，吉祥物保留。点按头像时从任务所属会话读取最近的可见
  用户/助手消息列表（跳过隐藏消息、工具进度、系统消息与空占位，保留 Markdown 原文），
  输入期间列表随会话更新并保持输入内容稳定。暂停、继续、停止和返回应用在输入框中也可用；
- 气泡不自动把隐藏的吉祥物弹出，符合「仅主屏操控自动出现 / 主动召唤」的范围。

**输入框发送路由**：`ControlOverlay` 打开输入框时，如果主屏操控任务仍在显示，发送走该任务的
`TaskControls.interject`（输入期间任务结束时只允许回退到打开时绑定的同一会话）；
否则走 `HermesNotifications.mascotComposer()` → `HermesCoordinator.mascotComposer()`：
- 绑定打开时的当前显示会话、连接 epoch 与回合 token；会话/连接/回合切换或出现待处理授权/反问时
  拒绝旧草稿，发送失败在输入框内提示并保留文本；
- 生成 `desktop.request` 的 `prompt.submit`（带 `epoch`、`session_id`、`profile`、`text`；
  会话仍在执行回合时带 `queued: true`，与对话页排队提交一致）；
- 普通气泡仍按 5 秒消失；授权/反问卡片优先级最高，出现时替换输入框，结束后按原气泡状态恢复。

## 授权与反问

授权（手机确认/接手、引擎审批、会话审批）与反问（Agent 工具反问、会话澄清）优先于普通气泡：
同一时刻只保留一个待处理卡片；其他请求不顶掉未处理卡片，调用方降级到原有通知/卡片路径。

- **手机确认/审批**：前台使用应用内对话框，后台由 `ControlOverlay.showPrompt` 优先用吉祥物卡片展示，切换时沿用同一张票据。按钮点击仍调用同一
  `PromptPresentation.choose()`（`PromptTicket` 的归属、期限和结果校验不变）。
  含「在主屏接手」动作的交接保留原卡片流程；吉祥物不可用/忙时回退原卡片与通知。
- **会话授权/反问**：`HermesCoordinator.mascotPrompt()` 复用通知动作表（访问/网络/仅查看等
  不能绕过原有限制）；单题澄清支持选项、自由输入与多选，多问题/复杂反问保持只提供「去查看」。
  回答前 `answerMascotPrompt` 再次核对会话、`promptId`、kind、epoch 与 `actions`，
  由 `HermesInteraction.mascotClarifyAnswer` 校验答案；回执仍走 `desktop.answer`（带
  `profile`、`epoch`、`generation`、`requestId` 与规范化答案），参与既有 `inFlight` 单飞与连接
  epoch 隔离。用户关闭通知或浮层不可用时系统通知继续作为降级/锁屏入口。
- **Agent 反问**：`phone_mascot ask` 只接受严格问题/选项/多选组合，请求按调用会话绑定；
  超时、取消、会话/回合结束或关闭手机关联开关时撤回卡片并返回结构化未回答回执，不伪造答案。

## 工具接口 `phone_mascot`

工具注册在 Hermes 原生 `phone` 工具集（`tools/hermes_mcp/phone.py` → `tools/hermes_plugin`），
经 `Backend.call` → 本机 `HermesPhoneEndpoint` 转发，不占手机任务配额/屏幕租约，
但保留调用方 `_meta` 归属校验与 run 结束围栏；协议层单列 `mascot`，不经过 `PhoneReplyCommit`。

| action | 说明 |
|---|---|
| `show` | 主动显示吉祥物；可带 `mood` 与一条 `text` 气泡 |
| `hide` | 隐藏；存在待处理授权/反问时保留卡片并返回 `prompt_active` |
| `live` | 实时文本/进度（可带 `percent` 0–100） |
| `ask` | 反问：`question` + `choices?` + `multi_select?` + `free_form?` + `timeout_ms?`；返回 `answered`/`answers` 或 `reason` |
| `status` | 返回可见性、气泡/卡片、提示 key、是否处于操控/暂停等快照 |
| `collapse` | 收起气泡保留吉祥物；存在待处理授权/反问时不收起 |

所有动作都拒绝未知字段、跨动作字段、超长文本和非法组合；选项/多选与 `MascotAnswerRules` 一致。

## 验证

- `app/android/app/src/test/.../phone/mascot/MascotModelTest.kt`：5 秒生命周期/回看/覆盖、
  工具严格 schema（含已移除的 `say` 被拒绝）、选项/输入/多选答案校验。
- `app/android/app/src/test/.../phone/mascot/MascotMarkdownTest.kt`：输入框 Markdown 解析与
  对话首页常用语法对齐（标题、粗斜体、删除线、荧光笔、行内/围栏代码、安全链接、列表、引用、
  分隔线、表格、转义与未闭合标记）。
- `HermesCoordinatorMascotTest.kt`：流式/工具/最近回复投影与签名、会话消息列表投影与数量上限、
  授权限制、澄清回执与多选、输入框发送目标绑定与旧草稿拒绝。
- `MascotProtocolTest.kt`、`PhoneTaskSessionsTest.kt`：吉祥物调用不占任务配额、调用归属与 run 围栏。
- `tools/tests/test_phone.py`、`test_hermes_plugin.py`：Python 严格 schema、设备映射与 17 个工具注册。
- 真机/模拟器可再验证：主屏操控自动出现且 Hermes 退后台仍在、后台虚拟屏不出现；拖动吸边；
  长按/输入框隐藏；点按输入框在主屏操控与当前会话间正确路由；浮窗随应用主题/强调色/明暗切换；
  暂停/继续/停止；授权/反问优先与 5 秒气泡回看；无障碍关闭时通知降级。
