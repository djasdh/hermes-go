import 'app_glyphs.dart';

/// 图标词汇:**Phosphor Regular**(1.5 描边、圆端、几何),选中 / 点亮 / 开启态用同一
/// 骨架的 **Fill**。规范见 `docs/design/polish-guide.md` §1。
///
/// - 按**角色**命名,不按图形命名:同一个图形可以担几个角色(`regenerate` 和 `refresh`
///   都是顺时针箭头),一个角色只有一个图形。业务代码只写 `AppIcons.xxx`,不写
///   `Icons.*`,也不写 `AppGlyphs.*`。换图形改这里一行;换整套只重生成 [AppGlyphs]。
/// - 字形来自自建子集字体 `assets/fonts/HermesIcons.ttf`。Phosphor 在网格里留白比
///   Material 多,字体里已统一放大 10%,所以同一个 `size:` 和 Material 图标占同样
///   的格子、同样的视觉大小。颜色和尺寸走 `IconTheme` / `DshColors`。
/// - 新增角色:在下面加一行 `static const foo = AppGlyphs.barBaz;`(Phosphor 名的
///   驼峰,`…Fill` 取 Fill),然后在 `app/` 下运行 `python3 tool/make_icon_font.py`。
abstract final class AppIcons {
  // ── 导航与外壳 ──────────────────────────────────────────────
  static const back = AppGlyphs.arrowLeft;
  static const forward = AppGlyphs.arrowRight;
  static const close = AppGlyphs.x;
  static const menu = AppGlyphs.list;
  static const more = AppGlyphs.dotsThree;

  /// 系统「⋮」菜单(只在引导里指给用户看)。
  static const moreVertical = AppGlyphs.dotsThreeVertical;

  /// 行尾「进入」、面包屑分隔。
  static const disclosure = AppGlyphs.caretRight;
  static const expand = AppGlyphs.caretDown;
  static const collapse = AppGlyphs.caretUp;

  /// 可切换的选择器:主机、工作区、余额。
  static const dropdown = AppGlyphs.caretUpDown;
  static const openExternal = AppGlyphs.arrowSquareOut;

  /// 图表、函数图、表格放到全屏看。
  static const fullscreen = AppGlyphs.scan;
  static const openLink = AppGlyphs.arrowUpRight;
  static const openWith = AppGlyphs.dotsNine;
  static const allFeatures = AppGlyphs.dotsNine;
  static const browser = AppGlyphs.browser;
  static const scrollToBottom = AppGlyphs.arrowDown;
  static const scrollToTop = AppGlyphs.arrowUp;
  static const sidebar = AppGlyphs.sidebarSimpleRight;
  static const dragHandle = AppGlyphs.dotsSixVertical;
  static const swap = AppGlyphs.arrowsLeftRight;

  /// 终端方向键、补全面板里的回车提示。
  static const keyUp = AppGlyphs.caretUp;
  static const keyDown = AppGlyphs.caretDown;
  static const keyLeft = AppGlyphs.caretLeft;
  static const keyRight = AppGlyphs.caretRight;
  static const enterKey = AppGlyphs.arrowElbowDownLeft;

  /// 翻页(插件轮播):上一页 / 下一页。上一页在从右往左的语言里要镜像着画。
  static const pagePrevious = AppGlyphs.caretLeft;
  static const pageNext = AppGlyphs.caretRight;

  // ── 输入框 ──────────────────────────────────────────────────
  static const send = AppGlyphs.arrowUp;

  /// 输入框圆键里的停止(生成、语音):实心方块。
  static const stopGenerating = AppGlyphs.stopFill;
  static const voice = AppGlyphs.microphone;

  /// 插话:本轮中途送进去。
  static const steer = AppGlyphs.arrowElbowDownRight;

  /// 排队:本轮结束后发送。
  static const queued = AppGlyphs.clock;

  /// 打断:停掉本轮再发。
  static const interrupt = AppGlyphs.stopCircle;
  static const camera = AppGlyphs.camera;
  static const gallery = AppGlyphs.images;
  static const files = AppGlyphs.folderOpen;
  static const addImage = AppGlyphs.image;

  /// 「传文件到电脑」 (Remote workspace upload).
  static const uploadToHost = AppGlyphs.boxArrowUp;

  // ── 消息操作 ────────────────────────────────────────────────
  static const copy = AppGlyphs.copy;
  static const quote = AppGlyphs.quotes;
  static const share = AppGlyphs.export;
  static const qrCode = AppGlyphs.qrCode;
  static const shareImage = AppGlyphs.image;

  /// 分享面板的另两个去向:文件、文字。
  static const shareFile = AppGlyphs.fileText;
  static const shareText = AppGlyphs.textAlignLeft;

  /// 刚生成的链接上的「停止分享」。
  static const stopSharing = AppGlyphs.linkBreak;

  /// 分享出去的内容已隐藏密钥和个人路径。
  static const redacted = AppGlyphs.shieldCheck;

  static const selectText = AppGlyphs.textT;
  static const fork = AppGlyphs.gitFork;
  static const regenerate = AppGlyphs.arrowClockwise;
  static const edit = AppGlyphs.pencilSimple;
  static const reply = AppGlyphs.arrowBendUpLeft;

  /// 代码、diff 的自动换行开关。
  static const wrapLines = AppGlyphs.textWrap;
  static const save = AppGlyphs.downloadSimple;
  static const preview = AppGlyphs.eye;

  /// An SVG preview's backdrop: light, dark, checkered.
  static const previewBackdrop = AppGlyphs.circleHalf;
  static const skipBack = AppGlyphs.arrowCounterClockwise;
  static const skipForward = AppGlyphs.arrowClockwise;

  /// 操作完成的回执:已复制、已保存。
  static const done = AppGlyphs.check;

  // ── 通用操作 ────────────────────────────────────────────────
  static const add = AppGlyphs.plus;

  /// 输入框尾部的「添加这一项」。
  static const addEntry = AppGlyphs.plusCircleFill;
  static const increment = AppGlyphs.plus;
  static const decrement = AppGlyphs.minus;
  static const remove = AppGlyphs.minusCircle;
  static const rename = AppGlyphs.pencilSimpleLine;
  static const delete = AppGlyphs.trash;

  /// 文件已被删掉的占位。
  static const deleted = AppGlyphs.trash;

  /// 清空输入框。
  static const clear = AppGlyphs.xCircleFill;
  static const clearAll = AppGlyphs.broom;
  static const paste = AppGlyphs.clipboard;
  static const download = AppGlyphs.downloadSimple;
  static const refresh = AppGlyphs.arrowClockwise;
  static const retry = AppGlyphs.arrowClockwise;
  static const restart = AppGlyphs.arrowCounterClockwise;
  static const search = AppGlyphs.magnifyingGlass;
  static const configure = AppGlyphs.slidersHorizontal;
  static const settings = AppGlyphs.gearSix;
  static const link = AppGlyphs.link;
  static const showSecret = AppGlyphs.eye;
  static const hideSecret = AppGlyphs.eyeSlash;
  static const newChat = AppGlyphs.notePencil;
  static const newFolder = AppGlyphs.folderPlus;
  static const newPost = AppGlyphs.notePencil;
  static const moveToFolder = AppGlyphs.folderArrowRight;
  static const multiSelect = AppGlyphs.checkCircle;
  static const archive = AppGlyphs.archive;
  static const unarchive = AppGlyphs.boxArrowUp;
  static const exportLog = AppGlyphs.archive;
  static const pin = AppGlyphs.pushPin;
  static const pinActive = AppGlyphs.pushPinFill;
  static const logout = AppGlyphs.signOut;
  static const power = AppGlyphs.power;

  /// 行、胶囊里的启动 / 暂停 / 停止:和别的操作一样用描边。
  static const play = AppGlyphs.play;
  static const pause = AppGlyphs.pause;
  static const stop = AppGlyphs.stop;

  /// 回放的播放键:媒体控件按惯例用实心。
  static const mediaPlay = AppGlyphs.playFill;
  static const mediaPause = AppGlyphs.pauseFill;

  /// 回放播完后从头再放。
  static const replay = AppGlyphs.arrowCounterClockwise;

  /// 回放页的「全文」。
  static const fullText = AppGlyphs.article;
  static const enterPath = AppGlyphs.cursorText;
  static const viewConfig = AppGlyphs.fileText;

  /// 拿一条要在终端里跑的命令。
  static const command = AppGlyphs.terminalWindow;
  static const fetchModels = AppGlyphs.cloudArrowDown;
  static const testConnection = AppGlyphs.broadcast;
  static const markAllRead = AppGlyphs.checks;
  static const manageFolders = AppGlyphs.arrowsDownUp;

  /// /compact:压缩上下文。
  static const compact = AppGlyphs.arrowsInLineVertical;

  /// 完成后把思考与工具调用收成一行。
  static const foldTurns = AppGlyphs.arrowsInLineVertical;

  // ── 选择与开关(选中 / 开启态用 Fill)──────────────────────
  /// 列表里当前选中的那一项。
  static const selected = AppGlyphs.check;
  static const allowed = AppGlyphs.check;
  static const radioOn = AppGlyphs.checkCircleFill;
  static const radioOff = AppGlyphs.circle;
  static const checkboxOn = AppGlyphs.checkSquareFill;
  static const checkboxOff = AppGlyphs.square;
  static const isDefault = AppGlyphs.checkCircleFill;
  static const setDefault = AppGlyphs.checkCircle;
  static const favorite = AppGlyphs.star;
  static const favoriteActive = AppGlyphs.starFill;
  static const bookmark = AppGlyphs.bookmarkSimple;
  static const bookmarkActive = AppGlyphs.bookmarkSimpleFill;
  static const postLike = AppGlyphs.heart;
  static const postLikeActive = AppGlyphs.heartFill;
  static const notifications = AppGlyphs.bell;
  static const notificationsOn = AppGlyphs.bellFill;
  static const notificationsOff = AppGlyphs.bellSlash;

  // ── 状态 ────────────────────────────────────────────────────
  static const success = AppGlyphs.checkCircleFill;
  static const completed = AppGlyphs.checkCircle;
  static const error = AppGlyphs.warningCircle;
  static const warning = AppGlyphs.warning;
  static const info = AppGlyphs.info;
  static const question = AppGlyphs.question;
  static const attention = AppGlyphs.exclamationMark;
  static const caution = AppGlyphs.warningOctagon;

  /// 工具调用等的失败叉(配危险色)。
  static const failed = AppGlyphs.x;
  static const stopped = AppGlyphs.stopCircle;
  static const paused = AppGlyphs.pauseCircle;
  static const blocked = AppGlyphs.prohibit;
  static const pending = AppGlyphs.circle;
  static const inProgress = AppGlyphs.radioButton;
  static const stepFailed = AppGlyphs.xCircleFill;
  static const stepSkipped = AppGlyphs.minusCircle;
  static const loading = AppGlyphs.hourglass;
  static const waiting = AppGlyphs.hourglassHigh;
  static const running = AppGlyphs.lightning;
  static const cannotDisplay = AppGlyphs.prohibit;
  static const empty = AppGlyphs.tray;
  static const toConfirm = AppGlyphs.checkCircle;
  static const allRead = AppGlyphs.checks;
  static const outputLimit = AppGlyphs.textAlignLeft;
  static const imageBroken = AppGlyphs.imageBroken;
  static const noResults = AppGlyphs.magnifyingGlassX;
  static const noMatches = AppGlyphs.funnelX;
  static const noFolder = AppGlyphs.folderSlash;

  /// 主机或版本不支持这项能力。
  static const unsupported = AppGlyphs.puzzlePieceSlash;
  static const taskBlocked = AppGlyphs.lockSimple;

  // ── 连接、主机与引擎 ────────────────────────────────────────
  static const offline = AppGlyphs.cloudSlash;
  static const disconnected = AppGlyphs.linkBreak;
  static const reconnecting = AppGlyphs.arrowsClockwise;
  static const engine = AppGlyphs.cpu;
  static const engineStarting = AppGlyphs.lightning;
  static const autoSwitch = AppGlyphs.arrowsClockwise;
  static const cloud = AppGlyphs.cloud;
  static const computer = AppGlyphs.laptop;
  static const thisPhone = AppGlyphs.deviceMobile;
  static const sshHost = AppGlyphs.terminalWindow;
  static const remoteHost = AppGlyphs.devices;
  static const remoteHosts = AppGlyphs.devices;
  static const webConsole = AppGlyphs.globe;
  static const checkUpdate = AppGlyphs.arrowCircleUp;
  static const autoUpdate = AppGlyphs.clockClockwise;

  // ── 安全与权限 ──────────────────────────────────────────────
  static const lock = AppGlyphs.lockSimple;
  static const lockActive = AppGlyphs.lockSimpleFill;
  static const unlock = AppGlyphs.lockSimpleOpen;

  /// 凭据只留在本机。
  static const localOnly = AppGlyphs.lockKey;
  static const approval = AppGlyphs.shieldWarning;
  static const securityWarning = AppGlyphs.shieldWarning;
  static const permissions = AppGlyphs.shield;
  static const safeMode = AppGlyphs.shieldPlus;
  static const verified = AppGlyphs.shieldCheck;
  static const fingerprint = AppGlyphs.fingerprint;
  static const apiKey = AppGlyphs.key;
  static const noApiKey = AppGlyphs.keySlash;
  static const autoApprove = AppGlyphs.checks;

  // ── 文件与内容 ──────────────────────────────────────────────
  static const folder = AppGlyphs.folder;

  /// 带分组色的实心文件夹(抽屉文件夹、文件列表)。
  static const folderMark = AppGlyphs.folderFill;
  static const folderOpen = AppGlyphs.folderOpen;
  static const workspace = AppGlyphs.folder;
  static const workspaceGroup = AppGlyphs.folders;
  static const defaultFolder = AppGlyphs.folderStar;
  static const sharedStorage = AppGlyphs.folderUser;
  static const home = AppGlyphs.house;
  static const phoneStorage = AppGlyphs.deviceMobile;
  static const downloads = AppGlyphs.downloadSimple;
  static const document = AppGlyphs.fileText;
  static const instructions = AppGlyphs.fileText;
  static const file = AppGlyphs.file;
  static const fileNew = AppGlyphs.filePlus;
  static const diff = AppGlyphs.gitDiff;

  /// 工作区分支的 PR（侧栏信息）：开着、草稿、已关闭用它，靠颜色分；已合并用
  /// [pullRequestMerged]。
  static const pullRequest = AppGlyphs.gitPullRequest;
  static const pullRequestMerged = AppGlyphs.gitMerge;
  static const pdf = AppGlyphs.filePdf;
  static const image = AppGlyphs.image;
  static const videoFile = AppGlyphs.fileVideo;
  static const video = AppGlyphs.filmStrip;
  static const audioFile = AppGlyphs.fileAudio;
  static const audio = AppGlyphs.musicNote;
  static const zip = AppGlyphs.fileZip;
  static const slides = AppGlyphs.slideshow;
  static const spreadsheet = AppGlyphs.table;
  static const article = AppGlyphs.article;
  static const plainText = AppGlyphs.textAlignLeft;
  static const summary = AppGlyphs.textAlignLeft;
  static const code = AppGlyphs.code;
  static const diagram = AppGlyphs.graph;
  static const artifacts = AppGlyphs.package;
  static const shareBundle = AppGlyphs.package;

  /// 文件还在生成。
  static const generating = AppGlyphs.sparkle;

  // ── 图像与视频生成(docs/design/media-generation.md)──────────────
  /// ＋ 面板的「生成」磁贴、设置 › 图像与视频。
  static const generateMedia = AppGlyphs.magicWand;

  /// 模式胶囊、参数弹层:图像 / 视频。
  static const generateImage = AppGlyphs.image;
  static const generateVideo = AppGlyphs.filmStrip;

  /// 查看器:「详情」。
  static const mediaDetails = AppGlyphs.info;

  /// 查看器:变体、编辑、放大。
  static const mediaVary = AppGlyphs.stack;
  static const mediaEdit = AppGlyphs.pencilSimple;
  static const mediaUpscale = AppGlyphs.arrowsInLineVertical;

  /// 权限胶囊:比工作区内修改更宽松。
  static const permissionRisky = AppGlyphs.warning;
  static const web = AppGlyphs.globe;
  static const readText = AppGlyphs.note;

  // ── 功能 ────────────────────────────────────────────────────
  static const terminal = AppGlyphs.terminalWindow;
  static const plugin = AppGlyphs.puzzlePiece;
  static const pluginInventory = AppGlyphs.listBullets;
  static const skill = AppGlyphs.bookOpen;
  static const model = AppGlyphs.cpu;
  static const providers = AppGlyphs.sparkle;

  /// 模型列表里的一个模型。
  static const modelItem = AppGlyphs.cpu;
  static const subagents = AppGlyphs.treeStructure;
  static const workflow = AppGlyphs.flowArrow;
  static const todo = AppGlyphs.listChecks;
  /// 长时间任务的任务树（dock bar, sheet）。
  static const timeline = AppGlyphs.treeStructure;
  static const goal = AppGlyphs.flag;

  /// 创意工坊: the place itself, and reporting an item there (ui/workshop).
  static const workshop = AppGlyphs.package;
  static const report = AppGlyphs.flag;
  static const plan = AppGlyphs.mapTrifold;
  static const planMode = AppGlyphs.mapTrifold;
  static const jobs = AppGlyphs.clipboardText;
  static const automation = AppGlyphs.alarm;
  static const recurring = AppGlyphs.repeat;
  static const scheduled = AppGlyphs.clock;
  static const time = AppGlyphs.clock;
  static const timeZone = AppGlyphs.globe;
  static const commandTimeout = AppGlyphs.timer;
  static const agentLoop = AppGlyphs.arrowsClockwise;
  static const webSearch = AppGlyphs.globeHemisphereWest;
  static const webApp = AppGlyphs.globe;

  /// 酒馆设置 › 省电渲染.
  static const lowPower = AppGlyphs.batteryPlus;
  static const mention = AppGlyphs.at;
  static const translate = AppGlyphs.translate;
  static const history = AppGlyphs.clockCounterClockwise;
  static const sessionDetails = AppGlyphs.chartLineUp;
  static const trajectory = AppGlyphs.path;
  static const diagnostics = AppGlyphs.stethoscope;
  static const cordis = AppGlyphs.squaresFour;

  /// Bot 发来的可交互面板。
  static const panel = AppGlyphs.squaresFour;
  static const feedback = AppGlyphs.chatCenteredDots;
  static const tool = AppGlyphs.wrench;
  static const tip = AppGlyphs.lightbulb;

  /// 伙伴小屋: she now and then asks you to rest with her (companion_page.dart).
  static const companionInvite = AppGlyphs.chatTeardropText;

  /// 伙伴小屋: her words read aloud (companion_voice.dart). Not the microphone: that is the person's voice.
  static const companionVoice = AppGlyphs.musicNote;

  /// 朗读: a reply read aloud (speech/read_aloud.dart); also the loudspeaker during a call.
  static const readAloud = AppGlyphs.speakerHigh;

  /// 语音通话: start a call with the conversation (speech/call/).
  static const call = AppGlyphs.phone;

  /// 语音通话: hang up.
  static const hangUp = AppGlyphs.phoneDisconnect;

  /// 语音通话: the call's captions in full (as 回放's 全文).
  static const callTranscript = AppGlyphs.article;

  /// 语音通话: the microphone is muted.
  static const micMuted = AppGlyphs.microphoneSlash;

  /// 语音通话: the voice plays at the ear (earpiece), not on the loudspeaker.
  static const earpiece = AppGlyphs.ear;

  /// 「问 AI」: a question about the app for the agent (ui/common/ask_ai.dart).
  static const askAi = AppGlyphs.sparkle;

  /// GitHub 上的项目链接。
  static const starProject = AppGlyphs.star;

  /// 鲸屿: the little cabin a stargazer owns (ui/whale_island/).
  static const whaleIsland = AppGlyphs.house;

  /// 伙伴小屋's 门廊: neighbors, their companions' visits, her outfit card (ui/companion/social/).
  static const porch = AppGlyphs.doorOpen;
  static const porchActive = AppGlyphs.doorOpenFill;

  /// 门廊: the postcards neighbors' companions left.
  static const postcards = AppGlyphs.envelopeOpen;
  static const important = AppGlyphs.sealWarning;
  static const theme = AppGlyphs.palette;
  static const textSize = AppGlyphs.textAa;
  static const phoneLayout = AppGlyphs.deviceMobile;
  static const account = AppGlyphs.userCircle;
  static const profile = AppGlyphs.user;
  static const avatar = AppGlyphs.userFill;
  static const balance = AppGlyphs.wallet;
  static const shareConfig = AppGlyphs.export;
  static const chart = AppGlyphs.chartBar;

  /// 设置 › 宠物.
  static const pet = AppGlyphs.smiley;

  /// 精简模式's 伙伴小屋 (the mode keeps [pet]).
  static const companionRoom = AppGlyphs.heart;

  /// 精简模式: what is put away, swept aside.
  static const slimMode = AppGlyphs.broom;

  /// 模式 › 酒馆 (role play).
  static const tavern = AppGlyphs.bookOpen;
  static const lorebook = AppGlyphs.globe;
  static const textSpeed = AppGlyphs.cursorText;
  static const tavernContext = AppGlyphs.clockCounterClockwise;
  static const tavernReplyLength = AppGlyphs.textAlignLeft;
  static const tavernTemperature = AppGlyphs.slidersHorizontal;

  /// The drawer's key to 模式.
  static const modes = AppGlyphs.stack;

  /// 设置 › 隐私与分享.
  static const privacy = AppGlyphs.lockKey;

  // ── 手机操控 ────────────────────────────────────────────────
  static const phoneControl = AppGlyphs.handTap;
  static const readScreen = AppGlyphs.scan;
  static const askFirst = AppGlyphs.handPalm;
  static const askPerTask = AppGlyphs.circleHalf;
  static const noConfirm = AppGlyphs.lightning;
  static const appRules = AppGlyphs.listChecks;
  static const dndMode = AppGlyphs.stack;
  static const keepAlive = AppGlyphs.batteryPlus;
  static const operate = AppGlyphs.handPointing;
  static const alarmClock = AppGlyphs.alarm;
  static const returnToApp = AppGlyphs.arrowBendUpLeft;
  static const backgroundPrompt = AppGlyphs.bell;
  static const overlayOpacity = AppGlyphs.slidersHorizontal;
  static const overlayBall = AppGlyphs.radioButton;
  static const edgeGlow = AppGlyphs.sparkle;

  /// 用系统灵动岛显示: the island at the top of the screen.
  static const systemIsland = AppGlyphs.deviceMobile;

  /// 解除限制, its 「已解除限制」 tag, and its three rules.
  static const unlocks = AppGlyphs.lockSimpleOpen;
  static const unlockSystem = AppGlyphs.gearSix;
  static const unlockSecrets = AppGlyphs.key;
  static const unlockOwnApp = AppGlyphs.browser;

  /// 解除限制's confirmation page: what can go wrong, and the disclaimer.
  static const riskWarning = AppGlyphs.shieldWarning;

  // ── 系统权限(首次启动的「按功能开启」与 设置 › 系统权限)──────
  static const systemAccess = AppGlyphs.shieldCheck;
  static const fileAccess = AppGlyphs.folderUser;
  static const accessibility = AppGlyphs.scan;
  static const overlayPermission = AppGlyphs.stack;
  static const highPower = AppGlyphs.lightning;
  static const autostart = AppGlyphs.power;
  static const backgroundPopUp = AppGlyphs.boxArrowUp;

  // ── DS Bot 与群聊 ───────────────────────────────────────────
  static const bot = AppGlyphs.robot;
  static const groupChat = AppGlyphs.chats;
  static const newGroupChat = AppGlyphs.userPlus;
  static const addMember = AppGlyphs.userPlus;
  static const removeMember = AppGlyphs.userMinus;
  static const makeAdmin = AppGlyphs.crownSimple;
  static const team = AppGlyphs.usersThree;
  static const conversations = AppGlyphs.chats;
  static const chat = AppGlyphs.chatCircle;
  static const announcement = AppGlyphs.megaphone;
  static const nameTag = AppGlyphs.identificationBadge;
  static const botRole = AppGlyphs.briefcase;
  static const color = AppGlyphs.palette;
  static const today = AppGlyphs.calendarDot;
  static const lastWeek = AppGlyphs.calendarDots;
  static const lastMonth = AppGlyphs.calendar;
  static const fullLog = AppGlyphs.receipt;
  static const working = AppGlyphs.hammer;
  static const presetStandard = AppGlyphs.wrench;
  static const presetMinimal = AppGlyphs.square;
  static const presetCordis = AppGlyphs.magicWand;
  static const presetPtc = AppGlyphs.cards;

  // ── 论坛与社区 ──────────────────────────────────────────────
  static const forum = AppGlyphs.chats;
  static const community = AppGlyphs.usersFour;
  static const newTopic = AppGlyphs.chatTeardropText;
  static const moved = AppGlyphs.folderArrowRight;
  static const invite = AppGlyphs.userPlus;
  static const reminder = AppGlyphs.alarm;
  static const reaction = AppGlyphs.smiley;
  static const badgeEarned = AppGlyphs.medal;
  static const poll = AppGlyphs.chartBar;
  static const playVideo = AppGlyphs.playCircle;
  static const mail = AppGlyphs.envelopeSimple;
  static const write = AppGlyphs.notePencil;

  /// 接着写: the reply keeps talking (not an arrow, which reads as send).
  static const continueReply = AppGlyphs.chatCenteredDots;
  static const featured = AppGlyphs.sparkle;
  static const bug = AppGlyphs.bug;
  static const school = AppGlyphs.graduationCap;
  static const travel = AppGlyphs.suitcase;
  static const calendar = AppGlyphs.calendarBlank;

  /// 社区里的外部渠道。
  static const wechat = AppGlyphs.chatCircleFill;
  static const qq = AppGlyphs.usersThreeFill;
  static const telegram = AppGlyphs.paperPlaneRight;
  static const discord = AppGlyphs.headset;
}
