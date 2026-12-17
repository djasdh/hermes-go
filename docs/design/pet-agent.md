# R-01「莱茵培养体」—— hermes-go 的宠物 Agent 界面

R-01 是 hermes-go 的第一屏，也承担 App 图标的角色。它用《明日方舟》特别映像 [莱茵生命_访问]
的视觉语言（暖白纸面、莱茵橙、∞ 母题、等宽科研 HUD）重写了 hermes-go 的界面门面，并把
「宠物 + Agent」合成一个入口：小把戏在本地完成，真正的任务一键送进 Hermes 对话。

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

- **顶栏**：左侧圆形玻璃按钮 → 打开「对话」标签；中间是迷你 R-01 头像 + `R-01` / `莱茵培养体 · SPECIMEN PET AGENT`；右侧 `⋯` → 控制台底部弹层（七个配色预设 + 玩法说明）。
- **取景器**：宠物舞台 + 四角等宽读数（`SPECIMEN R-01 · ∞ / LAB`、`PUBLIC FEED` / `CLASSIFIED · C-023`、`STATE: … · EYES: …`、`X 000E / Y 000S`）。顶部居中是自动淡出的对话气泡（打字机效果）。
  - 悬停 / 触摸：眼睛平滑追向指针，靠近时放大 4.5%。
  - 单击（235ms 内无双击）：弹一下、撒 `+ −` 粒子、短暂开心、轻触觉反馈，随机说一句。
  - 双击：`＞＜` 被戳 + 抖动 + 中触觉反馈。
  - 拖动：果冻被拉长跟着手指走（`beginDrag / dragTo / endDrag`），松手带回弹归位。
- **标题**：眉题 `R-01 · SPECIMEN PET AGENT — 莱茵培养体`，大标题「今天想一起研究什么？」，副文案「问我一个问题，丢给我一个想法，或者让我带你在手机里逛逛。」
- **输入条**：玻璃输入框 + 实心强调色发送键；聚焦时眼睛低头看向输入框并轻微歪头（`EYES: LISTENING`）。
- **建议指令**：`展示一下你的眼睛`、`换个配色`、`查看当前工作区`（带 ↗ 标记，会送进对话）、`你能做什么？`。
- **SPECIMEN CONTROL**：表情芯片（待机 / 开心 / 好奇 / 思考 / 困倦 / 警觉 / 被戳）+「戳一下」，右侧是手势提示。
- **底部悬浮 Dock**：`R-01`（迷你凝胶图标）/ `对话` / `手机` 三段，选中态用强调容器色药丸。

### 本地意图 vs. 交给 Hermes

`_handleLocalIntent` 先拦截宠物自己的事：眼睛展示、∞ 眼、配色切换、问候 / 自我介绍 / 帮助、晚安与起床、道谢。
其余输入一律通过 `onOpenChat(text)` 送给对话页：切到「对话」标签并通过 `promptRelay` 直接发出这条消息
（对话忙时把文字放回输入框并提示）。对话页把「思考 / 待机」写回 `onPetMood`，宠物在首页会同步进入
`thinking` 环境态；对话结束自动回到自己的表情。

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
├─ pet_view.dart         Ticker + Listener：悬停 / 触摸 / 单击 / 双击 / 拖动 / 触觉反馈
└─ pet_home_page.dart    首页布局、气泡打字机、本地意图、控制台、配色底部弹层、背景绘制

app/lib/ui/hermes/hermes_home_page.dart   三标签主壳（R-01 / 对话 / 手机）+ 悬浮玻璃 Dock + promptRelay / petAmbient
app/lib/ui/hermes/hermes_chat_page.dart   新增可选 promptRelay 与 onPetMood 两个钩子（其余行为不变）
app/lib/themes/accent.dart                新增 AppAccent.rhine，presets 顺序：雾蓝、莱茵橙、黛青、暮紫、松石、琥珀、石墨
app/lib/state/appearance_state.dart       AppearanceSettings.presetId 默认改为 'rhine'
app/lib/l10n/parts/phone_{zh,en}.arb      phoneAccentRhine（莱茵橙 / Rhine），由 tool/l10n_merge.py 合并生成
app/test/pet/                             控制器单元测试 + 首页组件测试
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
- `test/pet/pet_home_page_test.dart`：首页文案与控件、控制台切换表情、气泡、本地「换个配色 / 展示眼睛」意图，
  以及普通任务经 `onOpenChat` 进入对话。

## 7. 已知限制与后续

- 语音输入 / 播报尚未接入：输入条目前是文本；可在后续把麦克风按钮接到现有语音链路上，用 `thinking / happy` 环境态驱动宠物。
- 桌面小组件（Android AppWidget）尚未实现：图标与向量资源已经就绪，可直接复用 `ic_launcher_foreground`。
- 亮色下的「机密」不是独立开关：当前把系统暗色当作机密形态（`Palette.isDark`），没有单独的密级切换按钮。
- 应用名与包名保持 `Hermes Go` / `io.github.djasdh.hermes_go`；如需改名只动 `AndroidManifest.xml` 的 `android:label`（图标与文案已就位）。
- 首页内容在小屏（< 360dp 高）会自然滚动；横屏未专门排版。
