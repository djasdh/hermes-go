// ignore: unused_import
import 'package:intl/intl.dart' as intl;
import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for Chinese (`zh`).
class L10nZh extends L10n {
  L10nZh([String locale = 'zh']) : super(locale);

  @override
  String get androidShellAdbHint => '连本机无线调试，用 App 私有 ADB 身份，不连其他设备。';

  @override
  String get androidShellConfirmationNote => '每条命令均需确认，可能修改系统和文件。';

  @override
  String get androidShellEnableHint => '独立开关，不随不打扰模式或屏幕免确认联动。\n\n仅新增 Android 命令通道，不影响 Ubuntu 的 bash / run_code，可同时使用。';

  @override
  String get androidShellErrorIdentityChanged => '通道身份已改变，请停止后重新授权或连接。';

  @override
  String get androidShellErrorNativeUnavailable => '此构建的 Android Shell 原生模块不可用。';

  @override
  String get androidShellErrorStopFailed => '未确认已停止，请刷新状态并重试停止。';

  @override
  String get androidShellErrorTransportLost => '通道已断开。先核实结果，切勿自动重试已派发命令；需要时重连。';

  @override
  String androidShellLimits(int seconds, int bytes) {
    return '单次最长 $seconds 秒，输出最多 $bytes 字节';
  }

  @override
  String get androidShellMasterOff => '先在上一页打开「手机操控」。';

  @override
  String get androidShellReady => '已连接';

  @override
  String get androidShellRefresh => '刷新状态';

  @override
  String get androidShellRiskAction => '允许 Android Shell';

  @override
  String get androidShellRiskBody => '按所选通道的实际 UID 执行，可改应用、系统设置和共享文件，不受屏幕应用名单完整保护。\n\n每条命令仍需原生确认，请只放行可信命令。';

  @override
  String get androidShellRiskTitle => '允许执行 Android 系统命令？';

  @override
  String get androidShellShizukuHint => '使用已启动的 Shizuku（需单独授权），不要求 Android 14、无障碍或不打扰模式。';

  @override
  String get androidShellSubtitle => '经 Shizuku 或自连 ADB 执行本机 Android 系统命令（独立于 Ubuntu 里的 bash）。';

  @override
  String get commonCancel => '取消';

  @override
  String get commonRetry => '重试';

  @override
  String get commonClose => '关闭';

  @override
  String commonItemCount(int count) {
    return '$count 项';
  }

  @override
  String commonMonthDay(String month, int day) {
    return '$month月$day日';
  }

  @override
  String get localeTitle => '语言';

  @override
  String get localeSystem => '跟随系统';

  @override
  String get localeZh => '简体中文';

  @override
  String get localeEn => 'English';

  @override
  String get performanceTitle => '性能';

  @override
  String get performanceAuto => '自动';

  @override
  String get performanceFull => '完整';

  @override
  String get performanceLight => '轻量';

  @override
  String get performanceEffects => '界面效果';

  @override
  String get performanceBlur => '玻璃模糊';

  @override
  String get performanceAnimations => '界面动效';

  @override
  String get performanceSystemMotion => '同时遵循系统的移除动画设置';

  @override
  String get performanceFluid => '灵动动效';

  @override
  String get performanceFluidHint => '弹性回弹、按压光晕、卡片展开成页面。几乎不增加耗电';

  @override
  String get performanceMotionDetails => '动效细节';

  @override
  String get performanceMotionDetailsHint => '按需开启渐进模糊、扫光与文字出场';

  @override
  String get performanceProgressiveBlur => '渐进边缘模糊';

  @override
  String get performanceProgressiveBlurHint => '顶栏与底栏下方柔和过渡模糊';

  @override
  String get performanceTextShimmer => '思考文字扫光';

  @override
  String get performanceTextShimmerHint => '思考与执行状态文字轻柔扫光';

  @override
  String get performanceTextScramble => '文字乱序出场';

  @override
  String get performanceTextScrambleHint => '标题与状态切换时字符轻度解码过渡';

  @override
  String get performanceDynamicToolbar => '弹出工具栏动效';

  @override
  String get performanceDynamicToolbarHint => '工具栏展开与回落使用弹簧过渡';

  @override
  String get performanceRefresh => '刷新率';

  @override
  String get performanceRefreshMax => '最高';

  @override
  String get performanceRefreshSystem => '系统';

  @override
  String get performanceRefreshHint => '自动：动时用最高刷新率，停下交回系统；系统：完全由系统决定。';

  @override
  String get phoneAccentAmber => '琥珀';

  @override
  String get phoneAccentCustom => '自定义';

  @override
  String get phoneAccentDaiqing => '黛青';

  @override
  String get phoneAccentDusk => '暮紫';

  @override
  String get phoneAccentGraphite => '石墨';

  @override
  String get phoneAccentMist => '雾蓝';

  @override
  String get phoneAccentTurquoise => '松石';

  @override
  String get phoneAutoDismissTitle => '自动点掉弹窗';

  @override
  String get phoneCheckUnknown => '不确定';

  @override
  String get phoneControlAccessibilityService => '无障碍服务';

  @override
  String get phoneControlAdvanced => '更多设置';

  @override
  String get phoneControlNotifications => '通知';

  @override
  String get phoneControlReadScreen => '读一下当前屏幕';

  @override
  String get phoneDndDirectAdb => '自连 ADB';

  @override
  String get phoneLocalOcrDetails =>
      '默认开启。关闭后不会加载或初始化文字识别 SDK，也不再发起新识别（进行中的可能继续收尾）；Remote 扫码配对仅按需独立初始化共用 SDK，不会开启文字识别。\n\n截图和识别文字可能发给你配置的模型。关闭不会卸载 SDK，也不承诺清除或停发此前已积累的 SDK 统计。';

  @override
  String get phoneLocalOcrDisclosure => '识别在本机完成，截图与文字不发给 Google；Google SDK 会收集机型、应用版本与耗时等统计。';

  @override
  String get phoneLocalOcrSummary => '本机识别；结果可发给模型，SDK 会收集使用统计。';

  @override
  String get phoneLocalOcrTitle => '文字识别';

  @override
  String get phoneOperatorModelTitle => '快速操控';

  @override
  String get phonePreviewInUse => '正在预览另一任务';

  @override
  String get phonePreviewOff => '任务已结束或预览已关闭';

  @override
  String get phonePreviewOpen => '查看后台屏';

  @override
  String get phonePreviewTitle => '实时查看后台屏';

  @override
  String get phonePreviewUnavailable => '画面暂不可预览，或受到保护';

  @override
  String get phonePreviewWaiting => '等待后台屏的新画面';

  @override
  String phoneSelfCheckReason(String reason) {
    String _temp0 = intl.Intl.selectLogic(reason, {
      'busy': '手机或通道正忙。',
      'unsupported': '设备或特权端不支持此自检。',
      'cancelled': '本次请求已取消或失效。',
      'disabled': '手机操控未开启。',
      'locked': '设备已锁屏。',
      'identity': '原运行或通道身份已变化。',
      'invalid': '请求或结果无法核验。',
      'display': '临时展示屏未能确认。',
      'input': '输入送达未确认，不会重放已派发输入。',
      'cleanup': '资源清理未确认，请重连通道后再查。',
      'denied': '系统拒绝了该操作。',
      'timeout': '操作超时，已派发任务仍可能完成。',
      'unavailable': '本机状态或所选通道不可用。',
      'target_unavailable': '无法核实固定目标，请先完成清理再重测。',
      'target_changed': '原目标已变化，请仅继续清理。',
      'target_cleanup': '目标清理未确认，请重连通道后再查。',
      'target_main': '目标曾出现在主屏，已停止后续步骤，请完成清理。',
      'target_readback': '固定目标计数或文本回读不符；请勿重复操作，直接完成清理。',
      'tree_cleanup': '控件树清理未确认，请重连通道后再查。',
      'target_launch': '目标启动被拒或未确认，请检查设备并完成清理。',
      'frame_unavailable': '未取得可用本地图样帧，请清理后再开新自检。',
      'frame_mismatch': '画面与当前目标或阶段不符，请完成清理。',
      'continuity': '有限受控刷新序列未确认（非帧率结果）。',
      'main_changed': '主屏采样点有变化（可能含用户操作），请完成清理；不能据此定因。',
      'main_unchanged': '有限采样点未见变化，采样间隔内是否受扰未知。',
      'main_incomplete': '主屏样本不完整，无法证明未受扰。',
      'not_installed': '本自检未接入 OCR，未测识别。',
      'other': '收到无法识别的结果。',
    });
    return '$_temp0';
  }

  @override
  String phoneSelfCheckRunState(String state) {
    String _temp0 = intl.Intl.selectLogic(state, {
      'idle': '尚未开始',
      'running': '部分自检进行中',
      'cleaning': '正在清理（取消不撤销已派发输入）',
      'done': '检查结束，结果见「技术详情」',
      'cancelled': '已取消，已观察到的操作记录保留',
      'other': '状态不可用',
    });
    return '$_temp0';
  }

  @override
  String phoneSelfCheckStepState(String state) {
    String _temp0 = intl.Intl.selectLogic(state, {
      'not_run': '未运行 / 无观察',
      'running': '进行中',
      'pass': '已观察通过',
      'fail': '失败',
      'skipped': '已跳过',
      'unknown': '未确认',
      'cancelled': '已取消',
      'other': '未确认',
    });
    return '$_temp0';
  }

  @override
  String get phoneSkillReplayToComposer => '放入当前对话';

  @override
  String get phoneSkillReplayUnavailable => '该路线暂无法在此本机安全执行，仍可作普通技能模板使用。';

  @override
  String get remoteSwitchToPhone => '切回本机';

  @override
  String get statePhoneNotReady => '手机操控模块未就绪';

  @override
  String get viewModelEnterKey => '填写 API Key';

  @override
  String get viewModelManageProviders => '管理渠道';
}
