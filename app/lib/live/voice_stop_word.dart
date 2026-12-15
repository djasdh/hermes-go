// 朗读停止词识别（对齐桌面端 lib/voice-stop-word.ts）。
// 只有整段话就是停止命令（可带 Hermes 称呼前缀）时才结束通话，
// “stop the container” 这类包含 stop 的正常请求不会被吞掉。

const List<String> _stopPhrases = <String>[
  'stop',
  'stop listening',
  'stop it',
  'stop please',
  'please stop',
  'stop stop',
  'that is all',
  "that's all",
  'never mind',
  'nevermind',
  'end conversation',
  'end the conversation',
  'goodbye',
  'good bye',
  'bye',
  'cancel',
];

const List<String> _addressPrefixes = <String>['hey hermes', 'hey hermes,', 'hermes', 'hermes,', 'ok', 'okay', 'hey'];

// Dart 标准库没有 Unicode NFKC；这里做无依赖的轻量兼容归一化：
// 全角 ASCII、表意空格与常见连字/不换行空格，再配合小写、去标点、折叠空白。
String _nfkcLite(String text) {
  final buffer = StringBuffer();
  for (final rune in text.runes) {
    if (rune >= 0xFF01 && rune <= 0xFF5E) {
      buffer.writeCharCode(rune - 0xFEE0);
    } else if (rune == 0x3000 || rune == 0x00A0) {
      buffer.write(' ');
    } else if (rune == 0xFB01) {
      buffer.write('fi');
    } else if (rune == 0xFB02) {
      buffer.write('fl');
    } else {
      buffer.writeCharCode(rune);
    }
  }
  return buffer.toString();
}

String _normalize(String text) {
  return _nfkcLite(
    text,
  ).toLowerCase().replaceAll(RegExp(r'\p{P}+', unicode: true), ' ').replaceAll(RegExp(r'\s+'), ' ').trim();
}

String _stripAddress(String text) {
  for (final prefix in _addressPrefixes) {
    if (text == prefix) {
      continue;
    }
    if (text.startsWith('$prefix ')) {
      return text.substring(prefix.length + 1).trim();
    }
  }
  return text;
}

final List<String> _defaultPhrases = _stopPhrases.map(_normalize).toList(growable: false);

/// 整段话是否为停止命令。可传入自定义词表（空列表表示禁用）。
bool isVoiceStopCommand(String transcript, {List<String>? phrases}) {
  if (transcript.isEmpty) {
    return false;
  }
  final normalizedPhrases = phrases == null
      ? _defaultPhrases
      : phrases.map(_normalize).where((phrase) => phrase.isNotEmpty).toList(growable: false);
  if (normalizedPhrases.isEmpty) {
    return false;
  }
  final normalized = _normalize(transcript);
  if (normalized.isEmpty) {
    return false;
  }
  final candidates = <String>{normalized, _stripAddress(normalized)};
  for (final candidate in candidates) {
    if (normalizedPhrases.contains(candidate)) {
      return true;
    }
  }
  return false;
}
