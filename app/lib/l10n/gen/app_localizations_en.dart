// ignore: unused_import
import 'package:intl/intl.dart' as intl;

import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for English (`en`).
class L10nEn extends L10n {
  L10nEn([String locale = 'en']) : super(locale);

  @override
  String get commonCancel => 'Cancel';

  @override
  String get commonRetry => 'Retry';

  @override
  String get commonClose => 'Close';

  @override
  String commonItemCount(int count) {
    String _temp0 = intl.Intl.pluralLogic(count, locale: localeName, other: '$count items', one: '1 item');
    return '$_temp0';
  }

  @override
  String commonMonthDay(String month, int day) {
    String _temp0 = intl.Intl.selectLogic(month, {
      '1': 'Jan',
      '2': 'Feb',
      '3': 'Mar',
      '4': 'Apr',
      '5': 'May',
      '6': 'Jun',
      '7': 'Jul',
      '8': 'Aug',
      '9': 'Sep',
      '10': 'Oct',
      '11': 'Nov',
      '12': 'Dec',
      'other': '$month',
    });
    return '$_temp0 $day';
  }

  @override
  String get phoneAccentAmber => 'Amber';

  @override
  String get phoneAccentCustom => 'Custom';

  @override
  String get phoneAccentDaiqing => 'Teal';

  @override
  String get phoneAccentDusk => 'Dusk';

  @override
  String get phoneAccentGraphite => 'Slate';

  @override
  String get phoneAccentMist => 'Mist';

  @override
  String get phoneAccentRhine => 'Rhine';

  @override
  String get phoneAccentTurquoise => 'Aqua';

  @override
  String get phoneFailed => 'Could not complete the operation. Check system permissions.';

  @override
  String get phoneConsentTitle => 'Enable phone control?';

  @override
  String get phoneConsentBody =>
      'Once authorized, the app can read the screen, tap and type. Enable accessibility separately in system settings. Turning off phone control stops running tasks.';

  @override
  String get phoneEnable => 'Enable';

  @override
  String get phoneDisableFailed => 'Could not disable phone control';

  @override
  String get phoneTitle => 'Phone control';

  @override
  String get phoneSubtitle => 'Manage permissions and tasks on this device';

  @override
  String phoneTask(int id) {
    return 'Task $id';
  }

  @override
  String get phoneStopFailed => 'Could not stop this task';

  @override
  String get phoneStop => 'Stop task';

  @override
  String get phoneAccessibility => 'Accessibility service';

  @override
  String get phoneConnected => 'Connected';

  @override
  String get phoneWaiting => 'Waiting for connection';

  @override
  String get phoneDisabled => 'Off';

  @override
  String get phoneOpenFailed => 'Could not open accessibility settings';

  @override
  String get phoneOcr => 'On-device text recognition';

  @override
  String get phoneOcrDescription =>
      'ML Kit recognizes text on this device. Its SDK collects usage statistics including device model, app version and processing time.';

  @override
  String get phoneReadScreen => 'Test screen reading';

  @override
  String get phoneReadSuccess => 'Screen read successfully';

  @override
  String get phoneBackground => 'Background control';

  @override
  String get phoneNotReady => 'Not ready';

  @override
  String get phoneOff => 'Off';

  @override
  String get phoneStopped => 'Not running';

  @override
  String get phoneGranted => 'Authorized';

  @override
  String get phoneGrantRequired => 'Authorization required';

  @override
  String get phoneUse => 'Use';

  @override
  String get phoneGrant => 'Authorize';

  @override
  String get phoneDebugging => 'Wireless debugging';

  @override
  String get phonePaired => 'Paired';

  @override
  String get phoneUnpaired => 'Not paired';

  @override
  String get phoneConnect => 'Connect';

  @override
  String get phonePair => 'Pair';

  @override
  String get phoneRefresh => 'Refresh status';

  @override
  String get phoneLicenses => 'Open source licenses';

  @override
  String get phonePairTitle => 'Pair wireless debugging';

  @override
  String get phonePairHint =>
      'In Developer options on this device, open Wireless debugging and select Pair device with pairing code.';

  @override
  String get phonePairCode => 'Six-digit pairing code';

  @override
  String get phonePairPort => 'Pairing port (optional)';

  @override
  String get statePhoneNotReady => 'Phone control isn’t ready';
}
