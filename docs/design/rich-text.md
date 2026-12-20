# 富文本渲染

助手消息、系统数字助理消息与资源库历史消息统一通过 `HermesMarkdown` 渲染；`HermesRichMessage` 在其上额外切分 `hermes-canvas` 智能画布段。

## 支持范围

| 能力 | 语法 / 入口 |
|---|---|
| 代码高亮、语言标签、复制、折叠、全屏、行号、换行切换 | 围栏代码块，如 ` ```dart ` |
| 数学公式 | `$...$`、`$$...$$`、`\(...\)`、`\[...\]` |
| Mermaid 离线图表 | ` ```mermaid `，支持缩放、平移、全屏、源码切换与失败回退 |
| 提示卡片 | `> [!NOTE]`、`[!TIP]`、`[!IMPORTANT]`、`[!WARNING]`、`[!CAUTION]` |
| 折叠内容 | `<details><summary>标题</summary>Markdown 正文</details>` |
| 防剧透遮罩 | `\|\|隐藏内容\|\|`，点击揭晓 / 再次隐藏 |
| 荧光笔 | `==重点==` |
| 上下标 | `x^2^`、`H~2~O` |
| 键帽 | `<kbd>Ctrl</kbd>` |
| 颜色预览 | 行内代码包裹的十六进制色值，如 `` `#FF6B35` `` |
| Emoji 短码 | `:sparkles:` 等 GitHub 风格短码 |
| 脚注 | `[^1]` 与 `[^1]: 注释内容`，点击引用弹出注释 |
| 链接 | http/https 链接调用系统浏览器；不可打开时复制并提示 |
| 智能画布 | ` ```hermes-canvas `，沿用原沙箱 WebView 能力 |

## 实现结构

- `app/lib/ui/hermes/hermes_markdown.dart`：Markdown 主入口、主题样式、媒体提升与链接处理。
- `app/lib/ui/hermes/hermes_markdown_extensions.dart`：行内/块级语法与 builder、提示卡片、折叠内容、防剧透、公式视图与脚注解析。
- `app/lib/ui/hermes/hermes_code_block.dart`：代码块卡片、re_highlight 语法高亮、行拆分、复制、折叠与全屏。
- `app/lib/ui/hermes/hermes_mermaid.dart`：Mermaid WebView 卡片、主题同步、错误回退与全屏。
- `app/assets/web/mermaid/`：离线 Mermaid 运行库、壳页面与许可证。

## 行为说明

- `HermesMarkdown` 使用 `SelectionArea` + `Text.rich`，以兼容公式、防剧透等行内 `WidgetSpan` 的合并排版；代码块提供独立复制按钮。
- 媒体提升（裸图片/视频 URL、`MEDIA:`、`#media:`、`Video:`）只在代码围栏与行内代码之外生效，避免改写代码示例。
- 数学行内解析会跳过金额等明显非公式内容；解析失败时回退原始 LaTeX 文本。
- Mermaid 运行在禁外网的本地 WebView 中；CSP 禁止网络连接，导航仅允许本地页面。渲染失败时显示错误与源码。
- 原始消息仍按 Markdown 文本存储，历史消息无需迁移即可享受新渲染能力。

## 第三方依赖

见根目录 [THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md) 与 `app/assets/web/mermaid/MERMAID_LICENSE`。
