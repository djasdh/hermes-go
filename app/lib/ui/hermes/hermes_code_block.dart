import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:re_highlight/languages/all.dart';
import 'package:re_highlight/re_highlight.dart';

import '../theme/theme.dart';

/// 把围栏语言别名归一到 re_highlight 的语言名。
String? normalizeHermesCodeLanguage(String? language) {
  final raw = (language ?? '').trim().toLowerCase();
  if (raw.isEmpty) return null;
  const aliases = <String, String>{
    'js': 'javascript',
    'jsx': 'javascript',
    'ts': 'typescript',
    'tsx': 'typescript',
    'py': 'python',
    'python3': 'python',
    'sh': 'bash',
    'shell': 'bash',
    'zsh': 'bash',
    'console': 'bash',
    'yml': 'yaml',
    'md': 'markdown',
    'html': 'xml',
    'htm': 'xml',
    'svg': 'xml',
    'c++': 'cpp',
    'cc': 'cpp',
    'hpp': 'cpp',
    'c#': 'csharp',
    'cs': 'csharp',
    'kt': 'kotlin',
    'kts': 'kotlin',
    'rs': 'rust',
    'rb': 'ruby',
    'golang': 'go',
    'jsonc': 'json',
    'text': 'plaintext',
    'txt': 'plaintext',
  };
  return aliases[raw] ?? raw;
}

/// 纯 Dart 代码高亮，复用项目已有的 `codeHighlightTheme` 主题映射。
class HermesSyntaxHighlighter {
  HermesSyntaxHighlighter._();

  static final Highlight _highlight = _create();

  static Highlight _create() {
    final highlight = Highlight();
    highlight.registerLanguages(builtinAllLanguages);
    return highlight;
  }

  static bool supports(String? language) {
    final normalized = normalizeHermesCodeLanguage(language);
    return normalized != null && _highlight.getLanguage(normalized) != null;
  }

  static TextSpan? highlight({
    required String code,
    required String? language,
    required TextStyle baseStyle,
    required Map<String, TextStyle> theme,
  }) {
    final normalized = normalizeHermesCodeLanguage(language);
    if (normalized == null || _highlight.getLanguage(normalized) == null) return null;
    try {
      final result = _highlight.highlight(code: code, language: normalized);
      final renderer = TextSpanRenderer(baseStyle, theme);
      result.render(renderer);
      return renderer.span;
    } catch (_) {
      return null;
    }
  }
}

/// 把带样式的 [TextSpan] 按换行拆成逐行，保留高亮样式。
List<List<InlineSpan>> splitTextSpanByLines(InlineSpan span, {TextStyle? baseStyle}) {
  final lines = <List<InlineSpan>>[[]];

  void addText(String text, TextStyle? style) {
    final parts = text.split('\n');
    for (var i = 0; i < parts.length; i++) {
      if (i > 0) lines.add(<InlineSpan>[]);
      if (parts[i].isNotEmpty) {
        lines.last.add(TextSpan(text: parts[i], style: style));
      }
    }
  }

  void walk(InlineSpan node, TextStyle? inherited) {
    if (node is TextSpan) {
      final style = node.style == null ? inherited : (inherited?.merge(node.style) ?? node.style);
      if (node.text != null && node.text!.isNotEmpty) addText(node.text!, style);
      for (final child in node.children ?? const <InlineSpan>[]) {
        walk(child, style);
      }
    } else if (node is WidgetSpan) {
      lines.last.add(WidgetSpan(alignment: node.alignment, child: node.child));
    }
  }

  walk(span, baseStyle);
  return lines;
}

/// 围栏代码块卡片：语法高亮、语言标签、复制、折叠、全屏、行号与换行。
class HermesCodeBlock extends StatefulWidget {
  const HermesCodeBlock({
    super.key,
    required this.code,
    required this.language,
    required this.wrap,
    required this.showLineNumbers,
    this.selectable = true,
    this.fullscreen = false,
    this.maxLinesBeforeFold = 24,
    this.visibleLinesWhenFolded = 12,
    this.initialExpanded = false,
  });

  final String code;
  final String? language;
  final bool wrap;
  final bool showLineNumbers;
  final bool selectable;
  final bool fullscreen;
  final int maxLinesBeforeFold;
  final int visibleLinesWhenFolded;
  final bool initialExpanded;

  @override
  State<HermesCodeBlock> createState() => _HermesCodeBlockState();
}

class _HermesCodeBlockState extends State<HermesCodeBlock> {
  late bool _expanded;
  late bool _wrap;

  @override
  void initState() {
    super.initState();
    _expanded = widget.initialExpanded || widget.fullscreen;
    _wrap = widget.wrap;
  }

  @override
  void didUpdateWidget(HermesCodeBlock oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.wrap != widget.wrap) _wrap = widget.wrap;
    if (oldWidget.code != widget.code && widget.fullscreen) _expanded = true;
  }

  String get _displayLanguage {
    final raw = (widget.language ?? '').trim();
    return raw.isEmpty ? '代码' : raw;
  }

  TextSpan _buildHighlighted(BuildContext context) {
    final theme = Theme.of(context);
    final base = _codeStyle(context);
    final themeMap = codeHighlightTheme(theme.brightness);
    final highlighted = HermesSyntaxHighlighter.highlight(
      code: widget.code,
      language: widget.language,
      baseStyle: base,
      theme: themeMap,
    );
    return highlighted ?? TextSpan(text: widget.code, style: base);
  }

  TextStyle _codeStyle(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = Theme.of(context).extension<AppColors>();
    final fs = 13.5;
    return TextStyle(
      fontFamily: 'JetBrainsMono',
      fontSize: fs,
      height: 1.5,
      color: colors?.codeWellFg ?? scheme.onSurface,
    );
  }

  TextStyle _lineNumberStyle(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = Theme.of(context).extension<AppColors>();
    return _codeStyle(context).copyWith(color: colors?.lineNumberFg ?? scheme.onSurfaceVariant.withValues(alpha: 0.55));
  }

  Future<void> _copy() async {
    try {
      await Clipboard.setData(ClipboardData(text: widget.code));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.maybeOf(context)
            ?.showSnackBar(const SnackBar(content: Text('复制失败'), behavior: SnackBarBehavior.floating));
      }
      return;
    }
    if (!mounted) return;
    ScaffoldMessenger.maybeOf(context)
        ?.showSnackBar(const SnackBar(content: Text('代码已复制'), behavior: SnackBarBehavior.floating));
  }

  void _openFullscreen() {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        fullscreenDialog: true,
        builder: (_) => _HermesCodeFullscreenPage(
          code: widget.code,
          language: widget.language,
          wrap: _wrap,
          showLineNumbers: widget.showLineNumbers,
        ),
      ),
    );
  }

  Widget _buildLine(
    BuildContext context,
    List<InlineSpan> spans, {
    required int index,
    required bool wrap,
    required TextStyle codeStyle,
    required TextStyle lineNumberStyle,
    required double lineHeight,
    required double gutterWidth,
    required double gap,
  }) {
    final colors = Theme.of(context).extension<AppColors>();
    final lineText = spans.isEmpty
        ? Text.rich(
            TextSpan(text: ' ', style: codeStyle),
            softWrap: wrap,
            maxLines: wrap ? null : 1,
          )
        : Text.rich(
            TextSpan(children: spans, style: codeStyle),
            softWrap: wrap,
            maxLines: wrap ? null : 1,
          );
    final line = widget.showLineNumbers
        ? Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: wrap ? MainAxisSize.max : MainAxisSize.min,
            children: [
              SizedBox(
                width: gutterWidth,
                child: Text(
                  '${index + 1}',
                  textAlign: TextAlign.right,
                  softWrap: false,
                  maxLines: 1,
                  style: lineNumberStyle,
                ),
              ),
              SizedBox(width: gap),
              if (wrap)
                Expanded(
                  child: ConstrainedBox(
                    constraints: BoxConstraints(minHeight: lineHeight),
                    child: lineText,
                  ),
                )
              else
                lineText,
            ],
          )
        : lineText;
    final diff = normalizeHermesCodeLanguage(widget.language) == 'diff';
    if (!diff || colors == null || spans.isEmpty) return line;
    // diff 行背景由 re_highlight 的 addition/deletion scope 负责；这里只
    // 为纯文本回退（没有高亮结果）补一层轻量行底色。
    final raw = spans.map((s) => s is TextSpan ? (s.text ?? '') : '').join();
    if (raw.startsWith('+') && !raw.startsWith('+++')) {
      return DecoratedBox(
        decoration: BoxDecoration(color: colors.diffAddBg.withValues(alpha: 0.35)),
        child: line,
      );
    }
    if (raw.startsWith('-') && !raw.startsWith('---')) {
      return DecoratedBox(
        decoration: BoxDecoration(color: colors.diffDelBg.withValues(alpha: 0.35)),
        child: line,
      );
    }
    return line;
  }

  Widget _buildCodeBody(BuildContext context, {required bool fullscreen}) {
    final codeStyle = _codeStyle(context);
    final lineNumberStyle = _lineNumberStyle(context);
    final highlighted = _buildHighlighted(context);
    final allLines = splitTextSpanByLines(highlighted, baseStyle: codeStyle);
    final lineCount = allLines.length;
    final foldable = !fullscreen && lineCount > widget.maxLinesBeforeFold;
    final folded = foldable && !_expanded;
    final visibleCount = folded ? widget.visibleLinesWhenFolded.clamp(1, lineCount) : lineCount;
    final visibleLines = allLines.take(visibleCount).toList(growable: false);
    final fs = codeStyle.fontSize ?? 13.5;
    final lineHeight = fs * (codeStyle.height ?? 1.45);
    final gutterWidth = lineCount.toString().length * fs * 0.66 + 8.0;
    final gap = (fs * 0.75).clamp(6.0, 14.0);

    Widget linesWidget;
    if (widget.showLineNumbers || normalizeHermesCodeLanguage(widget.language) == 'diff') {
      final column = Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: _wrap ? CrossAxisAlignment.stretch : CrossAxisAlignment.start,
        children: [
          for (var i = 0; i < visibleLines.length; i++)
            _buildLine(
              context,
              visibleLines[i],
              index: i,
              wrap: _wrap,
              codeStyle: codeStyle,
              lineNumberStyle: lineNumberStyle,
              lineHeight: lineHeight,
              gutterWidth: gutterWidth,
              gap: gap,
            ),
        ],
      );
      linesWidget = _wrap ? column : SingleChildScrollView(scrollDirection: Axis.horizontal, child: column);
    } else if (_wrap) {
      final children = <InlineSpan>[];
      for (var i = 0; i < visibleLines.length; i++) {
        if (i > 0) children.add(const TextSpan(text: '\n'));
        children.addAll(visibleLines[i]);
      }
      linesWidget = Text.rich(TextSpan(children: children), style: codeStyle, softWrap: true);
    } else {
      final content = folded
          ? Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                for (final line in visibleLines)
                  Text.rich(TextSpan(children: line, style: codeStyle), softWrap: false, maxLines: 1),
              ],
            )
          : Text.rich(highlighted, style: codeStyle, softWrap: false);
      linesWidget = SingleChildScrollView(scrollDirection: Axis.horizontal, child: content);
    }

    final remaining = lineCount - visibleCount;
    final content = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Padding(padding: const EdgeInsets.fromLTRB(12, 10, 12, 10), child: linesWidget),
        if (foldable)
          InkWell(
            key: const ValueKey('hermes-code-fold'),
            onTap: () => setState(() => _expanded = !_expanded),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
              child: Row(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  Icon(
                    folded ? Icons.expand_more_rounded : Icons.expand_less_rounded,
                    size: 17,
                    color: Theme.of(context).colorScheme.primary,
                  ),
                  const SizedBox(width: 5),
                  Text(
                    folded ? '展开剩余 $remaining 行' : '收起代码',
                    style: TextStyle(
                      fontSize: 12.5,
                      fontWeight: FontWeight.w600,
                      color: Theme.of(context).colorScheme.primary,
                    ),
                  ),
                ],
              ),
            ),
          ),
      ],
    );

    return content;
  }

  Widget _buildCard(BuildContext context, {required bool fullscreen}) {
    final scheme = Theme.of(context).colorScheme;
    final colors = Theme.of(context).extension<AppColors>();
    final bg = colors?.codeWellBg ?? scheme.surfaceContainerHighest;
    final headerBg = colors?.codeWellHeader ?? scheme.surfaceContainerHigh;
    final border = colors?.codeWellBorder ?? scheme.outlineVariant;
    final header = Row(
      children: [
        Icon(Icons.code_rounded, size: 15, color: scheme.onSurfaceVariant),
        const SizedBox(width: 6),
        Expanded(
          child: Text(
            _displayLanguage,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
          ),
        ),
        _headerAction(
          key: const ValueKey('hermes-code-wrap'),
          tooltip: _wrap ? '关闭自动换行' : '自动换行',
          icon: _wrap ? Icons.wrap_text_rounded : Icons.notes_rounded,
          onTap: () => setState(() => _wrap = !_wrap),
        ),
        _headerAction(key: const ValueKey('hermes-code-copy'), tooltip: '复制代码', icon: Icons.copy_rounded, onTap: _copy),
        if (!fullscreen)
          _headerAction(
            key: const ValueKey('hermes-code-fullscreen'),
            tooltip: '全屏查看',
            icon: Icons.open_in_full_rounded,
            onTap: _openFullscreen,
          ),
      ],
    );

    final card = ClipRRect(
      borderRadius: BorderRadius.circular(12),
      child: DecoratedBox(
        decoration: BoxDecoration(
          color: bg,
          border: Border.all(color: border),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            ColoredBox(
              color: headerBg,
              child: Padding(padding: const EdgeInsets.fromLTRB(10, 5, 4, 5), child: header),
            ),
            if (fullscreen)
              Expanded(child: SingleChildScrollView(child: _buildCodeBody(context, fullscreen: true)))
            else
              _buildCodeBody(context, fullscreen: false),
          ],
        ),
      ),
    );
    return card;
  }

  Widget _headerAction({
    required Key key,
    required String tooltip,
    required IconData icon,
    required VoidCallback onTap,
  }) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: InkWell(
        key: key,
        borderRadius: BorderRadius.circular(7),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.all(5),
          child: Icon(icon, size: 15, color: scheme.onSurfaceVariant),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (widget.fullscreen) {
      return _buildCard(context, fullscreen: true);
    }
    return _buildCard(context, fullscreen: false);
  }
}

class _HermesCodeFullscreenPage extends StatelessWidget {
  const _HermesCodeFullscreenPage({
    required this.code,
    required this.language,
    required this.wrap,
    required this.showLineNumbers,
  });

  final String code;
  final String? language;
  final bool wrap;
  final bool showLineNumbers;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      backgroundColor: scheme.surface,
      appBar: AppBar(
        backgroundColor: scheme.surface,
        foregroundColor: scheme.onSurface,
        title: Text((language ?? '').trim().isEmpty ? '代码' : language!.trim()),
      ),
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 4, 12, 12),
          child: HermesCodeBlock(
            code: code,
            language: language,
            wrap: wrap,
            showLineNumbers: showLineNumbers,
            fullscreen: true,
          ),
        ),
      ),
    );
  }
}
