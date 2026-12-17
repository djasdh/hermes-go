import 'dart:ui' show Locale;

/// 会话时间戳：中文 `12月17日 20:48`，英文 `Dec 17, 20:48`。
String formatHermesTimestamp(DateTime time, Locale locale) {
  final hh = time.hour.toString().padLeft(2, '0');
  final mm = time.minute.toString().padLeft(2, '0');
  if (locale.languageCode == 'zh') {
    return '${time.month}月${time.day}日 $hh:$mm';
  }
  const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  return '${months[time.month - 1]} ${time.day}, $hh:$mm';
}

/// 思考计时：`0:04`。
String formatTurnElapsed(Duration elapsed) {
  final seconds = elapsed.inSeconds;
  return '${seconds ~/ 60}:${(seconds % 60).toString().padLeft(2, '0')}';
}
