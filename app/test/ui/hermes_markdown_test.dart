import 'package:flutter/material.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown.dart';
import 'package:hermes_go/ui/theme/theme.dart';

void main() {
  testWidgets('HermesMarkdown renders headings, lists, tables, quotes and code blocks', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: const Scaffold(
          body: SingleChildScrollView(
            padding: EdgeInsets.all(16),
            child: HermesMarkdown(
              '# 标题\n\n'
              '普通段落包含 **粗体**、*斜体*、~~删除线~~ 和 `行内代码`。\n\n'
              '- 项目一\n- 项目二\n\n'
              '1. 第一步\n2. 第二步\n\n'
              '> 引用内容\n\n'
              '```dart\nvoid main() {}\n```\n\n'
              '| 名称 | 数值 |\n| --- | --- |\n| 甲 | 12 |\n| 乙 | 34 |\n\n'
              '[链接](https://example.com)',
            ),
          ),
        ),
      ),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    expect(find.byType(MarkdownBody), findsOneWidget);
    expect(find.textContaining('标题', findRichText: true), findsWidgets);
    expect(find.textContaining('普通段落', findRichText: true), findsWidgets);
    expect(find.textContaining('项目一', findRichText: true), findsWidgets);
    expect(find.textContaining('引用内容', findRichText: true), findsWidgets);
    expect(find.textContaining('void main', findRichText: true), findsWidgets);
    expect(find.textContaining('甲', findRichText: true), findsWidgets);
    expect(find.textContaining('example.com', findRichText: false), findsNothing);
  });
}
