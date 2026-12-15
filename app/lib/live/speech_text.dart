// 语音朗读前的文本清洗（对齐桌面端 lib/speech-text.ts 的算法与正则）。
// 纯 Dart，无第三方依赖；供 Live 会话把 Hermes 的回复以可朗读文本回灌给语音模型。

final RegExp _emojiRe = RegExp(
  r'(?:[\u{1F000}-\u{1FAFF}\u{2600}-\u{27BF}]|[\u{FE0F}\u{200D}]|[\u{E0020}-\u{E007F}])+',
  unicode: true,
);

final RegExp _fencedCodeRe = RegExp(r'```[\s\S]*?(?:```|$)');
final RegExp _inlineCodeRe = RegExp(r'`([^`]+)`');
final RegExp _markdownLinkRe = RegExp(r'\[([^\]]+)\]\(([^)]+)\)');
final RegExp _paragraphBreakRe = RegExp(r'[ \t]*\n{2,}[ \t]*');
final RegExp _punctuatedParagraphBreakRe = RegExp(r'''([.!?])([*_~`>"'’”)}\]]*)[ \t]*\n{2,}[ \t]*''');
final RegExp _softBreakRe = RegExp(r'[ \t]*\n[ \t]*');
final RegExp _mediaPathRe = RegExp(r'[ \t]*MEDIA:\S+?(?=[.,;:!?)\]]*(?:\s|$))');
final RegExp _lineFinalColonRe = RegExp(r':\s*$', multiLine: true);
final RegExp _thinkingPrefixRe = RegExp(
  r'^\s*(?:\([^)\n]{1,48}\)\s*)?(?:processing|thinking|reasoning|analyzing|pondering|contemplating|musing|cogitating|ruminating|deliberating|mulling|reflecting|computing|synthesizing|formulating|brainstorming)\.\.\.\s*',
  caseSensitive: false,
);
final RegExp _urlRe = RegExp(r'\bhttps?://\S+', caseSensitive: false);

// 标识符密集的 token（文件名、哈希、UUID、模型版本、路径等）直接静音，
// 避免语音逐字符念出。对齐 speech-text.ts 与 tools/tts_text_normalize.py。
final RegExp _filenameExtRe = RegExp(
  r'[\w.-]{0,60}\.(?:wav|ogg|mp3|flac|m4a|aac|py|pyc|ts|tsx|js|jsx|mjs|cjs|json|yaml|yml|toml|md|mdx|txt|csv|xlsx|xls|pdf|png|jpg|jpeg|gif|webp|svg|log|sql|sh|bash|zsh|rs|go|java|rb|php|html|css|lock|tar|gz|zip|db|sqlite|sqlite3|onnx|pt|bin|env|ini|conf|cfg|xml)\b',
  caseSensitive: false,
);
final RegExp _uuidRe = RegExp(r'[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}');
final RegExp _hashPrefixHexRe = RegExp(
  r'\b(?:sha(?:-?256|-?512|-?1|3)?|blake2[ab]?|md5|crc32?)[:\s]+[0-9a-fA-F]{7,64}',
  caseSensitive: false,
);
final RegExp _hexRunRe = RegExp(r'[0-9a-fA-F]{7,64}');
final RegExp _identifierTokenRe = RegExp(r'[A-Za-z0-9_./~@-]+');
final RegExp _dateTokenRe = RegExp(r'^\d{4}[-/]\d{1,2}(?:[-/]\d{1,2})?$');
final RegExp _digitRe = RegExp(r'\d');
final RegExp _pathPrefixRe = RegExp(r'^(?:~/|\.\.?/|/)');

bool _isDenseIdentifier(String token) {
  if (token.contains('@') || _dateTokenRe.hasMatch(token)) {
    return false; // 邮箱、日期
  }
  if (_pathPrefixRe.hasMatch(token)) {
    return true; // 文件系统路径
  }
  if (token.contains('/') && (_filenameExtRe.hasMatch(token) || _digitRe.hasMatch(token))) {
    return true; // 路径、模型 ID
  }
  if (_filenameExtRe.hasMatch(token) || _uuidRe.hasMatch(token)) {
    return true;
  }
  if (_hexRunRe.hasMatch(token) && _digitRe.hasMatch(token)) {
    return true;
  }
  if (!_digitRe.hasMatch(token)) {
    return false;
  }
  final seps = ['_', '.', '/'].where(token.contains).length;
  final hyphens = '-'.allMatches(token).length;
  if (seps >= 2 || hyphens >= 2) {
    return true;
  }
  return token.contains('/') || (hyphens >= 1 && seps >= 1);
}

String _pruneIdentifierTokens(String text) {
  final withoutHashes = text.replaceAll(_hashPrefixHexRe, ' ');
  return withoutHashes.replaceAllMapped(
    _identifierTokenRe,
    (match) => _isDenseIdentifier(match.group(0)!) ? ' ' : match.group(0)!,
  );
}

final RegExp _tableDelimiterCellRe = RegExp(r'^:?-{3,}:?$');

class _MarkdownTableRow {
  const _MarkdownTableRow(this.blockquoteDepth, this.cells);

  final int blockquoteDepth;
  final List<String> cells;
}

bool _isUnescapedPipe(String row, int index) {
  var backslashes = 0;
  for (var cursor = index - 1; cursor >= 0 && row[cursor] == r'\'; cursor -= 1) {
    backslashes += 1;
  }
  return backslashes.isEven;
}

List<String> _splitMarkdownTableCells(String row) {
  final cells = <String>[];
  var cellStart = 0;
  for (var index = 0; index < row.length; index += 1) {
    if (row[index] == '|' && _isUnescapedPipe(row, index)) {
      cells.add(row.substring(cellStart, index).trim());
      cellStart = index + 1;
    }
  }
  cells.add(row.substring(cellStart).trim());
  return cells;
}

_MarkdownTableRow? _parseMarkdownTableRow(String line) {
  var row = line;
  var blockquoteDepth = 0;
  while (true) {
    final indentationMatch = RegExp(r'^[ \t]*').firstMatch(row);
    final indentation = indentationMatch?.group(0) ?? '';
    if (indentation.contains('\t') || indentation.length > 3) {
      return null;
    }
    row = row.substring(indentation.length);
    if (!row.startsWith('>')) {
      break;
    }
    blockquoteDepth += 1;
    row = row.substring(1);
    if (row.startsWith(' ')) {
      row = row.substring(1);
    }
  }
  row = row.trimRight();
  final pipeIndexes = <int>[];
  for (var i = 0; i < row.length; i += 1) {
    if (row[i] == '|' && _isUnescapedPipe(row, i)) {
      pipeIndexes.add(i);
    }
  }
  if (pipeIndexes.isEmpty) {
    return null;
  }
  final hasLeadingPipe = pipeIndexes.first == 0;
  final hasTrailingPipe = pipeIndexes.last == row.length - 1;
  if (hasLeadingPipe) {
    row = row.substring(1);
  }
  if (hasTrailingPipe) {
    row = row.substring(0, row.length - 1);
  }
  final cells = _splitMarkdownTableCells(row);
  if (cells.length < 2 && !(hasLeadingPipe && hasTrailingPipe && cells.length == 1)) {
    return null;
  }
  return _MarkdownTableRow(blockquoteDepth, cells);
}

// 表格只朗读表头，避免把单元格数据逐个念出；空表头保持静音。
String _speakableTableHeader(List<String> cells) {
  final header = cells
      .map((cell) => cell.replaceAll(RegExp(r'\\\|'), ' ').trim())
      .where((cell) => cell.isNotEmpty)
      .join(', ');
  return header.isNotEmpty && !RegExp(r'[.!?:]$').hasMatch(header) ? '$header.' : header;
}

String _summarizeMarkdownTables(String text) {
  final lines = text.replaceAll(RegExp(r'\r\n?'), '\n').split('\n');
  final tableLines = <int>{};
  final headers = <int, String>{};

  var index = 1;
  while (index < lines.length) {
    final delimiterRow = _parseMarkdownTableRow(lines[index]);
    final headerRow = _parseMarkdownTableRow(lines[index - 1]);
    if (delimiterRow == null ||
        headerRow == null ||
        !delimiterRow.cells.every(_tableDelimiterCellRe.hasMatch) ||
        headerRow.cells.length != delimiterRow.cells.length ||
        headerRow.blockquoteDepth != delimiterRow.blockquoteDepth) {
      index += 1;
      continue;
    }

    tableLines.add(index - 1);
    tableLines.add(index);
    headers[index - 1] = _speakableTableHeader(headerRow.cells);

    var rowIndex = index + 1;
    for (; rowIndex < lines.length; rowIndex += 1) {
      final bodyRow = _parseMarkdownTableRow(lines[rowIndex]);
      if (bodyRow == null || bodyRow.blockquoteDepth != delimiterRow.blockquoteDepth) {
        break;
      }
      tableLines.add(rowIndex);
    }
    index = rowIndex;
  }

  final out = <String>[];
  for (var i = 0; i < lines.length; i += 1) {
    if (!tableLines.contains(i)) {
      out.add(lines[i]);
    } else {
      final header = headers[i];
      if (header != null && header.isNotEmpty) {
        out.add(header);
      }
    }
  }
  return out.join('\n');
}

String _normalizeLineBreaks(String text) {
  return text
      .replaceAll(RegExp(r'\r\n?'), '\n')
      .replaceAllMapped(RegExp(r'(\p{L})-\n(\p{L})', unicode: true), (m) => '${m.group(1)}${m.group(2)}')
      .replaceAllMapped(_punctuatedParagraphBreakRe, (m) => '${m.group(1)}${m.group(2)} ')
      .replaceAll(_paragraphBreakRe, '. ')
      .replaceAll(_softBreakRe, ' ');
}

/// 把模型回复转成适合朗读的纯文本（Markdown、代码、URL、标识符与表格摘要）。
String sanitizeTextForSpeech(String text) {
  final withoutTables = _summarizeMarkdownTables(text);
  final pre = withoutTables.replaceAll(_lineFinalColonRe, '.');

  final normalized = _normalizeLineBreaks(pre)
      .replaceAll(_fencedCodeRe, '')
      .replaceAll(_thinkingPrefixRe, ' ')
      .replaceAllMapped(_markdownLinkRe, (m) => m.group(1)!)
      .replaceAllMapped(_inlineCodeRe, (m) => m.group(1)!)
      .replaceAll(_urlRe, '')
      .replaceAll(_mediaPathRe, '')
      .replaceAll(_emojiRe, ' ');
  final withoutIdentifiers = _pruneIdentifierTokens(normalized);

  return withoutIdentifiers
      .replaceAll(RegExp(r'^#{1,6}\s+', multiLine: true), '')
      .replaceAll(RegExp(r'[*_~>#]'), '')
      .replaceAll(RegExp(r'^\s*[-+*]\s+', multiLine: true), '')
      .replaceAll(RegExp(r':\s*$'), '.')
      .replaceAll(RegExp(r'\s+'), ' ')
      .trim();
}
