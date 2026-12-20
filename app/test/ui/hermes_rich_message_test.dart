import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown.dart';
import 'package:hermes_go/ui/hermes/hermes_rich_message.dart';
import 'package:hermes_go/ui/theme/theme.dart';

void main() {
  group('parseHermesRichSegments', () {
    test('splits markdown and closed hermes-canvas blocks', () {
      final source = '开头 **粗体**\n\n```hermes-canvas\n<svg><circle r="4" /></svg>\n```\n\n结尾';
      final segments = parseHermesRichSegments(source);
      expect(segments.whereType<HermesMarkdownSegment>().length, 2);
      expect(segments.whereType<HermesCanvasSegment>().length, 1);
      expect(segments.whereType<HermesPendingCanvasSegment>(), isEmpty);
      expect((segments.first as HermesMarkdownSegment).text, '开头 **粗体**');
      expect((segments.last as HermesMarkdownSegment).text, '结尾');

      final canvas = segments.whereType<HermesCanvasSegment>().single;
      expect(canvas.html, '<svg><circle r="4" /></svg>');
      expect(canvas.title, '交互图解');
    });

    test('supports multiple canvas blocks', () {
      final source =
          '第一段\n\n```hermes-canvas 图一\n<div>1</div>\n```\n\n中间说明\n\n```hermes-canvas\n<div>2</div>\n```\n\n最后';
      final segments = parseHermesRichSegments(source);
      final canvases = segments.whereType<HermesCanvasSegment>().toList();
      expect(canvases.length, 2);
      expect(canvases[0].html, '<div>1</div>');
      expect(canvases[0].title, '图一');
      expect(canvases[1].html, '<div>2</div>');
      expect(canvases[1].title, '交互图解');
      expect(segments.whereType<HermesMarkdownSegment>().map((s) => s.text), ['第一段', '中间说明', '最后']);
    });

    test('splits preview directives into workspace file segments', () {
      final segments = parseHermesRichSegments('写好了，富文本示例见下：\n\n::preview{file="rich_text_demo.html"}\n\n完成');
      final previews = segments.whereType<HermesPreviewFileSegment>().toList();
      expect(previews.length, 1);
      expect(previews.single.file, 'rich_text_demo.html');
      expect(previews.single.title, isNull);
      expect(segments.whereType<HermesMarkdownSegment>().map((s) => s.text), contains('写好了，富文本示例见下：'));
      expect(segments.whereType<HermesMarkdownSegment>().map((s) => s.text), contains('完成'));
      expect(segments.whereType<HermesMarkdownSegment>().every((s) => !s.text.contains('::preview')), isTrue);
    });

    test('preview directive accepts single quotes and an optional title', () {
      final segments = parseHermesRichSegments("::preview{file='demo.html' title='演示'}");
      final preview = segments.whereType<HermesPreviewFileSegment>().single;
      expect(preview.file, 'demo.html');
      expect(preview.title, '演示');
    });

    test('keeps ordinary dart code fences as markdown', () {
      final source = '说明\n\n```dart\nfinal value = 1;\n```\n\n```hermes-canvas 电路示意\n<div id="circuit"></div>\n```';
      final segments = parseHermesRichSegments(source);
      final markdown = segments.whereType<HermesMarkdownSegment>().toList();
      expect(markdown.length, 1);
      expect(markdown.single.text, contains('```dart'));
      expect(markdown.single.text, contains('final value = 1;'));
      expect(markdown.single.text, contains('```'));
      final canvas = segments.whereType<HermesCanvasSegment>().single;
      expect(canvas.html, '<div id="circuit"></div>');
      expect(canvas.title, '电路示意');
    });

    test('ordinary code fence containing canvas-like text is not misdetected', () {
      const source = '```markdown\n示例：\n```hermes-canvas\n<div>不是画布</div>\n```\n```\n\n正文';
      final segments = parseHermesRichSegments(source);
      expect(segments.whereType<HermesCanvasSegment>(), isEmpty);
      expect(segments.whereType<HermesPendingCanvasSegment>(), isEmpty);
      expect(segments.whereType<HermesMarkdownSegment>().single.text, contains('不是画布'));
    });

    test('unclosed hermes-canvas fence becomes a pending segment after markdown', () {
      final segments = parseHermesRichSegments('前面文字\n\n```hermes-canvas\n<div class="streaming">');
      expect(segments.length, 2);
      expect(segments.first, isA<HermesMarkdownSegment>());
      expect((segments.first as HermesMarkdownSegment).text, '前面文字');
      expect(segments.last, isA<HermesPendingCanvasSegment>());
    });

    test('opener only (no newline yet) becomes pending', () {
      final segments = parseHermesRichSegments('```hermes-canvas');
      expect(segments.single, isA<HermesPendingCanvasSegment>());
    });

    test('empty hermes-canvas block produces no segment', () {
      expect(parseHermesRichSegments('```hermes-canvas\n\n```'), isEmpty);
      expect(parseHermesRichSegments('```hermes-canvas\n   \n```'), isEmpty);
    });

    test('canvas fence title is parsed and defaults when omitted', () {
      final segments = parseHermesRichSegments(
        '```hermes-canvas 受力分析 图\n<svg></svg>\n```\n\n```hermes-canvas\n<svg></svg>\n```',
      );
      final canvases = segments.whereType<HermesCanvasSegment>().toList();
      expect(canvases[0].title, '受力分析 图');
      expect(canvases[1].title, '交互图解');
    });
  });

  group('HermesRichMessage', () {
    Widget wrap(Widget child) => MaterialApp(
      theme: buildLightTheme(accent: AppAccent.rhine),
      home: Scaffold(
        body: SingleChildScrollView(padding: const EdgeInsets.all(16), child: child),
      ),
    );

    testWidgets('renders markdown and injected canvas widget', (tester) async {
      final source = '先看结论：**电压相等**。\n\n```hermes-canvas 并联电路\n<svg></svg>\n```';
      await tester.pumpWidget(
        wrap(
          HermesRichMessage(
            source,
            canvasBuilder: (context, segment) => Container(
              key: const ValueKey('fake-canvas'),
              padding: const EdgeInsets.all(12),
              child: Text('画布:${segment.title}'),
            ),
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.textContaining('先看结论', findRichText: true), findsWidgets);
      expect(find.textContaining('电压相等', findRichText: true), findsWidgets);
      expect(find.byKey(const ValueKey('fake-canvas')), findsOneWidget);
      expect(find.text('画布:并联电路'), findsOneWidget);
    });

    testWidgets('renders pending canvas card while streaming', (tester) async {
      await tester.pumpWidget(
        wrap(
          HermesRichMessage(
            '正在整理图解\n\n```hermes-canvas\n<svg>',
            canvasBuilder: (context, segment) => const SizedBox(key: ValueKey('fake-canvas')),
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.textContaining('正在整理图解', findRichText: true), findsWidgets);
      expect(find.text('正在生成交互图解…'), findsOneWidget);
      expect(find.byType(CircularProgressIndicator), findsOneWidget);
      expect(find.byKey(const ValueKey('fake-canvas')), findsNothing);
    });

    testWidgets('single markdown segment uses HermesMarkdown directly', (tester) async {
      await tester.pumpWidget(wrap(const HermesRichMessage('只有普通 **Markdown** 文本')));
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byType(HermesMarkdown), findsOneWidget);
      expect(find.textContaining('Markdown', findRichText: true), findsWidgets);
      expect(find.text('只有普通 **Markdown** 文本', findRichText: true), findsNothing);
    });
  });

  group('smart canvas prompt gating', () {
    test('offers canvas only for visual/interactive requests', () {
      expect(shouldOfferSmartCanvas('用svg画齿轮转动示意图，提供转速滑块'), isTrue);
      expect(shouldOfferSmartCanvas('做一个可交互的电路动画'), isTrue);
      expect(shouldOfferSmartCanvas('写个富文本看看'), isTrue);
      expect(shouldOfferSmartCanvas('Please render an interactive diagram'), isTrue);
      expect(shouldOfferSmartCanvas('你好，今天天气怎么样？'), isFalse);
      expect(shouldOfferSmartCanvas('帮我总结这段文字'), isFalse);
    });

    test('prompt forbids tool verification loops and keeps hermes-canvas tag', () {
      expect(hermesCanvasPromptHint, contains('```hermes-canvas'));
      expect(hermesCanvasPromptHint, contains('禁止调用 terminal'));
      expect(hermesCanvasPromptHint, contains('browser'));
      expect(hermesCanvasPromptHint, contains('vision_analyze'));
      expect(hermesCanvasPromptHint, contains('不要创建或修改任何文件'));
    });
  });
}
