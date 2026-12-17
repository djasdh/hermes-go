import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';

/// 围栏代码块（`pre`）自定义渲染：支持自动换行与左侧行号列。
///
/// 外层容器（背景 / 边框 / 圆角）仍由 flutter_markdown_plus 的
/// `codeblockDecoration` 提供；这里只负责内部排版。
class _HermesCodeBlockBuilder extends MarkdownElementBuilder {
  _HermesCodeBlockBuilder({
    required this.codeStyle,
    required this.lineNumberStyle,
    required this.wrap,
    required this.showLineNumbers,
    required this.selectable,
    required this.padding,
  });

  final TextStyle codeStyle;
  final TextStyle lineNumberStyle;
  final bool wrap;
  final bool showLineNumbers;
  final bool selectable;
  final EdgeInsets padding;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    dynamic element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final String raw = ((element.textContent as String?) ?? '').replaceAll('\r\n', '\n');
    var code = raw;
    // 围栏代码块通常自带一个结尾换行，不代表额外空行。
    if (code.endsWith('\n')) {
      code = code.substring(0, code.length - 1);
    }

    if (!showLineNumbers) {
      final Widget text = selectable
          ? SelectableText(code, style: codeStyle)
          : Text(code, softWrap: wrap, style: codeStyle);
      if (wrap) {
        return Padding(padding: padding, child: text);
      }
      return SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: Padding(padding: padding, child: text),
      );
    }

    final lines = code.split('\n');
    final fontSize = codeStyle.fontSize ?? 13;
    final lineHeight = fontSize * (codeStyle.height ?? 1.45);
    final gutterWidth = lines.length.toString().length * fontSize * 0.66 + 8.0;
    final gap = SizedBox(width: (fontSize * 0.75).clamp(6.0, 14.0));

    final rows = <Widget>[];
    for (var i = 0; i < lines.length; i++) {
      final line = lines[i];
      final Widget codeChild;
      if (wrap) {
        final Widget lineWidget = selectable
            ? SelectableText(line, style: codeStyle)
            : Text(line, softWrap: true, style: codeStyle);
        codeChild = Expanded(
          child: ConstrainedBox(
            constraints: BoxConstraints(minHeight: lineHeight),
            child: lineWidget,
          ),
        );
      } else {
        codeChild = Text(line, softWrap: false, maxLines: 1, style: codeStyle);
      }
      rows.add(
        Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: wrap ? MainAxisSize.max : MainAxisSize.min,
          children: [
            SizedBox(
              width: gutterWidth,
              child: Text(
                '${i + 1}',
                textAlign: TextAlign.right,
                softWrap: false,
                maxLines: 1,
                style: lineNumberStyle,
              ),
            ),
            gap,
            codeChild,
          ],
        ),
      );
    }

    final column = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: wrap ? CrossAxisAlignment.stretch : CrossAxisAlignment.start,
      children: rows,
    );
    if (wrap) {
      return Padding(padding: padding, child: column);
    }
    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: Padding(padding: padding, child: column),
    );
  }
}

/// Markdown 渲染器（基于 flutter_markdown_plus，原 flutter_markdown 的延续）。
///
/// 支持标题、段落、粗体 / 斜体 / 删除线、无序 / 有序 / 任务列表、引用、链接、
/// 表格、分隔线、行内代码与围栏代码块；样式跟随当前莱茵主题，可选中复制。
/// 既用于助手消息，也可作为 Markdown 文档的通用视图。
class HermesMarkdown extends StatelessWidget {
  const HermesMarkdown(
    this.text, {
    super.key,
    this.style,
    this.selectable = true,
    this.wrapCodeBlocks = false,
    this.showCodeLineNumbers = false,
  });

  final String text;
  final TextStyle? style;
  final bool selectable;

  /// 围栏代码块是否自动换行（关闭时横向滚动，不撑破页面）。
  final bool wrapCodeBlocks;

  /// 围栏代码块左侧是否显示行号列（1, 2, 3…）。
  final bool showCodeLineNumbers;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final base = (style ?? TextStyle(fontSize: 15.5, height: 1.6, color: scheme.onSurface)).copyWith(
      color: style?.color ?? scheme.onSurface,
    );
    final fs = base.fontSize ?? 15.5;
    final cellBase = base.copyWith(fontSize: fs - 1, height: 1.45);
    final codeBase = TextStyle(
      fontFamily: 'JetBrainsMono',
      fontSize: fs - 2,
      height: 1.5,
      color: scheme.onSurface,
    );
    final h1 = base.copyWith(fontSize: fs + 8, fontWeight: FontWeight.w700, height: 1.3);
    final h2 = base.copyWith(fontSize: fs + 5, fontWeight: FontWeight.w700, height: 1.3);
    final h3 = base.copyWith(fontSize: fs + 3, fontWeight: FontWeight.w700, height: 1.35);
    final h4 = base.copyWith(fontSize: fs + 1, fontWeight: FontWeight.w700, height: 1.4);
    final h5 = base.copyWith(fontSize: fs, fontWeight: FontWeight.w700, height: 1.4);
    final h6 = base.copyWith(fontSize: fs - 1, fontWeight: FontWeight.w700, height: 1.4, color: scheme.onSurfaceVariant);
    final rule = BorderSide(color: scheme.outlineVariant, width: 1);

    final styleSheet = MarkdownStyleSheet(
      p: base,
      pPadding: const EdgeInsets.only(bottom: 4),
      a: base.copyWith(
        color: scheme.primary,
        decoration: TextDecoration.underline,
        decorationColor: scheme.primary.withValues(alpha: 0.5),
      ),
      em: base.copyWith(fontStyle: FontStyle.italic),
      strong: base.copyWith(fontWeight: FontWeight.w700),
      del: base.copyWith(decoration: TextDecoration.lineThrough),
      code: codeBase.copyWith(
        fontSize: fs - 1.5,
        backgroundColor: scheme.surfaceContainerHighest,
      ),
      h1: h1,
      h2: h2,
      h3: h3,
      h4: h4,
      h5: h5,
      h6: h6,
      h1Padding: const EdgeInsets.only(top: 8, bottom: 4),
      h2Padding: const EdgeInsets.only(top: 8, bottom: 3),
      h3Padding: const EdgeInsets.only(top: 6, bottom: 2),
      h4Padding: const EdgeInsets.only(top: 6, bottom: 2),
      h5Padding: const EdgeInsets.only(top: 4, bottom: 2),
      h6Padding: const EdgeInsets.only(top: 4, bottom: 2),
      blockSpacing: 8,
      listIndent: 22,
      listBullet: base,
      listBulletPadding: const EdgeInsets.only(right: 6),
      blockquote: base.copyWith(color: scheme.onSurfaceVariant),
      blockquotePadding: const EdgeInsets.fromLTRB(12, 8, 10, 8),
      blockquoteDecoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
        borderRadius: BorderRadius.circular(10),
        border: Border(left: BorderSide(color: scheme.primary, width: 3)),
      ),
      codeblockPadding: const EdgeInsets.all(12),
      codeblockDecoration: BoxDecoration(
        color: scheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: scheme.outlineVariant),
      ),
      horizontalRuleDecoration: BoxDecoration(border: Border(top: rule)),
      tableHead: cellBase.copyWith(fontWeight: FontWeight.w700, color: scheme.onSurface),
      tableBody: cellBase,
      tableHeadAlign: TextAlign.left,
      tableBorder: TableBorder.all(color: scheme.outlineVariant, width: 0.5),
      tableCellsPadding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
      tableHeadCellsPadding: const EdgeInsets.symmetric(horizontal: 8, vertical: 7),
      tableHeadCellsDecoration: BoxDecoration(color: scheme.surfaceContainerHighest.withValues(alpha: 0.6)),
      tableColumnWidth: const IntrinsicColumnWidth(),
      checkbox: base,
    );

    final builders = <String, MarkdownElementBuilder>{};
    if (wrapCodeBlocks || showCodeLineNumbers) {
      builders['pre'] = _HermesCodeBlockBuilder(
        codeStyle: codeBase,
        lineNumberStyle: codeBase.copyWith(
          color: scheme.onSurfaceVariant.withValues(alpha: 0.55),
        ),
        wrap: wrapCodeBlocks,
        showLineNumbers: showCodeLineNumbers,
        selectable: selectable,
        padding: const EdgeInsets.all(12),
      );
    }

    return MarkdownBody(
      data: text,
      selectable: selectable,
      styleSheet: styleSheet,
      builders: builders,
      onTapLink: (label, href, title) {
        if (href == null || href.isEmpty) return;
        unawaited(Clipboard.setData(ClipboardData(text: href)));
        ScaffoldMessenger.maybeOf(context)?.showSnackBar(
          SnackBar(content: Text('已复制链接：$href'), behavior: SnackBarBehavior.floating),
        );
      },
    );
  }
}
