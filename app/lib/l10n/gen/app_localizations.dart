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

  /// No description provided for @phoneAccentRhine.
  ///
  /// In zh, this message translates to:
  /// **'莱茵橙'**
  String get phoneAccentRhine;

  /// No description provided for @phoneAccentTurquoise.
  ///
  /// In zh, this message translates to:
  /// **'松石'**
  String get phoneAccentTurquoise;

  /// No description provided for @phoneFailed.
  ///
  /// In zh, this message translates to:
  /// **'操作未完成，请检查系统授权'**
  String get phoneFailed;

  /// No description provided for @phoneConsentTitle.
  ///
  /// In zh, this message translates to:
  /// **'开启手机操控？'**
  String get phoneConsentTitle;

  /// No description provided for @phoneConsentBody.
  ///
  /// In zh, this message translates to:
  /// **'授权后可读取屏幕内容并执行点按、输入等操作。无障碍服务需在系统设置中单独开启。关闭手机操控会停止正在执行的任务。'**
  String get phoneConsentBody;

  /// No description provided for @phoneEnable.
  ///
  /// In zh, this message translates to:
  /// **'开启'**
  String get phoneEnable;

  /// No description provided for @phoneDisableFailed.
  ///
  /// In zh, this message translates to:
  /// **'未能关闭手机操控'**
  String get phoneDisableFailed;

  /// No description provided for @phoneTitle.
  ///
  /// In zh, this message translates to:
  /// **'手机操控'**
  String get phoneTitle;

  /// No description provided for @phoneSubtitle.
  ///
  /// In zh, this message translates to:
  /// **'由本机管理权限与任务'**
  String get phoneSubtitle;

  /// No description provided for @phoneTask.
  ///
  /// In zh, this message translates to:
  /// **'任务 {id}'**
  String phoneTask(int id);

  /// No description provided for @phoneStopFailed.
  ///
  /// In zh, this message translates to:
  /// **'未能停止该任务'**
  String get phoneStopFailed;

  /// No description provided for @phoneStop.
  ///
  /// In zh, this message translates to:
  /// **'停止任务'**
  String get phoneStop;

  /// No description provided for @phoneAccessibility.
  ///
  /// In zh, this message translates to:
  /// **'无障碍服务'**
  String get phoneAccessibility;

  /// No description provided for @phoneConnected.
  ///
  /// In zh, this message translates to:
  /// **'已连接'**
  String get phoneConnected;

  /// No description provided for @phoneWaiting.
  ///
  /// In zh, this message translates to:
  /// **'等待系统连接'**
  String get phoneWaiting;

  /// No description provided for @phoneDisabled.
  ///
  /// In zh, this message translates to:
  /// **'未开启'**
  String get phoneDisabled;

  /// No description provided for @phoneOpenFailed.
  ///
  /// In zh, this message translates to:
  /// **'无法打开无障碍设置'**
  String get phoneOpenFailed;

  /// No description provided for @phoneOcr.
  ///
  /// In zh, this message translates to:
  /// **'本地文字识别'**
  String get phoneOcr;

  /// No description provided for @phoneOcrDescription.
  ///
  /// In zh, this message translates to:
  /// **'使用 ML Kit 在设备上识别文字。SDK 会收集设备型号、应用版本和处理耗时等使用统计。'**
  String get phoneOcrDescription;

  /// No description provided for @phoneReadScreen.
  ///
  /// In zh, this message translates to:
  /// **'测试读屏'**
  String get phoneReadScreen;

  /// No description provided for @phoneReadSuccess.
  ///
  /// In zh, this message translates to:
  /// **'读屏成功'**
  String get phoneReadSuccess;

  /// No description provided for @phoneBackground.
  ///
  /// In zh, this message translates to:
  /// **'后台操控'**
  String get phoneBackground;

  /// No description provided for @phoneNotReady.
  ///
  /// In zh, this message translates to:
  /// **'未就绪'**
  String get phoneNotReady;

  /// No description provided for @phoneOff.
  ///
  /// In zh, this message translates to:
  /// **'未启用'**
  String get phoneOff;

  /// No description provided for @phoneStopped.
  ///
  /// In zh, this message translates to:
  /// **'服务未启动'**
  String get phoneStopped;

  /// No description provided for @phoneGranted.
  ///
  /// In zh, this message translates to:
  /// **'已授权'**
  String get phoneGranted;

  /// No description provided for @phoneGrantRequired.
  ///
  /// In zh, this message translates to:
  /// **'需授权'**
  String get phoneGrantRequired;

  /// No description provided for @phoneUse.
  ///
  /// In zh, this message translates to:
  /// **'使用'**
  String get phoneUse;

  /// No description provided for @phoneGrant.
  ///
  /// In zh, this message translates to:
  /// **'授权'**
  String get phoneGrant;

  /// No description provided for @phoneDebugging.
  ///
  /// In zh, this message translates to:
  /// **'无线调试'**
  String get phoneDebugging;

  /// No description provided for @phonePaired.
  ///
  /// In zh, this message translates to:
  /// **'已配对'**
  String get phonePaired;

  /// No description provided for @phoneUnpaired.
  ///
  /// In zh, this message translates to:
  /// **'未配对'**
  String get phoneUnpaired;

  /// No description provided for @phoneConnect.
  ///
  /// In zh, this message translates to:
  /// **'连接'**
  String get phoneConnect;

  /// No description provided for @phonePair.
  ///
  /// In zh, this message translates to:
  /// **'配对'**
  String get phonePair;

  /// No description provided for @phoneRefresh.
  ///
  /// In zh, this message translates to:
  /// **'刷新状态'**
  String get phoneRefresh;

  /// No description provided for @phoneLicenses.
  ///
  /// In zh, this message translates to:
  /// **'开源许可'**
  String get phoneLicenses;

  /// No description provided for @phonePairTitle.
  ///
  /// In zh, this message translates to:
  /// **'无线调试配对'**
  String get phonePairTitle;

  /// No description provided for @phonePairHint.
  ///
  /// In zh, this message translates to:
  /// **'在本机开发者选项的「无线调试」中选择使用配对码配对设备。'**
  String get phonePairHint;

  /// No description provided for @phonePairCode.
  ///
  /// In zh, this message translates to:
  /// **'六位配对码'**
  String get phonePairCode;

  /// No description provided for @phonePairPort.
  ///
  /// In zh, this message translates to:
  /// **'配对端口（可选）'**
  String get phonePairPort;

  /// No description provided for @statePhoneNotReady.
  ///
  /// In zh, this message translates to:
  /// **'手机操控模块未就绪'**
  String get statePhoneNotReady;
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
