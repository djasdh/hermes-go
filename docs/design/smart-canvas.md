# 智能画布（HTML / SVG 自由画布）

hermes-go 对话首页支持把模型生成的 HTML / SVG / 动画作为可交互图解内联渲染在助手消息里，并可以全屏查看。当前只实现「自由画布」链路，不做原生 JSON 卡片。

## 开关与模型触发

- `⋯` 菜单顶部有 **智能画布** 开关（默认开启，`SharedPreferences` key `smart_canvas.enabled`，状态在 `app/lib/state/smart_canvas_state.dart`）。
- 开启时，发送/排队消息会在真实 `text` 末尾追加一段精简的 `hermesCanvasPromptHint`，要求模型在适合可视化讲解时于回答末尾输出 ` ```hermes-canvas ` 代码块（纯 HTML/SVG 片段，允许内联 CSS/JS，不能访问外网；简单问题不要用）。通过网关的 `display` 字段只展示用户原文，气泡保持干净。
- 关闭后完全按原逻辑发送，不追加提示；已有画布块仍可正常渲染。

## 解析与渲染

`app/lib/ui/hermes/hermes_rich_message.dart`：

- `parseHermesRichSegments(source)` 把助手文本拆成 Markdown 段与 `hermes-canvas` 段。
  - 普通 ``` 代码围栏原样保留在 Markdown 中。
  - 围栏信息可带标题：` ```hermes-canvas 标题 `。
  - 流式生成中未闭合的 `hermes-canvas` 返回 `HermesPendingCanvasSegment`，界面显示「正在生成交互图解…」占位卡片，不闪原始代码。
  - 空块忽略；多个画布块按顺序展示。
- `HermesRichMessage(text, style:, canvasBuilder:)`：只有一个 Markdown 段时直接使用 `HermesMarkdown`（`flutter_markdown_plus`）；多段时按顺序渲染，画布默认使用 `HermesCanvasBlock`，`canvasBuilder` 便于组件测试注入替身。
- 助手消息在 `hermes_chat_page.dart` 的 `_message` 中接入 `HermesRichMessage`。

## 沙箱画布

`app/lib/ui/hermes/hermes_canvas.dart` + `app/assets/web/motion_canvas/canvas.html`：

- 使用 `webview_flutter`，只加载本地壳页面 `assets/web/motion_canvas/canvas.html`，不需要网络。
- 用户 HTML/SVG 放在 `sandbox="allow-scripts"`（不含 `allow-same-origin`）的 iframe 中，并注入 CSP：

  ```text
  default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline';
  img-src data: blob:; font-src data:; connect-src 'none'; media-src 'none'; frame-src 'none'
  ```

- 壳页面把内容 `scrollHeight` 通过 `ResizeObserver` / `MutationObserver` / 定时器测量，经 `parent.postMessage` 交给外层，外层只接受 `event.source === frame.contentWindow` 的消息，再通过 JS 通道 `HermesCanvasBridge` 回传 Flutter。
- Flutter 侧自动调整卡片高度（内联 clamp 120–520），通过 `window.HermesMotionCanvas.render(payload)` 注入当前主题的 CSS 变量（`--h-fg`、`--h-primary`、`--h-primary-container`、`--h-on-primary-container`、`--h-surface`、`--h-surface-high`、`--h-muted`、`--h-border`、`color-scheme`），浅/暗色同步。
- 导航白名单：`about:`、`data:`、`file:///android_asset/`、`https://appassets.androidplatform.net/`，其余外部 URL 一律拦截。
- 内联卡片：`GlassSurface(card)` 标题栏「交互图解」+ 「刷新图解」按钮 + 「全屏」按钮 + WebView；全屏页 `HermesCanvasFullscreenPage` 使用 `AppBackdrop` + 返回圆钮 + 铺满区域的画布，可滚动查看长内容。
- 刷新按钮调用 `render(payload)` 重新加载当前图解 HTML、重置平移/滚动并重新测量高度；它是重新渲染而非仅重新测量。
- 画布支持按住图解拖动：内容高度不超过可见视口时用 `translate3d` 平移内容（限制在可视范围内，避免拖出丢失）；内容高度超过可见视口时纵向拖动用于滚动长图解，横向仍可平移。按钮、输入框、链接等控件不劫持拖动，目标元素可通过 `preventDefault()` / `stopPropagation()` 自行接管手势。WebView 使用 `EagerGestureRecognizer` 优先接管触摸拖动，避免外层消息列表滚动抢走手势。
- 生成画布可包含的 CSS 变量可用于适配宿主主题，例如 `color: var(--h-fg)`、`background: var(--h-primary-container)`。

## 测试

- `test/ui/hermes_rich_message_test.dart`：解析器（混排、多个块、普通围栏、未闭合、空块、标题）与 `HermesRichMessage` 渲染（注入假画布验证内联卡片与流式占位）。
- `test/ui/hermes_canvas_test.dart`：用假的 `WebViewPlatform` 验证画布加载、刷新按钮重新调用 `render`（不是仅 `remeasure`）、WebView 手势优先级，以及壳页面包含拖动平移/滚动和刷新重置逻辑。
- WebView 的真实渲染、iframe 消息、拖动与高度联动已通过真机验证。
