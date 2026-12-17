import 'package:flutter/material.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrapMarkdown(Widget child, {ThemeData? theme}) {
  return MaterialApp(
    theme: theme ?? buildLightTheme(accent: AppAccent.rhine),
    home: Scaffold(
      body: SingleChildScrollView(padding: const EdgeInsets.all(16), child: child),
    ),
  );
}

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

  testWidgets('default code block keeps horizontal scroll behavior without line numbers', (tester) async {
    await tester.pumpWidget(
      _wrapMarkdown(
        const HermesMarkdown('```dart\nfinal value = 42;\nfinal next = 7;\n```'),
      ),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    expect(find.byType(MarkdownBody), findsOneWidget);
    expect(find.textContaining('final value = 42;', findRichText: true), findsWidgets);
    expect(find.text('1'), findsNothing);
  });

  testWidgets('wrapCodeBlocks wraps long single-line code without overflow on narrow width', (tester) async {
    tester.view.physicalSize = const Size(360, 800);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    final longLine = 'final veryLongIdentifier = "${'x' * 240}";';
    await tester.pumpWidget(
      _wrapMarkdown(
        HermesMarkdown('```dart\n$longLine\n```', wrapCodeBlocks: true),
      ),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    expect(find.byType(MarkdownBody), findsOneWidget);
    expect(find.textContaining('veryLongIdentifier', findRichText: true), findsWidgets);
    expect(find.byType(SingleChildScrollView), findsOneWidget); // only the outer test scroll view
  });

  testWidgets('showCodeLineNumbers renders line numbers including blank lines', (tester) async {
    await tester.pumpWidget(
      _wrapMarkdown(
        const HermesMarkdown(
          '```dart\nfinal alpha = 1;\nfinal beta = 2;\n\nfinal gamma = 3;\n```',
          showCodeLineNumbers: true,
        ),
      ),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    expect(find.text('1'), findsOneWidget);
    expect(find.text('2'), findsOneWidget);
    expect(find.text('3'), findsOneWidget);
    expect(find.text('4'), findsOneWidget);
    expect(find.text('5'), findsNothing);
    expect(find.textContaining('final alpha = 1;', findRichText: true), findsWidgets);
    expect(find.textContaining('final gamma = 3;', findRichText: true), findsWidgets);
  });

  testWidgets('wrapCodeBlocks and showCodeLineNumbers together stay within narrow width', (tester) async {
    tester.view.physicalSize = const Size(360, 800);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    final longLine = 'final wrapped = "${'y' * 220}";';
    await tester.pumpWidget(
      _wrapMarkdown(
        HermesMarkdown(
          '```dart\n$longLine\nfinal tail = true;\n```',
          wrapCodeBlocks: true,
          showCodeLineNumbers: true,
        ),
        theme: buildDarkTheme(accent: AppAccent.rhine),
      ),
    );
    await tester.pump();

    expect(tester.takeException(), isNull);
    expect(find.text('1'), findsOneWidget);
    expect(find.text('2'), findsOneWidget);
    expect(find.text('3'), findsNothing);
    expect(find.textContaining('final wrapped', findRichText: true), findsWidgets);
    expect(find.textContaining('final tail = true;', findRichText: true), findsWidgets);
  });
}
