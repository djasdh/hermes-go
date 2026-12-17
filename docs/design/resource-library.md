# 资源库（本地对话记录与上传文件）

资源库在应用私有目录本地累积保存对话记录与上传过的文件，离线可查看，不修改远端 Hermes 数据。

## 入口与页面

- `⋯` 菜单里的「资源库」进入 `ResourceLibraryPage`（`app/lib/ui/resources/resource_library_page.dart`）。
- 顶栏：圆形玻璃返回按钮、「资源库」标题、搜索按钮（展开搜索框，占位「搜索对话、文件…」）。
- 分段标签：**对话** / **文件**。
  - 对话：按今天 / 昨天 / 更早分组；卡片显示标题（空标题显示「未命名对话」）、时间、消息数、最后一条消息预览、置顶标记与「远程已删除」标记。删除需确认。
  - 对话详情：只读消息列表，用户气泡右对齐、助手用 `HermesMarkdown`，工具/命令/错误/通知用主题化卡片；`remoteDeleted` 时显示「远程已删除，仅本地可查看」，否则若提供了 `onOpenConversation` 则显示「在对话中打开」。
  - 文件：图片缩略图（`Image.file`，失败回退图标）/ 非图片按 MIME 图标；显示文件名、大小、时间、所属会话与状态（本地 / 已发送 / 发送失败）；图片可点击进入 `InteractiveViewer` 预览；删除需确认。
- 空态：还没有对话记录 / 还没有上传文件 / 没有找到匹配内容；全部采用主题 token 与玻璃材质，支持浅/深色。

## 数据层

`app/lib/resources/`：

- `resource_models.dart`：`ResourceMessage`、`ResourceConversation`、`ResourceFile`（含 `toJson/fromJson/copyWith`；`preview` 取最后一条非空消息前 80 个字符，`ResourceFile.isImage`）。
- `resource_repository.dart`：
  - `defaultResourceDirectory()`：通过 `MethodChannel('hermes/app')` 的 `getStorageDir` 获取 `filesDir`，返回其下 `resources/`；通道不可用时退回系统临时目录（测试/桌面）。
  - `ResourceRepository.open({Directory? directory})`：创建 `conversations/`、`files/` 子目录，载入 `index.json`（损坏时回退 `index.json.bak` 并可从会话文件恢复）。
  - 存储布局：`index.json`、`conversations/<safeSessionId>.json`、`files/<id>_<safeName>`；写盘采用 `.tmp` 原子替换；时间统一 UTC ISO8601；纯 Dart SHA-256，无额外依赖。
  - API：`conversations` / `files` / `conversationById` / `fileById` / `saveConversation` / `deleteConversation` / `addFile` / `markFileSent` / `markFileFailed` / `deleteFile` / `searchConversations` / `searchFiles` / `refresh`；`extends ChangeNotifier`，变化时通知 UI。
- 原生侧：`MainActivity.kt` 的 `hermes/app` 通道新增 `getStorageDir -> filesDir.absolutePath`。

## 采集接线（`hermes_chat_page.dart`）

- 页面初始化时后台打开资源库仓库（失败静默，不影响聊天）。
- 监听聊天控制器变化，600ms 防抖后把当前会话的完整消息（角色、文本、时间、label）写入 `conversations/`。
- `controller.sessions` 变化时同步远端会话元数据（标题、置顶、时间、模型）；未打开过的会话先保存元数据（消息为空），打开/恢复后再回填完整消息。
- 选择图片加入待发送队列时立即把原始字节写入资源库（`addFile`，状态 `local`）；对应待发送图片从队列消失（发送成功）后 `markFileSent` 更新为 `sent`。
- 资源库删除会话/文件只删除本地副本，不影响远端历史。

## 测试

- `test/resources/resource_repository_test.dart`：仓库落盘、SHA-256、状态更新、排序、搜索、删除、重载与损坏恢复等 17 项。
- `test/ui/resource_library_page_test.dart`：对话/文件列表、分段切换、搜索过滤、只读详情与在线打开回调、远程删除提示、删除确认、图片预览、空态与暗色主题 5 项。
