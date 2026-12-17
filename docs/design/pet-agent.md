# R-01「莱茵培养体」—— hermes-go 的对话首页与宠物

hermes-go 进入后直接是 **Hermes 对话首页**：空态中央是 R-01 橙色培养体，底部输入条直接对话，
不再有独立的宠物页或底部三标签 Dock。R-01 的造型、表情与物理反馈全部沿用原来的设计，只把
周围装饰性的 HUD 小字、控制台与建议 chips 收掉，让首屏更简洁。

视觉语言继续用《明日方舟》特别映像 [莱茵生命_访问] 的莱茵橙体系（暖白纸面 / 深海石板 + 莱茵橙），
不照搬 Hermes 参考图的深蓝配色；界面颜色全部从现有主题取，默认 `AppAccent.rhine`，可随设置切换。

## 1. 设计语言

| 维度 | 做法 |
|---|---|
| 主题 | 新增 `AppAccent.rhine`（莱茵橙，OKLCH 色相 46°、彩度 0.134），并设为新安装默认配色；中性色整条转向暖纸 / 暖炭。其他预设（雾蓝、松石、石墨……）全部保留，可随时切回。 |
| 页面 | `AppBackdrop` 渐变 + 两团柔光，叠细网格与巨大的 ∞ 水印（`_RhineBackdropPainter`）。 |
| 材质 | 圆形按钮、输入条、气泡、控制台与底部 Dock 全部用 `GlassSurface`（`pill` / `card` / `chrome`），自动跟随主题的玻璃填充、发丝描边、模糊开关与高对比度降级。 |
| 宠物配色 | 官方强调色受全局对比度测试约束（彩度上限 0.135）；宠物用原片里更鲜亮的那档橙：`#FFA15D → #F4762B → #E9560F`，浅色眼睛为墨色 `#1B202A`。切配色时凝胶一起变色（雾蓝 / 松石 / 黛青 / 暮紫 / 琥珀 / 石墨）。 |
| 暗色 / 机密形态 | 系统暗色下，凝胶沉入深海石板（`#4D5566 → #2E3440 → #171B23`），眼睛变为各配色的亮色并带 `MaskFilter` 辉光，体内掠过三条扫描线；右上角读数由 `PUBLIC FEED` 变为 `CLASSIFIED · C-023`。 |
| 字体 | 沿用 hermes-go 约定：系统无衬线负责中文与正文，`JetBrainsMono` 负责技术读数（`SPECIMEN R-01`、`STATE: IDLE`、`SPECIMEN CONTROL` 等）。 |

## 2. 宠物：形状、眼睛与状态

**形状**：Fourier 级数驱动的软体凝胶。半径
`r(θ) = 101 · (1 + (w2 + w3 + w4 + w5) · amp + excite 项)`，采样 44 点后用 Catmull-Rom 转
三次贝塞尔闭合路径；`amp` 随表情能量、`excite` 随互动兴奋度变化。位置 `pose`、速度 `vel`、
挤压 `sq` 都是弹簧积分（拖动时更硬，松手回弹）；整体再做呼吸、弹跳、拖拽拉长与倾斜。

**眼睛**：默认是两枚竖胶囊（对照参考图的 `||`），由 `PetEyeShape` 切换形态：

| 状态 | 中文 | 眼睛 | 动作与氛围 |
|---|---|---|---|
| `idle` | 待机 | 胶囊 + 随机眨眼（偶发连眨） | 缓慢呼吸；视线跟随指针，闲置时自己东张西望 |
| `happy` | 开心 | 弧线 `⌒ ⌒` | 弹性跳跃，持续撒出 `+` / `−` 粒子 |
| `curious` | 好奇 | 胶囊，右眼放大 | 歪头 5.5°，头顶 `?` 上下浮动 |
| `thinking` | 思考 | 胶囊，上移半闭 | HUD 弧线加速旋转，`…` 三点跳动（对话忙碌时由聊天页自动触发） |
| `sleepy` | 困倦 | 半垂（纵向 0.3） | 呼吸放慢，`z z` 向上飘散 |
| `alert` | 警觉 | 胶囊放大 | 身体拉高 6%，刻度环脉冲、`!` 跳动 |
| `poked` | 被戳（短暂） | `＞ ＜` 箭头 | 压扁抖动，1.15 秒后回到原表情 |
| 眼睛演出 | — | 左、右、上、下 → 笑眼 → 单眼眨 → **左 `+` 右 `−`**（∞ 标志） | 输入「展示一下你的眼睛」或「来个 ∞」触发 |

**粒子与表情**全部画在同一个 `CustomPainter` 里（`TextPainter` + 路径），没有额外插件或资源。

## 3. 首页结构与交互

- **顶栏**：左侧圆形玻璃按钮 → 历史会话；旁边是迷你 R-01 头像 + `Hermes`；右侧 `⋯` → 菜单底部弹层
  （手机操控、历史会话、模型、审批、启动 / 停止 Hermes、设置、命令面板、新建会话）。
- **空态**：居中只保留三样 —— R-01 培养体（`PetView`，与旧版完全同一套形态与状态）、标题
  「今天想一起研究什么？」、副文案「问我一个问题，丢给我一个想法，或者让我带你在手机里逛逛。」。
  旧版的 SPECIMEN 小字读数、网格 / ∞ 背景、建议 chips 与 SPECIMEN CONTROL 控制台全部移除。
  - 宠物交互不变：悬停 / 触摸视线跟随、单击弹跳撒粒子、双击 `＞＜`、拖动果冻拉长回弹；
    输入框聚焦时进入聆听态，对话生成时自动进入 `thinking` 环境态。
- **输入条**：空闲为胶囊（`+` 上传图片、输入框、小鲸鱼模型标记、麦克风圆钮）；聚焦或输入时展开成卡片
  （输入框 + 底行 `+`、模型选择、麦克风、发送圆钮）。发送圆钮用主题主色，空文本时置灰；
  生成中右侧变为停止按钮（主题错误容器色 + 方块），占位符变为「排队消息……」。
- **消息流**：用户气泡右对齐（`AppSurfaces.userBubble`），下方是复制图标与按 locale 格式化的时间戳
  （中文 `12月17日 20:48` / 英文 `Dec 17, 20:48`）；助手回复用 `HermesMarkdown`；工具、命令、错误、
  通知、审批卡与待回答问题全部沿用主题配色。
- **Thinking 条**：生成中在输入条上方显示脉动点阵球 + `Thinking...` + 计时 `0:04`。
- **主题**：页面铺 `AppBackdrop`，圆钮、输入条、卡片用 `GlassSurface`；浅色为暖纸面 + 莱茵橙，
  暗色为深海石板 + 橙色亮眼，跟随系统明暗；所有颜色来自 `ColorScheme` / `AppSurfaces` / `AppColors` /
  `PetPalette`，没有写死的深蓝常量。

### 与 Hermes 的衔接

聊天控制器（`HermesChatController`）的行为与原对话页一致：发送、排队、图片、语音入口、审批、历史、
模型、命令、运行时与手机面板全部保留。消息模型新增 `createdAt` 用于用户气泡时间戳。

## 4. 图标与启动屏（Android）

全部为 VectorDrawable，无位图切图，随密度自动缩放：

| 资源 | 内容 |
|---|---|
| `drawable/ic_launcher_background.xml` | 108dp 自适应背景：暖白纸面渐变 + 暖橙 / 冷蓝两团柔光 |
| `drawable/ic_launcher_foreground.xml` | 108dp 自适应前景：-6° 倾斜的橙色凝胶（512 空间路径 × 0.2109375 缩放）+ 高光 + 墨色胶囊眼 |
| `drawable/ic_launcher_monochrome.xml` | Android 13 主题图标：单色剪影，眼睛用 `evenOdd` 挖空 |
| `drawable/ic_splash_icon.xml` | Android 12+ 启动屏图标（240dp 画布，凝胶约占 150dp） |
| `drawable/ic_stat_hermes.xml` | 通知小图标：24dp 单色宠物剪影（挖空眼睛） |
| `mipmap-anydpi-v26/ic_launcher.xml` | adaptive-icon 指向上面三层（background / foreground / monochrome） |
| `values/colors.xml`、`values-night/colors.xml` | 启动屏底色：`#F4EFE5` / `#10131A` |
| `values-v31/styles.xml`、`values-night-v31/styles.xml` | `windowSplashScreenBackground` + `windowSplashScreenAnimatedIcon` + `windowSplashScreenAnimationDuration` |

> 图标母版与 SVG / PNG 导出（`ui/pet/icons/`）在设计原型仓库里维护；Android 向量资源与母版使用同一组
> 几何（44 点 Catmull-Rom 卵石轮廓 + 胶囊眼睛），改动时两边同步。

## 5. 代码结构

```text
app/lib/pet/
├─ pet_theme.dart        PetMood / PetEyeShape / PetMoodSpec / PetPalette（按 accentId + 亮度解析）
├─ pet_controller.dart   ChangeNotifier：弹簧物理、眨眼、注视、拖动、眼睛演出、粒子、读数
├─ pet_painter.dart      CustomPainter：HUD、阴影、凝胶、高光 / 扫描线、眼睛形态、粒子与表情
└─ pet_view.dart         Ticker + Listener：悬停 / 触摸 / 单击 / 双击 / 拖动 / 触觉反馈

app/lib/ui/hermes/hermes_home_page.dart   首页薄包装：直接返回 HermesChatPage（不再有 Dock / 三标签）
app/lib/ui/hermes/hermes_chat_page.dart   唯一首页：顶栏、空态 R-01 宠物、Thinking 条、胶囊 / 卡片输入条、
                                          消息流、⋯ 菜单与手机操控子页（复用现有 sheets）
app/lib/ui/hermes/hermes_theme.dart       时间戳与计时格式化
app/lib/ui/pet/pet_home_page.dart         旧宠物首页（保留其组件测试，不再挂载到主壳）
app/lib/themes/accent.dart                AppAccent.rhine（莱茵橙），presets 顺序：雾蓝、莱茵橙、黛青、暮紫、松石、琥珀、石墨
app/lib/state/appearance_state.dart       从未保存过预设时默认 'rhine'
app/test/pet/                             宠物控制器单元测试
app/test/ui/hermes_home_test.dart         对话首页空态 / 简洁性 / 时间戳格式测试
```

## 6. 验证

```powershell
# 在 app/ 下；Windows 上需要把 Flutter 放到 PATH 并设置测试字体目录
flutter analyze --no-pub
flutter test --no-pub test/theme test/l10n test/pet
flutter build apk --debug --flavor arm64 --no-pub
# 产物：app/build/app/outputs/flutter-apk/app-arm64-debug.apk
```

- `test/theme/palette_contrast_test.dart` 覆盖全部预设（含 `rhine`）在浅 / 深色下的强调色、文字、玻璃对比度，
  并断言预设列表顺序（7 个）。
- `test/pet/pet_controller_test.dart`：状态分层（基础 / 短暂 / 环境）、眼睛演出（`+ −` 后复原）、
  注视跟随、拖拽弹簧与回弹、眨眼、粒子与减弱动效、被戳。
- `test/pet/pet_home_page_test.dart`：旧宠物首页组件的保留测试。
- `test/ui/hermes_home_test.dart`：首页直接显示对话页与 R-01 宠物、空态无 HUD / 控制台 / Dock，
  以及时间戳与计时格式。

## 7. 已知限制与后续

- 语音输入 / 播报尚未接入：输入条目前是文本；可在后续把麦克风按钮接到现有语音链路上，用 `thinking / happy` 环境态驱动宠物。
- 旧 `PetHomePage` 已不再挂载为主界面，仅保留代码与组件测试；`pet_home_page.dart` 若确认不再需要可后续删除。
- 桌面小组件（Android AppWidget）尚未实现：图标与向量资源已经就绪，可直接复用 `ic_launcher_foreground`。
- 亮色下的「机密」不是独立开关：当前把系统暗色当作机密形态（`Palette.isDark`），没有单独的密级切换按钮。
- 应用名与包名保持 `Hermes Go` / `io.github.djasdh.hermes_go`；如需改名只动 `AndroidManifest.xml` 的 `android:label`（图标与文案已就位）。
- 首页内容在小屏（< 360dp 高）会自然滚动；横屏未专门排版。
