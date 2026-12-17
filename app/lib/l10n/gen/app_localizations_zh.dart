// ignore: unused_import
import 'package:intl/intl.dart' as intl;

import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for Chinese (`zh`).
class L10nZh extends L10n {
  L10nZh([String locale = 'zh']) : super(locale);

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
  String get phoneAccentRhine => '莱茵橙';

  @override
  String get phoneAccentTurquoise => '松石';

  @override
  String get phoneFailed => '操作未完成，请检查系统授权';

  @override
  String get phoneConsentTitle => '开启手机操控？';

  @override
  String get phoneConsentBody => '授权后可读取屏幕内容并执行点按、输入等操作。无障碍服务需在系统设置中单独开启。关闭手机操控会停止正在执行的任务。';

  @override
  String get phoneEnable => '开启';

  @override
  String get phoneDisableFailed => '未能关闭手机操控';

  @override
  String get phoneTitle => '手机操控';

  @override
  String get phoneSubtitle => '由本机管理权限与任务';

  @override
  String phoneTask(int id) {
    return '任务 $id';
  }

  @override
  String get phoneStopFailed => '未能停止该任务';

  @override
  String get phoneStop => '停止任务';

  @override
  String get phoneAccessibility => '无障碍服务';

  @override
  String get phoneConnected => '已连接';

  @override
  String get phoneWaiting => '等待系统连接';

  @override
  String get phoneDisabled => '未开启';

  @override
  String get phoneOpenFailed => '无法打开无障碍设置';

  @override
  String get phoneOcr => '本地文字识别';

  @override
  String get phoneOcrDescription => '使用 ML Kit 在设备上识别文字。SDK 会收集设备型号、应用版本和处理耗时等使用统计。';

  @override
  String get phoneReadScreen => '测试读屏';

  @override
  String get phoneReadSuccess => '读屏成功';

  @override
  String get phoneBackground => '后台操控';

  @override
  String get phoneNotReady => '未就绪';

  @override
  String get phoneOff => '未启用';

  @override
  String get phoneStopped => '服务未启动';

  @override
  String get phoneGranted => '已授权';

  @override
  String get phoneGrantRequired => '需授权';

  @override
  String get phoneUse => '使用';

  @override
  String get phoneGrant => '授权';

  @override
  String get phoneDebugging => '无线调试';

  @override
  String get phonePaired => '已配对';

  @override
  String get phoneUnpaired => '未配对';

  @override
  String get phoneConnect => '连接';

  @override
  String get phonePair => '配对';

  @override
  String get phoneRefresh => '刷新状态';

  @override
  String get phoneLicenses => '开源许可';

  @override
  String get phonePairTitle => '无线调试配对';

  @override
  String get phonePairHint => '在本机开发者选项的「无线调试」中选择使用配对码配对设备。';

  @override
  String get phonePairCode => '六位配对码';

  @override
  String get phonePairPort => '配对端口（可选）';

  @override
  String get statePhoneNotReady => '手机操控模块未就绪';
}
