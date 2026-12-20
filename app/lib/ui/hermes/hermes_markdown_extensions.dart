import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'package:flutter_math_fork/flutter_math.dart';
import 'package:markdown/markdown.dart' as md;

import '../theme/theme.dart';

/// 行内富文本扩展：防剧透、荧光笔、上下标、键帽、颜色预览与公式。
class HermesSpoilerSyntax extends md.InlineSyntax {
  HermesSpoilerSyntax() : super(r'\|\|([^\n]+?)\|\|', startCharacter: 0x7c);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-spoiler', match[1]!));
    return true;
  }
}

class HermesHighlightSyntax extends md.InlineSyntax {
  HermesHighlightSyntax() : super(r'(?<![=])==([^\n]+?)==(?!=)', startCharacter: 0x3d);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-highlight', match[1]!));
    return true;
  }
}

class HermesSuperscriptSyntax extends md.InlineSyntax {
  HermesSuperscriptSyntax() : super(r'(?<!\^)\^([^\^\n]+)\^(?!\^)', startCharacter: 0x5e);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-sup', match[1]!));
    return true;
  }
}

class HermesSubscriptSyntax extends md.InlineSyntax {
  HermesSubscriptSyntax() : super(r'(?<!~)~([^~\n]+)~(?!~)', startCharacter: 0x7e);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-sub', match[1]!));
    return true;
  }
}

class HermesKbdSyntax extends md.InlineSyntax {
  HermesKbdSyntax() : super(r'<kbd>([^<\n]+)</kbd>', startCharacter: 0x3c, caseSensitive: false);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-kbd', match[1]!));
    return true;
  }
}

class HermesColorSyntax extends md.InlineSyntax {
  HermesColorSyntax() : super(r'`(#(?:[0-9a-fA-F]{3,4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8}))`', startCharacter: 0x60);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    parser.addNode(md.Element.text('hermes-color', match[1]!));
    return true;
  }
}

/// 脚注引用 `[^id]`，由 HermesMarkdown 在点击时弹出注释内容。
class HermesFootnoteRefSyntax extends md.InlineSyntax {
  HermesFootnoteRefSyntax() : super(r'\[\^([^\]\n]+)\]', startCharacter: 0x5b);

  @override
  bool onMatch(md.InlineParser parser, Match match) {
    final id = match[1]!;
    final element = md.Element.text('hermes-footnote', id);
    element.attributes['id'] = id;
    parser.addNode(element);
    return true;
  }
}

/// 行内公式：支持 `$...$`、`$$...$$` 与 `\(...\)`。
///
/// 手写匹配而不是宽松正则，避免把 `$100`、`$5和$3` 之类的金额误识别为公式。
class HermesMathInlineSyntax extends md.InlineSyntax {
  HermesMathInlineSyntax() : super(r'\$', startCharacter: 0x24);

  @override
  bool tryMatch(md.InlineParser parser, [int? startMatchPos]) {
    final pos = startMatchPos ?? parser.pos;
    if (pos >= parser.source.length || parser.source.codeUnitAt(pos) != 0x24) return false;
    // 转义美元符号
    if (pos > 0 && parser.source.codeUnitAt(pos - 1) == 0x5c) return false;
    final source = parser.source;
    var display = false;
    String? content;
    int consumed = 0;

    if (source.startsWith(r'$$', pos)) {
      final end = source.indexOf(r'$$', pos + 2);
      if (end > pos + 2 && !source.substring(pos + 2, end).contains('\n')) {
        content = source.substring(pos + 2, end);
        display = true;
        consumed = end + 2 - pos;
      }
    } else {
      // 单美元行内公式：闭合 $ 前不能是空白，内容不能跨行。
      final lineEnd = source.indexOf('\n', pos + 1);
      final limit = lineEnd < 0 ? source.length : lineEnd;
      var end = -1;
      for (var i = pos + 1; i < limit; i++) {
        final c = source.codeUnitAt(i);
        if (c == 0x5c) {
          i++;
          continue;
        }
        if (c == 0x24) {
          end = i;
          break;
        }
      }
      if (end > pos + 1) {
        final candidate = source.substring(pos + 1, end);
        if (_looksLikeInlineMath(source, pos, end, candidate)) {
          content = candidate;
          consumed = end + 1 - pos;
        }
      }
    }

    if (content == null) return false;
    parser.writeText();
    final element = md.Element.text('hermes-math', content);
    element.attributes['display'] = display ? 'true' : 'false';
    parser.addNode(element);
    parser.consume(consumed);
    return true;
  }

  static bool _looksLikeInlineMath(String source, int start, int end, String content) {
    if (content.isEmpty) return false;
    if (content.trim() != content) return false;
    if (content.contains('\n')) return false;
    // 闭合 $ 后紧跟数字通常是金额或普通文本，而不是公式。
    if (end + 1 < source.length) {
      final next = source.codeUnitAt(end + 1);
      if (next >= 0x30 && next <= 0x39) return false;
    }
    // 没有 TeX 特征的纯中文金额/句子不当作公式。
    final hasCjk = RegExp(r'[\u3400-\u9fff]').hasMatch(content);
    if (hasCjk && !content.contains(r'\')) return false;
    // `$100` 或 `$5,000` 之类没有运算符/字母的纯数字内容不当作公式。
    if (RegExp(r'^[\d,.\s]+$').hasMatch(content)) return false;
    return true;
  }

  @override
  bool onMatch(md.InlineParser parser, Match match) => false;
}

/// 行内 `\(...\)` 兼容语法。
class HermesParenMathSyntax extends md.InlineSyntax {
  HermesParenMathSyntax() : super(r'\\\(', startCharacter: 0x5c);

  @override
  bool tryMatch(md.InlineParser parser, [int? startMatchPos]) {
    final pos = startMatchPos ?? parser.pos;
    final source = parser.source;
    if (!source.startsWith(r'\(', pos)) return false;
    final end = source.indexOf(r'\)', pos + 2);
    if (end <= pos + 2) return false;
    final content = source.substring(pos + 2, end);
    if (content.contains('\n')) return false;
    parser.writeText();
    final element = md.Element.text('hermes-math', content);
    element.attributes['display'] = 'false';
    parser.addNode(element);
    parser.consume(end + 2 - pos);
    return true;
  }

  @override
  bool onMatch(md.InlineParser parser, Match match) => false;
}

/// 独立公式块：`$$ ... $$` 或 `\[ ... \]`，支持多行。
class HermesMathBlockSyntax extends md.BlockSyntax {
  HermesMathBlockSyntax();

  @override
  RegExp get pattern => RegExp(r'^\s*(?:\$\$|\\\[)');

  @override
  bool canParse(md.BlockParser parser) => pattern.hasMatch(parser.current.content);

  @override
  md.Node? parse(md.BlockParser parser) {
    final first = parser.current.content;
    final opener = first.contains(r'\[') ? r'\[' : r'$$';
    final closer = opener == r'\[' ? r'\]' : r'$$';
    final lines = <String>[];
    var done = false;
    while (!parser.isDone) {
      final line = parser.current.content;
      lines.add(line);
      parser.advance();
      final openIndex = line.indexOf(opener);
      final closeIndex = line.lastIndexOf(closer);
      if ((lines.length > 1 && line.contains(closer)) || (openIndex >= 0 && closeIndex > openIndex)) {
        done = true;
        break;
      }
    }
    final joined = lines.join('\n').trim();
    final start = joined.indexOf(opener);
    final end = start < 0 ? -1 : joined.lastIndexOf(closer);
    final content = (start >= 0 && end > start) ? joined.substring(start + opener.length, end).trim() : joined;
    if (!done) {
      // 流式未闭合时保持可读源码，不吞掉后续内容。
      return md.Element('p', [md.Text(joined)]);
    }
    final element = md.Element.text('hermes-math-block', content);
    element.attributes['display'] = 'true';
    return element;
  }
}

/// GitHub 风格提示卡片：`> [!NOTE]` / `TIP` / `IMPORTANT` / `WARNING` / `CAUTION`。
class HermesAlertBlockSyntax extends md.BlockSyntax {
  HermesAlertBlockSyntax();

  static final _open = RegExp(r'^\s*>\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\]\s*$', caseSensitive: false);

  @override
  RegExp get pattern => _open;

  @override
  bool canParse(md.BlockParser parser) => _open.hasMatch(parser.current.content);

  @override
  md.Node? parse(md.BlockParser parser) {
    final type = _open.firstMatch(parser.current.content)!.group(1)!.toUpperCase();
    parser.advance();
    final lines = <String>[];
    while (!parser.isDone) {
      final line = parser.current.content;
      if (line.trimLeft().startsWith('>')) {
        lines.add(line.trimLeft().replaceFirst(RegExp(r'^>\s?'), ''));
        parser.advance();
      } else {
        break;
      }
    }
    final element = md.Element.text('hermes-alert', lines.join('\n').trim());
    element.attributes['type'] = type;
    return element;
  }
}

/// 可折叠内容：`<details><summary>标题</summary>正文</details>`。
class HermesDetailsBlockSyntax extends md.BlockSyntax {
  HermesDetailsBlockSyntax();

  static final _open = RegExp(r'^\s*<details(?:\s+open)?>\s*$', caseSensitive: false);
  static final _close = RegExp(r'^\s*</details>\s*$', caseSensitive: false);

  @override
  RegExp get pattern => _open;

  @override
  bool canParse(md.BlockParser parser) => _open.hasMatch(parser.current.content);

  @override
  md.Node? parse(md.BlockParser parser) {
    final open = _open.firstMatch(parser.current.content)?.group(0)?.contains(' open') == true;
    parser.advance();
    final lines = <String>[];
    while (!parser.isDone) {
      if (_close.hasMatch(parser.current.content)) {
        parser.advance();
        break;
      }
      lines.add(parser.current.content);
      parser.advance();
    }
    final joined = lines.join('\n');
    final summaryMatch = RegExp(r'<summary>(.*?)</summary>', caseSensitive: false, dotAll: true).firstMatch(joined);
    final summary = summaryMatch?.group(1)?.trim() ?? '展开查看';
    final body = summaryMatch == null
        ? joined.trim()
        : joined.replaceRange(summaryMatch.start, summaryMatch.end, '').trim();
    final element = md.Element.text('hermes-details', body);
    element.attributes['summary'] = summary;
    element.attributes['open'] = open ? 'true' : 'false';
    return element;
  }
}

/// 行内元素 builder 基类：返回 Text.rich，使 span 能被 flutter_markdown_plus
/// 合并到段落文本中，而不是作为 Wrap 的独立子块。
abstract class _InlineSpanBuilder extends MarkdownElementBuilder {
  _InlineSpanBuilder({required this.baseStyle, required this.maxWidth});

  final TextStyle baseStyle;
  final double maxWidth;

  Widget rich(InlineSpan span) => Text.rich(TextSpan(style: baseStyle, children: [span]));

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  );
}

class HermesSpoilerBuilder extends _InlineSpanBuilder {
  HermesSpoilerBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final style = (parentStyle ?? preferredStyle ?? baseStyle).merge(baseStyle);
    return rich(
      WidgetSpan(
        alignment: PlaceholderAlignment.middle,
        child: HermesSpoilerText(text: element.textContent, style: style, maxWidth: maxWidth),
      ),
    );
  }
}

class HermesHighlightBuilder extends _InlineSpanBuilder {
  HermesHighlightBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final scheme = Theme.of(context).colorScheme;
    final dark = Theme.of(context).brightness == Brightness.dark;
    final style = (parentStyle ?? preferredStyle ?? baseStyle).copyWith(
      backgroundColor: scheme.primary.withValues(alpha: dark ? 0.30 : 0.22),
    );
    return rich(TextSpan(text: element.textContent, style: style));
  }
}

class HermesSupBuilder extends _InlineSpanBuilder {
  HermesSupBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final style = (parentStyle ?? preferredStyle ?? baseStyle).copyWith(
      fontSize: (parentStyle ?? baseStyle).fontSize! * 0.72,
    );
    return rich(
      WidgetSpan(
        alignment: PlaceholderAlignment.top,
        child: Transform.translate(
          offset: const Offset(0, -2),
          child: Text(element.textContent, style: style),
        ),
      ),
    );
  }
}

class HermesSubBuilder extends _InlineSpanBuilder {
  HermesSubBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final style = (parentStyle ?? preferredStyle ?? baseStyle).copyWith(
      fontSize: (parentStyle ?? baseStyle).fontSize! * 0.72,
    );
    return rich(
      WidgetSpan(
        alignment: PlaceholderAlignment.bottom,
        child: Transform.translate(
          offset: const Offset(0, 2),
          child: Text(element.textContent, style: style),
        ),
      ),
    );
  }
}

class HermesKbdBuilder extends _InlineSpanBuilder {
  HermesKbdBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final scheme = Theme.of(context).colorScheme;
    final base = parentStyle ?? preferredStyle ?? baseStyle;
    final keyStyle = base.copyWith(
      fontFamily: 'JetBrainsMono',
      fontSize: (base.fontSize ?? 15) * 0.78,
      height: 1.2,
      fontWeight: FontWeight.w600,
    );
    return rich(
      WidgetSpan(
        alignment: PlaceholderAlignment.middle,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1.5),
          decoration: BoxDecoration(
            color: scheme.surfaceContainerHighest,
            borderRadius: BorderRadius.circular(5),
            border: Border.all(color: scheme.outlineVariant),
            boxShadow: [
              BoxShadow(color: scheme.shadow.withValues(alpha: 0.12), offset: const Offset(0, 1), blurRadius: 1),
            ],
          ),
          child: Text(element.textContent, style: keyStyle),
        ),
      ),
    );
  }
}

class HermesColorBuilder extends _InlineSpanBuilder {
  HermesColorBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final hex = element.textContent.trim();
    final color = parseHermesHexColor(hex);
    if (color == null) return null;
    final base = parentStyle ?? preferredStyle ?? baseStyle;
    final scheme = Theme.of(context).colorScheme;
    return rich(
      TextSpan(
        children: [
          WidgetSpan(
            alignment: PlaceholderAlignment.middle,
            child: Container(
              width: 12,
              height: 12,
              margin: const EdgeInsets.only(right: 4),
              decoration: BoxDecoration(
                color: color,
                borderRadius: BorderRadius.circular(3),
                border: Border.all(color: scheme.outlineVariant, width: 0.7),
              ),
            ),
          ),
          TextSpan(
            text: hex,
            style: base.copyWith(
              fontFamily: 'JetBrainsMono',
              fontSize: (base.fontSize ?? 15) * 0.88,
              backgroundColor: scheme.surfaceContainerHighest,
            ),
          ),
        ],
      ),
    );
  }
}

Color? parseHermesHexColor(String value) {
  final raw = value.startsWith('#') ? value.substring(1) : value;
  String? hex;
  if (raw.length == 3) {
    hex = 'FF${raw.split('').map((c) => '$c$c').join()}';
  } else if (raw.length == 4) {
    final expanded = raw.split('').map((c) => '$c$c').join();
    hex = '${expanded.substring(6, 8)}${expanded.substring(0, 6)}';
  } else if (raw.length == 6) {
    hex = 'FF$raw';
  } else if (raw.length == 8) {
    hex = '${raw.substring(6, 8)}${raw.substring(0, 6)}';
  }
  if (hex == null) return null;
  final parsed = int.tryParse(hex, radix: 16);
  return parsed == null ? null : Color(parsed);
}

class HermesMathBuilder extends _InlineSpanBuilder {
  HermesMathBuilder({required super.baseStyle, required super.maxWidth});

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final display = element.attributes['display'] == 'true';
    final style = (parentStyle ?? preferredStyle ?? baseStyle).merge(baseStyle);
    final child = HermesMathView(expression: element.textContent, display: display, style: style, maxWidth: maxWidth);
    return rich(WidgetSpan(alignment: PlaceholderAlignment.middle, child: child));
  }
}

class HermesMathBlockBuilder extends MarkdownElementBuilder {
  HermesMathBlockBuilder({required this.baseStyle, required this.maxWidth});

  final TextStyle baseStyle;
  final double maxWidth;

  @override
  bool isBlockElement() => true;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    return HermesMathView(expression: element.textContent, display: true, style: baseStyle, maxWidth: maxWidth);
  }
}

/// 防剧透遮罩：点击揭晓/再次隐藏；隐藏期间不暴露文本语义。
class HermesSpoilerText extends StatefulWidget {
  const HermesSpoilerText({super.key, required this.text, required this.style, required this.maxWidth});

  final String text;
  final TextStyle style;
  final double maxWidth;

  @override
  State<HermesSpoilerText> createState() => _HermesSpoilerTextState();
}

class _HermesSpoilerTextState extends State<HermesSpoilerText> {
  bool _revealed = false;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final painter = TextPainter(
      text: TextSpan(text: widget.text, style: widget.style),
      textDirection: TextDirection.ltr,
      maxLines: null,
    )..layout(maxWidth: widget.maxWidth.clamp(32, double.infinity));
    final size = Size(painter.width.clamp(18.0, widget.maxWidth), painter.height.clamp(18.0, double.infinity));
    painter.dispose();
    return Semantics(
      button: true,
      label: _revealed ? null : '隐藏内容，点击揭晓',
      excludeSemantics: !_revealed,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: () => setState(() => _revealed = !_revealed),
        child: AnimatedSwitcher(
          duration: const Duration(milliseconds: 160),
          child: _revealed
              ? Text(widget.text, key: const ValueKey('revealed'), style: widget.style)
              : Container(
                  key: const ValueKey('hidden'),
                  width: size.width,
                  height: size.height,
                  decoration: BoxDecoration(
                    color: scheme.surfaceContainerHighest,
                    borderRadius: BorderRadius.circular(5),
                    border: Border.all(color: scheme.outlineVariant.withValues(alpha: 0.7)),
                  ),
                  child: const Center(child: Icon(Icons.visibility_off_rounded, size: 13, color: Colors.grey)),
                ),
        ),
      ),
    );
  }
}

/// 数学公式视图：支持横向滚动与长按复制 LaTeX。
class HermesMathView extends StatelessWidget {
  const HermesMathView({
    super.key,
    required this.expression,
    required this.display,
    required this.style,
    required this.maxWidth,
  });

  final String expression;
  final bool display;
  final TextStyle style;
  final double maxWidth;

  Future<void> _copy(BuildContext context) async {
    try {
      await Clipboard.setData(ClipboardData(text: expression));
    } catch (_) {
      if (context.mounted) {
        ScaffoldMessenger.maybeOf(context)
            ?.showSnackBar(const SnackBar(content: Text('复制失败'), behavior: SnackBarBehavior.floating));
      }
      return;
    }
    if (!context.mounted) return;
    ScaffoldMessenger.maybeOf(context)
        ?.showSnackBar(const SnackBar(content: Text('公式已复制'), behavior: SnackBarBehavior.floating));
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final math = Math.tex(
      expression,
      mathStyle: display ? MathStyle.display : MathStyle.text,
      textStyle: style,
      onErrorFallback: (error) => Text(
        display ? '\$\$$expression\$\$' : '\$$expression\$',
        style: style.copyWith(
          color: scheme.error,
          fontFamily: 'JetBrainsMono',
          fontSize: (style.fontSize ?? 15) * 0.88,
        ),
      ),
    );
    final child = GestureDetector(
      behavior: HitTestBehavior.translucent,
      onLongPress: () => unawaited(_copy(context)),
      child: math,
    );
    if (display) {
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Center(
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: ConstrainedBox(
              constraints: BoxConstraints(maxWidth: maxWidth),
              child: child,
            ),
          ),
        ),
      );
    }
    return ConstrainedBox(
      constraints: BoxConstraints(maxWidth: maxWidth.clamp(32, double.infinity)),
      child: SingleChildScrollView(scrollDirection: Axis.horizontal, child: child),
    );
  }
}

class HermesAlertBuilder extends MarkdownElementBuilder {
  HermesAlertBuilder({required this.renderMarkdown, required this.baseStyle});

  final Widget Function(String text) renderMarkdown;
  final TextStyle baseStyle;

  @override
  bool isBlockElement() => true;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    return HermesAlertCard(
      type: element.attributes['type'] ?? 'NOTE',
      baseStyle: baseStyle,
      child: renderMarkdown(element.textContent),
    );
  }
}

class HermesAlertCard extends StatelessWidget {
  const HermesAlertCard({super.key, required this.type, required this.child, required this.baseStyle});

  final String type;
  final Widget child;
  final TextStyle baseStyle;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = Theme.of(context).extension<AppColors>();
    final (title, icon, color) = switch (type) {
      'TIP' => ('提示', Icons.lightbulb_outline_rounded, colors?.success ?? scheme.primary),
      'IMPORTANT' => ('重要', Icons.priority_high_rounded, scheme.primary),
      'WARNING' => ('警告', Icons.warning_amber_rounded, colors?.warning ?? scheme.error),
      'CAUTION' => ('注意', Icons.report_problem_outlined, colors?.danger ?? scheme.error),
      _ => ('说明', Icons.info_outline_rounded, colors?.info ?? scheme.primary),
    };
    return Container(
      margin: const EdgeInsets.only(bottom: 4),
      padding: const EdgeInsets.fromLTRB(12, 9, 12, 10),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.09),
        borderRadius: BorderRadius.circular(12),
        border: Border(left: BorderSide(color: color, width: 3)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Icon(icon, size: 17, color: color),
              const SizedBox(width: 6),
              Text(
                title,
                style: baseStyle.copyWith(
                  fontWeight: FontWeight.w700,
                  color: color,
                  fontSize: (baseStyle.fontSize ?? 15) * 0.88,
                ),
              ),
            ],
          ),
          const SizedBox(height: 4),
          child,
        ],
      ),
    );
  }
}

class HermesDetailsBuilder extends MarkdownElementBuilder {
  HermesDetailsBuilder({required this.renderMarkdown, required this.baseStyle});

  final Widget Function(String text) renderMarkdown;
  final TextStyle baseStyle;

  @override
  bool isBlockElement() => true;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    return HermesDetailsCard(
      summary: element.attributes['summary'] ?? '展开查看',
      initiallyExpanded: element.attributes['open'] == 'true',
      baseStyle: baseStyle,
      child: renderMarkdown(element.textContent),
    );
  }
}

class HermesDetailsCard extends StatefulWidget {
  const HermesDetailsCard({
    super.key,
    required this.summary,
    required this.child,
    required this.baseStyle,
    this.initiallyExpanded = false,
  });

  final String summary;
  final Widget child;
  final TextStyle baseStyle;
  final bool initiallyExpanded;

  @override
  State<HermesDetailsCard> createState() => _HermesDetailsCardState();
}

class _HermesDetailsCardState extends State<HermesDetailsCard> {
  late bool _open;

  @override
  void initState() {
    super.initState();
    _open = widget.initiallyExpanded;
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      margin: const EdgeInsets.only(bottom: 4),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: () => setState(() => _open = !_open),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
              child: Row(
                children: [
                  Icon(_open ? Icons.expand_less_rounded : Icons.expand_more_rounded, size: 18, color: scheme.primary),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      widget.summary,
                      style: widget.baseStyle.copyWith(fontWeight: FontWeight.w600, color: scheme.onSurface),
                    ),
                  ),
                ],
              ),
            ),
          ),
          if (_open) Padding(padding: const EdgeInsets.fromLTRB(12, 0, 12, 10), child: widget.child),
        ],
      ),
    );
  }
}

/// 从源 Markdown 中提取脚注定义，供点击 `#fn-*` 引用时展示。
Map<String, String> parseHermesFootnotes(String source) {
  final result = <String, String>{};
  final lines = source.split('\n');
  var inFence = false;
  String? currentLabel;
  final buffer = <String>[];

  void flush() {
    if (currentLabel != null) {
      result[currentLabel!] = buffer.join('\n').trim();
    }
    currentLabel = null;
    buffer.clear();
  }

  final def = RegExp(r'^\[\^([^\]]+)\]:\s*(.*)$');
  for (final line in lines) {
    final trimmed = line.trimLeft();
    if (trimmed.startsWith('```') || trimmed.startsWith('~~~')) {
      inFence = !inFence;
      if (currentLabel != null) flush();
      continue;
    }
    if (inFence) continue;
    final match = def.firstMatch(line);
    if (match != null) {
      flush();
      currentLabel = match.group(1)!;
      buffer.add(match.group(2) ?? '');
      continue;
    }
    if (currentLabel != null) {
      if (line.startsWith('    ') || line.startsWith('\t')) {
        buffer.add(line.replaceFirst(RegExp(r'^(?: {4}|\t)'), ''));
      } else if (line.trim().isEmpty) {
        flush();
      } else {
        flush();
      }
    }
  }
  flush();
  return result;
}

/// 把脚注引用显示为可点击上标；内容在点击时由 HermesMarkdown 弹层展示。
class HermesFootnoteBuilder extends _InlineSpanBuilder {
  HermesFootnoteBuilder({required super.baseStyle, required super.maxWidth, required this.onTap});

  final void Function(String id) onTap;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final id = element.attributes['id'] ?? element.textContent;
    final scheme = Theme.of(context).colorScheme;
    final base = parentStyle ?? preferredStyle ?? baseStyle;
    final style = base.copyWith(
      fontSize: (base.fontSize ?? 15) * 0.74,
      color: scheme.primary,
      fontWeight: FontWeight.w700,
    );
    return rich(
      WidgetSpan(
        alignment: PlaceholderAlignment.top,
        child: GestureDetector(
          key: ValueKey('hermes-footnote-$id'),
          onTap: () => onTap(id),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 2),
            child: Text('[$id]', style: style),
          ),
        ),
      ),
    );
  }
}

void showHermesFootnoteSheet(BuildContext context, String id, Map<String, String> footnotes) {
  final text = footnotes[id] ?? '';
  showModalBottomSheet<void>(
    context: context,
    showDragHandle: true,
    builder: (sheetContext) => SafeArea(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 4, 20, 24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '注释 $id',
              style: TextStyle(fontWeight: FontWeight.w700, color: Theme.of(sheetContext).colorScheme.onSurface),
            ),
            const SizedBox(height: 8),
            Text(
              text.isEmpty ? '未找到注释内容' : text,
              style: TextStyle(color: Theme.of(sheetContext).colorScheme.onSurfaceVariant),
            ),
          ],
        ),
      ),
    ),
  );
}
