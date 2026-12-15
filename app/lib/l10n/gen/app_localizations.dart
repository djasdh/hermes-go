import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:intl/intl.dart' as intl;

import 'app_localizations_en.dart';
import 'app_localizations_zh.dart';

// ignore_for_file: type=lint

/// Callers can lookup localized strings with an instance of L10n
/// returned by `L10n.of(context)`.
///
/// Applications need to include `L10n.delegate()` in their app's
/// `localizationDelegates` list, and the locales they support in the app's
/// `supportedLocales` list. For example:
///
/// ```dart
/// import 'gen/app_localizations.dart';
///
/// return MaterialApp(
///   localizationsDelegates: L10n.localizationsDelegates,
///   supportedLocales: L10n.supportedLocales,
///   home: MyApplicationHome(),
/// );
/// ```
///
/// ## Update pubspec.yaml
///
/// Please make sure to update your pubspec.yaml to include the following
/// packages:
///
/// ```yaml
/// dependencies:
///   # Internationalization support.
///   flutter_localizations:
///     sdk: flutter
///   intl: any # Use the pinned version from flutter_localizations
///
///   # Rest of dependencies
/// ```
///
/// ## iOS Applications
///
/// iOS applications define key application metadata, including supported
/// locales, in an Info.plist file that is built into the application bundle.
/// To configure the locales supported by your app, you’ll need to edit this
/// file.
///
/// First, open your project’s ios/Runner.xcworkspace Xcode workspace file.
/// Then, in the Project Navigator, open the Info.plist file under the Runner
/// project’s Runner folder.
///
/// Next, select the Information Property List item, select Add Item from the
/// Editor menu, then select Localizations from the pop-up menu.
///
/// Select and expand the newly-created Localizations item then, for each
/// locale your application supports, add a new item and select the locale
/// you wish to add from the pop-up menu in the Value field. This list should
/// be consistent with the languages listed in the L10n.supportedLocales
/// property.
abstract class L10n {
  L10n(String locale) : localeName = intl.Intl.canonicalizedLocale(locale.toString());

  final String localeName;

  static L10n of(BuildContext context) {
    return Localizations.of<L10n>(context, L10n)!;
  }

  static const LocalizationsDelegate<L10n> delegate = _L10nDelegate();

  /// A list of this localizations delegate along with the default localizations
  /// delegates.
  ///
  /// Returns a list of localizations delegates containing this delegate along with
  /// GlobalMaterialLocalizations.delegate, GlobalCupertinoLocalizations.delegate,
  /// and GlobalWidgetsLocalizations.delegate.
  ///
  /// Additional delegates can be added by appending to this list in
  /// MaterialApp. This list does not have to be used at all if a custom list
  /// of delegates is preferred or required.
  static const List<LocalizationsDelegate<dynamic>> localizationsDelegates = <LocalizationsDelegate<dynamic>>[
    delegate,
    GlobalMaterialLocalizations.delegate,
    GlobalCupertinoLocalizations.delegate,
    GlobalWidgetsLocalizations.delegate,
  ];

  /// A list of this localizations delegate's supported locales.
  static const List<Locale> supportedLocales = <Locale>[Locale('en'), Locale('zh')];

  /// No description provided for @androidShellAdbHint.
  ///
  /// In zh, this message translates to:
  /// **'连本机无线调试，用 App 私有 ADB 身份，不连其他设备。'**
  String get androidShellAdbHint;

  /// No description provided for @androidShellConfirmationNote.
  ///
  /// In zh, this message translates to:
  /// **'每条命令均需确认，可能修改系统和文件。'**
  String get androidShellConfirmationNote;

  /// No description provided for @androidShellEnableHint.
  ///
  /// In zh, this message translates to:
  /// **'独立开关，不随不打扰模式或屏幕免确认联动。\n\n仅新增 Android 命令通道，不影响 Ubuntu 的 bash / run_code，可同时使用。'**
  String get androidShellEnableHint;

  /// No description provided for @androidShellErrorIdentityChanged.
  ///
  /// In zh, this message translates to:
  /// **'通道身份已改变，请停止后重新授权或连接。'**
  String get androidShellErrorIdentityChanged;

  /// No description provided for @androidShellErrorNativeUnavailable.
  ///
  /// In zh, this message translates to:
  /// **'此构建的 Android Shell 原生模块不可用。'**
  String get androidShellErrorNativeUnavailable;

  /// No description provided for @androidShellErrorStopFailed.
  ///
  /// In zh, this message translates to:
  /// **'未确认已停止，请刷新状态并重试停止。'**
  String get androidShellErrorStopFailed;

  /// No description provided for @androidShellErrorTransportLost.
  ///
  /// In zh, this message translates to:
  /// **'通道已断开。先核实结果，切勿自动重试已派发命令；需要时重连。'**
  String get androidShellErrorTransportLost;

  /// No description provided for @androidShellLimits.
  ///
  /// In zh, this message translates to:
  /// **'单次最长 {seconds} 秒，输出最多 {bytes} 字节'**
  String androidShellLimits(int seconds, int bytes);

  /// No description provided for @androidShellMasterOff.
  ///
  /// In zh, this message translates to:
  /// **'先在上一页打开「手机操控」。'**
  String get androidShellMasterOff;

  /// No description provided for @androidShellReady.
  ///
  /// In zh, this message translates to:
  /// **'已连接'**
  String get androidShellReady;

  /// No description provided for @androidShellRefresh.
  ///
  /// In zh, this message translates to:
  /// **'刷新状态'**
  String get androidShellRefresh;

  /// No description provided for @androidShellRiskAction.
  ///
  /// In zh, this message translates to:
  /// **'允许 Android Shell'**
  String get androidShellRiskAction;

  /// No description provided for @androidShellRiskBody.
  ///
  /// In zh, this message translates to:
  /// **'按所选通道的实际 UID 执行，可改应用、系统设置和共享文件，不受屏幕应用名单完整保护。\n\n每条命令仍需原生确认，请只放行可信命令。'**
  String get androidShellRiskBody;

  /// No description provided for @androidShellRiskTitle.
  ///
  /// In zh, this message translates to:
  /// **'允许执行 Android 系统命令？'**
  String get androidShellRiskTitle;

  /// No description provided for @androidShellShizukuHint.
  ///
  /// In zh, this message translates to:
  /// **'使用已启动的 Shizuku（需单独授权），不要求 Android 14、无障碍或不打扰模式。'**
  String get androidShellShizukuHint;

  /// No description provided for @androidShellSubtitle.
  ///
  /// In zh, this message translates to:
  /// **'经 Shizuku 或自连 ADB 执行本机 Android 系统命令（独立于 Ubuntu 里的 bash）。'**
  String get androidShellSubtitle;

  /// No description provided for @commonCancel.
  ///
  /// In zh, this message translates to:
  /// **'取消'**
  String get commonCancel;

  /// No description provided for @commonRetry.
  ///
  /// In zh, this message translates to:
  /// **'重试'**
  String get commonRetry;

  /// No description provided for @commonClose.
  ///
  /// In zh, this message translates to:
  /// **'关闭'**
  String get commonClose;

  /// No description provided for @commonItemCount.
  ///
  /// In zh, this message translates to:
  /// **'{count} 项'**
  String commonItemCount(int count);

  /// Short date (month 1–12).
  ///
  /// In zh, this message translates to:
  /// **'{month}月{day}日'**
  String commonMonthDay(String month, int day);

  /// No description provided for @localeTitle.
  ///
  /// In zh, this message translates to:
  /// **'语言'**
  String get localeTitle;

  /// No description provided for @localeSystem.
  ///
  /// In zh, this message translates to:
  /// **'跟随系统'**
  String get localeSystem;

  /// No description provided for @localeZh.
  ///
  /// In zh, this message translates to:
  /// **'简体中文'**
  String get localeZh;

  /// No description provided for @localeEn.
  ///
  /// In zh, this message translates to:
  /// **'English'**
  String get localeEn;

  /// No description provided for @performanceTitle.
  ///
  /// In zh, this message translates to:
  /// **'性能'**
  String get performanceTitle;

  /// No description provided for @performanceAuto.
  ///
  /// In zh, this message translates to:
  /// **'自动'**
  String get performanceAuto;

  /// No description provided for @performanceFull.
  ///
  /// In zh, this message translates to:
  /// **'完整'**
  String get performanceFull;

  /// No description provided for @performanceLight.
  ///
  /// In zh, this message translates to:
  /// **'轻量'**
  String get performanceLight;

  /// No description provided for @performanceEffects.
  ///
  /// In zh, this message translates to:
  /// **'界面效果'**
  String get performanceEffects;

  /// No description provided for @performanceBlur.
  ///
  /// In zh, this message translates to:
  /// **'玻璃模糊'**
  String get performanceBlur;

  /// No description provided for @performanceAnimations.
  ///
  /// In zh, this message translates to:
  /// **'界面动效'**
  String get performanceAnimations;

  /// No description provided for @performanceSystemMotion.
  ///
  /// In zh, this message translates to:
  /// **'同时遵循系统的移除动画设置'**
  String get performanceSystemMotion;

  /// No description provided for @performanceFluid.
  ///
  /// In zh, this message translates to:
  /// **'灵动动效'**
  String get performanceFluid;

  /// No description provided for @performanceFluidHint.
  ///
  /// In zh, this message translates to:
  /// **'弹性回弹、按压光晕、卡片展开成页面。几乎不增加耗电'**
  String get performanceFluidHint;

  /// No description provided for @performanceMotionDetails.
  ///
  /// In zh, this message translates to:
  /// **'动效细节'**
  String get performanceMotionDetails;

  /// No description provided for @performanceMotionDetailsHint.
  ///
  /// In zh, this message translates to:
  /// **'按需开启渐进模糊、扫光与文字出场'**
  String get performanceMotionDetailsHint;

  /// No description provided for @performanceProgressiveBlur.
  ///
  /// In zh, this message translates to:
  /// **'渐进边缘模糊'**
  String get performanceProgressiveBlur;

  /// No description provided for @performanceProgressiveBlurHint.
  ///
  /// In zh, this message translates to:
  /// **'顶栏与底栏下方柔和过渡模糊'**
  String get performanceProgressiveBlurHint;

  /// No description provided for @performanceTextShimmer.
  ///
  /// In zh, this message translates to:
  /// **'思考文字扫光'**
  String get performanceTextShimmer;

  /// No description provided for @performanceTextShimmerHint.
  ///
  /// In zh, this message translates to:
  /// **'思考与执行状态文字轻柔扫光'**
  String get performanceTextShimmerHint;

  /// No description provided for @performanceTextScramble.
  ///
  /// In zh, this message translates to:
  /// **'文字乱序出场'**
  String get performanceTextScramble;

  /// No description provided for @performanceTextScrambleHint.
  ///
  /// In zh, this message translates to:
  /// **'标题与状态切换时字符轻度解码过渡'**
  String get performanceTextScrambleHint;

  /// No description provided for @performanceDynamicToolbar.
  ///
  /// In zh, this message translates to:
  /// **'弹出工具栏动效'**
  String get performanceDynamicToolbar;

  /// No description provided for @performanceDynamicToolbarHint.
  ///
  /// In zh, this message translates to:
  /// **'工具栏展开与回落使用弹簧过渡'**
  String get performanceDynamicToolbarHint;

  /// No description provided for @performanceRefresh.
  ///
  /// In zh, this message translates to:
  /// **'刷新率'**
  String get performanceRefresh;

  /// No description provided for @performanceRefreshMax.
  ///
  /// In zh, this message translates to:
  /// **'最高'**
  String get performanceRefreshMax;

  /// No description provided for @performanceRefreshSystem.
  ///
  /// In zh, this message translates to:
  /// **'系统'**
  String get performanceRefreshSystem;

  /// No description provided for @performanceRefreshHint.
  ///
  /// In zh, this message translates to:
  /// **'自动：动时用最高刷新率，停下交回系统；系统：完全由系统决定。'**
  String get performanceRefreshHint;

  /// No description provided for @phoneAccentAmber.
  ///
  /// In zh, this message translates to:
  /// **'琥珀'**
  String get phoneAccentAmber;

  /// No description provided for @phoneAccentCustom.
  ///
  /// In zh, this message translates to:
  /// **'自定义'**
  String get phoneAccentCustom;

  /// No description provided for @phoneAccentDaiqing.
  ///
  /// In zh, this message translates to:
  /// **'黛青'**
  String get phoneAccentDaiqing;

  /// No description provided for @phoneAccentDusk.
  ///
  /// In zh, this message translates to:
  /// **'暮紫'**
  String get phoneAccentDusk;

  /// No description provided for @phoneAccentGraphite.
  ///
  /// In zh, this message translates to:
  /// **'石墨'**
  String get phoneAccentGraphite;

  /// No description provided for @phoneAccentMist.
  ///
  /// In zh, this message translates to:
  /// **'雾蓝'**
  String get phoneAccentMist;

  /// No description provided for @phoneAccentTurquoise.
  ///
  /// In zh, this message translates to:
  /// **'松石'**
  String get phoneAccentTurquoise;

  /// No description provided for @phoneAutoDismissTitle.
  ///
  /// In zh, this message translates to:
  /// **'自动点掉弹窗'**
  String get phoneAutoDismissTitle;

  /// No description provided for @phoneCheckUnknown.
  ///
  /// In zh, this message translates to:
  /// **'不确定'**
  String get phoneCheckUnknown;

  /// No description provided for @phoneControlAccessibilityService.
  ///
  /// In zh, this message translates to:
  /// **'无障碍服务'**
  String get phoneControlAccessibilityService;

  /// No description provided for @phoneControlAdvanced.
  ///
  /// In zh, this message translates to:
  /// **'更多设置'**
  String get phoneControlAdvanced;

  /// No description provided for @phoneControlNotifications.
  ///
  /// In zh, this message translates to:
  /// **'通知'**
  String get phoneControlNotifications;

  /// No description provided for @phoneControlReadScreen.
  ///
  /// In zh, this message translates to:
  /// **'读一下当前屏幕'**
  String get phoneControlReadScreen;

  /// No description provided for @phoneDndDirectAdb.
  ///
  /// In zh, this message translates to:
  /// **'自连 ADB'**
  String get phoneDndDirectAdb;

  /// No description provided for @phoneLocalOcrDetails.
  ///
  /// In zh, this message translates to:
  /// **'默认开启。关闭后不会加载或初始化文字识别 SDK，也不再发起新识别（进行中的可能继续收尾）；Remote 扫码配对仅按需独立初始化共用 SDK，不会开启文字识别。\n\n截图和识别文字可能发给你配置的模型。关闭不会卸载 SDK，也不承诺清除或停发此前已积累的 SDK 统计。'**
  String get phoneLocalOcrDetails;

  /// No description provided for @phoneLocalOcrDisclosure.
  ///
  /// In zh, this message translates to:
  /// **'识别在本机完成，截图与文字不发给 Google；Google SDK 会收集机型、应用版本与耗时等统计。'**
  String get phoneLocalOcrDisclosure;

  /// No description provided for @phoneLocalOcrSummary.
  ///
  /// In zh, this message translates to:
  /// **'本机识别；结果可发给模型，SDK 会收集使用统计。'**
  String get phoneLocalOcrSummary;

  /// No description provided for @phoneLocalOcrTitle.
  ///
  /// In zh, this message translates to:
  /// **'文字识别'**
  String get phoneLocalOcrTitle;

  /// No description provided for @phoneOperatorModelTitle.
  ///
  /// In zh, this message translates to:
  /// **'快速操控'**
  String get phoneOperatorModelTitle;

  /// No description provided for @phonePreviewInUse.
  ///
  /// In zh, this message translates to:
  /// **'正在预览另一任务'**
  String get phonePreviewInUse;

  /// No description provided for @phonePreviewOff.
  ///
  /// In zh, this message translates to:
  /// **'任务已结束或预览已关闭'**
  String get phonePreviewOff;

  /// No description provided for @phonePreviewOpen.
  ///
  /// In zh, this message translates to:
  /// **'查看后台屏'**
  String get phonePreviewOpen;

  /// No description provided for @phonePreviewTitle.
  ///
  /// In zh, this message translates to:
  /// **'实时查看后台屏'**
  String get phonePreviewTitle;

  /// No description provided for @phonePreviewUnavailable.
  ///
  /// In zh, this message translates to:
  /// **'画面暂不可预览，或受到保护'**
  String get phonePreviewUnavailable;

  /// No description provided for @phonePreviewWaiting.
  ///
  /// In zh, this message translates to:
  /// **'等待后台屏的新画面'**
  String get phonePreviewWaiting;

  /// No description provided for @phoneSelfCheckReason.
  ///
  /// In zh, this message translates to:
  /// **'{reason, select, busy{手机或通道正忙。} unsupported{设备或特权端不支持此自检。} cancelled{本次请求已取消或失效。} disabled{手机操控未开启。} locked{设备已锁屏。} identity{原运行或通道身份已变化。} invalid{请求或结果无法核验。} display{临时展示屏未能确认。} input{输入送达未确认，不会重放已派发输入。} cleanup{资源清理未确认，请重连通道后再查。} denied{系统拒绝了该操作。} timeout{操作超时，已派发任务仍可能完成。} unavailable{本机状态或所选通道不可用。} target_unavailable{无法核实固定目标，请先完成清理再重测。} target_changed{原目标已变化，请仅继续清理。} target_cleanup{目标清理未确认，请重连通道后再查。} target_main{目标曾出现在主屏，已停止后续步骤，请完成清理。} target_readback{固定目标计数或文本回读不符；请勿重复操作，直接完成清理。} tree_cleanup{控件树清理未确认，请重连通道后再查。} target_launch{目标启动被拒或未确认，请检查设备并完成清理。} frame_unavailable{未取得可用本地图样帧，请清理后再开新自检。} frame_mismatch{画面与当前目标或阶段不符，请完成清理。} continuity{有限受控刷新序列未确认（非帧率结果）。} main_changed{主屏采样点有变化（可能含用户操作），请完成清理；不能据此定因。} main_unchanged{有限采样点未见变化，采样间隔内是否受扰未知。} main_incomplete{主屏样本不完整，无法证明未受扰。} not_installed{本自检未接入 OCR，未测识别。} other{收到无法识别的结果。}}'**
  String phoneSelfCheckReason(String reason);

  /// No description provided for @phoneSelfCheckRunState.
  ///
  /// In zh, this message translates to:
  /// **'{state, select, idle{尚未开始} running{部分自检进行中} cleaning{正在清理（取消不撤销已派发输入）} done{检查结束，结果见「技术详情」} cancelled{已取消，已观察到的操作记录保留} other{状态不可用}}'**
  String phoneSelfCheckRunState(String state);

  /// No description provided for @phoneSelfCheckStepState.
  ///
  /// In zh, this message translates to:
  /// **'{state, select, not_run{未运行 / 无观察} running{进行中} pass{已观察通过} fail{失败} skipped{已跳过} unknown{未确认} cancelled{已取消} other{未确认}}'**
  String phoneSelfCheckStepState(String state);

  /// No description provided for @phoneSkillReplayToComposer.
  ///
  /// In zh, this message translates to:
  /// **'放入当前对话'**
  String get phoneSkillReplayToComposer;

  /// No description provided for @phoneSkillReplayUnavailable.
  ///
  /// In zh, this message translates to:
  /// **'该路线暂无法在此本机安全执行，仍可作普通技能模板使用。'**
  String get phoneSkillReplayUnavailable;

  /// No description provided for @remoteSwitchToPhone.
  ///
  /// In zh, this message translates to:
  /// **'切回本机'**
  String get remoteSwitchToPhone;

  /// No description provided for @statePhoneNotReady.
  ///
  /// In zh, this message translates to:
  /// **'手机操控模块未就绪'**
  String get statePhoneNotReady;

  /// No description provided for @viewModelEnterKey.
  ///
  /// In zh, this message translates to:
  /// **'填写 API Key'**
  String get viewModelEnterKey;

  /// No description provided for @viewModelManageProviders.
  ///
  /// In zh, this message translates to:
  /// **'管理渠道'**
  String get viewModelManageProviders;
}

class _L10nDelegate extends LocalizationsDelegate<L10n> {
  const _L10nDelegate();

  @override
  Future<L10n> load(Locale locale) {
    return SynchronousFuture<L10n>(lookupL10n(locale));
  }

  @override
  bool isSupported(Locale locale) => <String>['en', 'zh'].contains(locale.languageCode);

  @override
  bool shouldReload(_L10nDelegate old) => false;
}

L10n lookupL10n(Locale locale) {
  // Lookup logic when only language code is specified.
  switch (locale.languageCode) {
    case 'en':
      return L10nEn();
    case 'zh':
      return L10nZh();
  }

  throw FlutterError(
    'L10n.delegate failed to load unsupported locale "$locale". This is likely '
    'an issue with the localizations generation tool. Please file an issue '
    'on GitHub with a reproducible sample app and the gen-l10n configuration '
    'that was used.',
  );
}
