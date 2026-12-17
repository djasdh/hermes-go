import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:hermes_go/ui/hermes/hermes_tool_card.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrap(Widget child, {ThemeData? theme}) {
  return MaterialApp(
    theme: theme ?? buildLightTheme(accent: AppAccent.rhine),
    home: Scaffold(
      backgroundColor: Colors.transparent,
      body: SingleChildScrollView(padding: const EdgeInsets.all(16), child: child),
    ),
  );
}

Future<void> _pumpToggle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 250));
}

Finder _previewText(String data) {
  return find.byWidgetPredicate(
    (widget) => widget is Text && widget.data == data && widget.maxLines == 1 && widget.overflow == TextOverflow.ellipsis,
  );
}

void main() {
  group('HermesThinkingPanel', () {
    testWidgets('initially expanded shows thinking text and toggles on header tap', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesThinkingPanel(
            text: '先算电压，再算电流。',
            active: true,
            elapsed: Duration(seconds: 4),
            tokensPerSecond: 23.46,
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('Thinking'), findsOneWidget);
      expect(find.text('0:04'), findsOneWidget);
      expect(find.text('23.5 tok/s'), findsOneWidget);
      expect(find.byType(CircularProgressIndicator), findsOneWidget);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(find.textContaining('先算电压', findRichText: true), findsWidgets);
      expect(_previewText('先算电压，再算电流。'), findsNothing);

      await tester.tap(find.text('Thinking'));
      await _pumpToggle(tester);
      // Collapsed: full thinking content is hidden, only single-line preview shows.
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('先算电压，再算电流。'), findsOneWidget);
      // Header stays visible while collapsed.
      expect(find.text('Thinking'), findsOneWidget);
      expect(find.text('0:04'), findsOneWidget);

      await tester.tap(find.text('Thinking'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(_previewText('先算电压，再算电流。'), findsNothing);
      expect(find.textContaining('先算电压', findRichText: true), findsWidgets);
      expect(tester.takeException(), isNull);
    });

    testWidgets('inactive header hides tok/s when null and supports initially collapsed', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesThinkingPanel(text: '不应在折叠时可见的思考内容', elapsed: Duration(seconds: 4), initiallyExpanded: false),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('Thought'), findsOneWidget);
      expect(find.text('Thinking'), findsNothing);
      expect(find.text('0:04'), findsOneWidget);
      expect(find.textContaining('tok/s'), findsNothing);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('不应在折叠时可见的思考内容'), findsOneWidget);

      await tester.tap(find.text('Thought'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(_previewText('不应在折叠时可见的思考内容'), findsNothing);
      expect(find.textContaining('不应在折叠时可见', findRichText: true), findsWidgets);
    });

    testWidgets('empty text shows placeholder when expanded without crashing', (tester) async {
      await tester.pumpWidget(_wrap(const HermesThinkingPanel(text: '   ', active: true)));
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('思考中…'), findsOneWidget);

      await tester.pumpWidget(_wrap(const HermesThinkingPanel(text: '', active: false)));
      await tester.pump();
      // Same State is kept, still expanded: shows the idle placeholder.
      expect(find.text('暂无思考内容'), findsOneWidget);
      expect(find.text('Thought'), findsOneWidget);
    });

    testWidgets('manual collapse survives text/active updates', (tester) async {
      await tester.pumpWidget(_wrap(const HermesThinkingPanel(text: '第一段思考', active: true)));
      await tester.pump();

      await tester.tap(find.text('Thinking'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('第一段思考'), findsOneWidget);

      await tester.pumpWidget(_wrap(const HermesThinkingPanel(text: '第二段思考', active: false)));
      await tester.pump();

      expect(find.text('Thought'), findsOneWidget);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('第一段思考'), findsNothing);
      expect(_previewText('第二段思考'), findsOneWidget);

      await tester.tap(find.text('Thought'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(_previewText('第二段思考'), findsNothing);
      expect(find.textContaining('第二段思考', findRichText: true), findsWidgets);
      expect(tester.takeException(), isNull);
    });

    testWidgets('renders in dark theme without errors', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesThinkingPanel(
            text: '暗色主题下的思考内容',
            active: false,
            elapsed: Duration(seconds: 65),
            tokensPerSecond: 12.0,
          ),
          theme: buildDarkTheme(accent: AppAccent.rhine),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('1:05'), findsOneWidget);
      expect(find.text('12.0 tok/s'), findsOneWidget);
      expect(find.textContaining('暗色主题下的思考内容', findRichText: true), findsWidgets);
    });

    testWidgets('collapsed preview compresses whitespace to the first line and hides with showPreview false', (tester) async {
      await tester.pumpWidget(
        _wrap(const HermesThinkingPanel(text: '  第一行思考    内容  \n第二行思考', initiallyExpanded: false)),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('第一行思考 内容'), findsOneWidget);
      expect(find.textContaining('第二行思考', findRichText: true), findsNothing);

      await tester.pumpWidget(
        _wrap(
          const HermesThinkingPanel(
            key: ValueKey('no-preview'),
            text: '不应显示预览的思考内容',
            initiallyExpanded: false,
            showPreview: false,
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsNothing);
      expect(find.textContaining('不应显示预览的思考内容', findRichText: true), findsNothing);

      await tester.tap(find.text('Thought'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(find.textContaining('不应显示预览的思考内容', findRichText: true), findsWidgets);
    });

    testWidgets('long preview stays single-line, ellipsizes and does not overflow narrow width', (tester) async {
      tester.view.physicalSize = const Size(360, 800);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final longText = '很长的思考预览内容 ${'细节 ' * 80}';
      await tester.pumpWidget(
        _wrap(
          HermesThinkingPanel(
            text: longText,
            active: true,
            elapsed: const Duration(seconds: 12),
            tokensPerSecond: 34.5,
          ),
        ),
      );
      await tester.pump();
      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsOneWidget);

      await tester.tap(find.text('Thinking'));
      await _pumpToggle(tester);
      expect(tester.takeException(), isNull);
      final previewFinder = find.byWidgetPredicate(
        (widget) =>
            widget is Text &&
            widget.maxLines == 1 &&
            widget.overflow == TextOverflow.ellipsis &&
            (widget.data?.startsWith('很长的思考预览内容 细节 细节') ?? false),
      );
      expect(previewFinder, findsOneWidget);
      final previewWidget = tester.widget<Text>(previewFinder);
      expect(previewWidget.softWrap, isNot(false));

      await tester.tap(find.text('Thinking'));
      await _pumpToggle(tester);
      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(previewFinder, findsNothing);
    });
  });

  group('HermesToolCard', () {
    testWidgets('collapsed by default, toggles detail on header tap', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesToolCard(
            toolName: 'terminal',
            detail:
                r'$ ls -la'
                '\nREADME.md',
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('terminal'), findsOneWidget);
      expect(find.byType(SelectableText), findsNothing);
      expect(find.textContaining('README.md', findRichText: true), findsNothing);
      expect(find.byIcon(Icons.check_circle_outline_rounded), findsOneWidget);

      // Tapping the visible tool name must hit the whole-row header.
      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(find.textContaining('README.md', findRichText: true), findsWidgets);

      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsNothing);
      expect(find.textContaining('README.md', findRichText: true), findsNothing);
      expect(find.text('terminal'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('initiallyExpanded shows detail immediately', (tester) async {
      await tester.pumpWidget(
        _wrap(const HermesToolCard(toolName: 'read_file', detail: 'package: hermes_go', initiallyExpanded: true)),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('read_file'), findsOneWidget);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(find.textContaining('package: hermes_go', findRichText: true), findsWidgets);
    });

    testWidgets('running state shows progress indicator and status icon', (tester) async {
      await tester.pumpWidget(
        _wrap(const HermesToolCard(toolName: 'browser', detail: 'opening https://example.com', running: true)),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('browser'), findsOneWidget);
      expect(find.byIcon(Icons.build_circle_outlined), findsOneWidget);
      expect(find.byType(CircularProgressIndicator), findsOneWidget);
      // Collapsed by default: detail hidden even while running.
      expect(find.byType(SelectableText), findsNothing);
    });

    testWidgets('failed state shows error icon and expands on tap', (tester) async {
      await tester.pumpWidget(
        _wrap(const HermesToolCard(toolName: 'execute_code', detail: 'Traceback: division by zero', failed: true)),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byIcon(Icons.error_outline_rounded), findsOneWidget);
      expect(find.byType(CircularProgressIndicator), findsNothing);
      expect(find.byType(SelectableText), findsNothing);

      await tester.tap(find.text('execute_code'));
      await _pumpToggle(tester);
      expect(find.textContaining('division by zero', findRichText: true), findsWidgets);
    });

    testWidgets('empty or null detail shows placeholder only when expanded', (tester) async {
      await tester.pumpWidget(_wrap(const HermesToolCard(toolName: 'noop', detail: '   ')));
      await tester.pump();

      expect(find.text('没有可显示的详情'), findsNothing);
      await tester.tap(find.text('noop'));
      await _pumpToggle(tester);
      expect(find.text('没有可显示的详情'), findsOneWidget);

      await tester.pumpWidget(_wrap(const HermesToolCard(toolName: 'noop', detail: null, initiallyExpanded: true)));
      await tester.pump();
      // State is preserved: still expanded, placeholder remains visible.
      expect(find.text('没有可显示的详情'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('manual collapse survives running/progress updates', (tester) async {
      await tester.pumpWidget(_wrap(const HermesToolCard(toolName: 'terminal', detail: 'line 1', running: true)));
      await tester.pump();

      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);

      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsNothing);

      await tester.pumpWidget(
        _wrap(const HermesToolCard(toolName: 'terminal', detail: 'line 1\nline 2', failed: true)),
      );
      await tester.pump();

      expect(find.text('terminal'), findsOneWidget);
      expect(find.byIcon(Icons.error_outline_rounded), findsOneWidget);
      expect(find.byType(SelectableText), findsNothing);
      expect(tester.takeException(), isNull);
    });

    testWidgets('renders in dark theme without errors', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesToolCard(toolName: 'terminal', detail: 'echo ok', initiallyExpanded: true),
          theme: buildDarkTheme(accent: AppAccent.rhine),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text('terminal'), findsOneWidget);
      expect(find.textContaining('echo ok', findRichText: true), findsWidgets);
    });

    testWidgets('collapsed preview prefers preview over detail and hides when expanded', (tester) async {
      await tester.pumpWidget(
        _wrap(
          const HermesToolCard(
            toolName: 'terminal',
            preview: '摘要预览',
            detail: '完整详情第一行\n完整详情第二行',
          ),
        ),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('摘要预览'), findsOneWidget);
      expect(find.textContaining('完整详情', findRichText: true), findsNothing);

      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(_previewText('摘要预览'), findsNothing);
      expect(find.textContaining('完整详情第一行', findRichText: true), findsWidgets);
      expect(find.textContaining('完整详情第二行', findRichText: true), findsWidgets);

      await tester.tap(find.text('terminal'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('摘要预览'), findsOneWidget);

      await tester.pumpWidget(
        _wrap(
          const HermesToolCard(
            key: ValueKey('no-preview'),
            toolName: 'terminal',
            preview: '不应显示的预览',
            detail: '完整详情',
            showPreview: false,
          ),
        ),
      );
      await tester.pump();
      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsNothing);
      expect(find.textContaining('不应显示的预览', findRichText: true), findsNothing);
      expect(find.textContaining('完整详情', findRichText: true), findsNothing);
    });

    testWidgets('collapsed preview falls back to first line of detail and stays hidden with showPreview false', (tester) async {
      await tester.pumpWidget(
        _wrap(const HermesToolCard(toolName: 'read_file', detail: '  detail first   line  \nsecond line')),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.byType(SelectableText), findsNothing);
      expect(_previewText('detail first line'), findsOneWidget);
      expect(find.textContaining('second line', findRichText: true), findsNothing);

      await tester.pumpWidget(
        _wrap(
          const HermesToolCard(
            key: ValueKey('hidden'),
            toolName: 'read_file',
            detail: 'hidden detail line',
            initiallyExpanded: false,
            showPreview: false,
          ),
        ),
      );
      await tester.pump();
      expect(tester.takeException(), isNull);
      expect(_previewText('hidden detail line'), findsNothing);
      expect(find.textContaining('hidden detail line', findRichText: true), findsNothing);

      await tester.tap(find.text('read_file'));
      await _pumpToggle(tester);
      expect(find.byType(SelectableText), findsOneWidget);
      expect(find.textContaining('hidden detail line', findRichText: true), findsWidgets);
    });

    testWidgets('long tool name and preview do not overflow narrow width', (tester) async {
      tester.view.physicalSize = const Size(360, 800);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final longName = 'very_long_tool_name_${'segment_' * 12}';
      final longPreview = 'summary ${'detail ' * 80}';
      await tester.pumpWidget(
        _wrap(HermesToolCard(toolName: longName, preview: longPreview, running: true)),
      );
      await tester.pump();

      expect(tester.takeException(), isNull);
      expect(find.text(longName), findsOneWidget);
      final previewFinder = find.byWidgetPredicate(
        (widget) =>
            widget is Text &&
            widget.maxLines == 1 &&
            widget.overflow == TextOverflow.ellipsis &&
            (widget.data?.startsWith('summary detail detail') ?? false),
      );
      expect(previewFinder, findsOneWidget);
    });
  });

  group('thinking default expansion batches', () {
    test('keeps only the latest batch of up to three thoughts expanded', () {
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: false), isTrue);
      expect(defaultThinkingExpanded(ordinal: 1, count: 3, active: false), isTrue);
      expect(defaultThinkingExpanded(ordinal: 3, count: 3, active: false), isTrue);
      // The 4th thought starts a new batch, so the previous three collapse.
      expect(defaultThinkingExpanded(ordinal: 1, count: 4, active: false), isFalse);
      expect(defaultThinkingExpanded(ordinal: 3, count: 4, active: false), isFalse);
      expect(defaultThinkingExpanded(ordinal: 4, count: 4, active: false), isTrue);
      expect(defaultThinkingExpanded(ordinal: 4, count: 6, active: false), isTrue);
      expect(defaultThinkingExpanded(ordinal: 6, count: 6, active: false), isTrue);
      expect(defaultThinkingExpanded(ordinal: 4, count: 7, active: false), isFalse);
      expect(defaultThinkingExpanded(ordinal: 7, count: 7, active: false), isTrue);
    });

    test('active thought expands unless the default-hidden setting is on', () {
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: true), isTrue);
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: true, collapseByDefault: true), isFalse);
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: false, collapseByDefault: true), isFalse);
    });

    test('batchSize <= 0 never auto-collapses', () {
      expect(defaultThinkingExpanded(ordinal: 1, count: 50, active: false, batchSize: 0), isTrue);
      expect(defaultThinkingExpanded(ordinal: 1, count: 50, active: false, batchSize: -1), isTrue);
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: false, collapseByDefault: true, batchSize: 0), isFalse);
      expect(defaultThinkingExpanded(ordinal: 1, count: 1, active: true, batchSize: 0), isTrue);
    });

    test('batchSize 5 collapses previous five thoughts when the 6th arrives', () {
      for (var ordinal = 1; ordinal <= 5; ordinal++) {
        expect(defaultThinkingExpanded(ordinal: ordinal, count: 5, active: false, batchSize: 5), isTrue);
      }
      for (var ordinal = 1; ordinal <= 5; ordinal++) {
        expect(defaultThinkingExpanded(ordinal: ordinal, count: 6, active: false, batchSize: 5), isFalse);
      }
      expect(defaultThinkingExpanded(ordinal: 6, count: 6, active: false, batchSize: 5), isTrue);
      expect(defaultThinkingExpanded(ordinal: 6, count: 7, active: false, batchSize: 5), isTrue);
      expect(defaultThinkingExpanded(ordinal: 5, count: 7, active: false, batchSize: 5), isFalse);
    });

    test('batchSize 10 collapses previous ten thoughts when the 11th arrives', () {
      for (var ordinal = 1; ordinal <= 10; ordinal++) {
        expect(defaultThinkingExpanded(ordinal: ordinal, count: 10, active: false, batchSize: 10), isTrue);
      }
      for (var ordinal = 1; ordinal <= 10; ordinal++) {
        expect(defaultThinkingExpanded(ordinal: ordinal, count: 11, active: false, batchSize: 10), isFalse);
      }
      expect(defaultThinkingExpanded(ordinal: 11, count: 11, active: false, batchSize: 10), isTrue);
      expect(defaultThinkingExpanded(ordinal: 10, count: 12, active: false, batchSize: 10), isFalse);
      expect(defaultThinkingExpanded(ordinal: 11, count: 12, active: false, batchSize: 10), isTrue);
      expect(defaultThinkingExpanded(ordinal: 12, count: 12, active: false, batchSize: 10), isTrue);
    });
  });

  testWidgets('controlled thinking and tool widgets respect parent expanded state', (tester) async {
    bool? thinkingTap;
    bool? toolTap;
    await tester.pumpWidget(
      _wrap(
        SingleChildScrollView(
          padding: const EdgeInsets.all(16),
          child: Column(
            children: [
              HermesThinkingPanel(
                text: '被折叠的思考内容',
                expanded: false,
                onExpandedChanged: (value) => thinkingTap = value,
              ),
              const SizedBox(height: 12),
              HermesToolCard(
                toolName: 'terminal',
                detail: '展开的工具详情',
                expanded: true,
                onExpandedChanged: (value) => toolTap = value,
              ),
            ],
          ),
        ),
      ),
    );
    await tester.pump();

    // Controlled collapsed thinking shows only the single-line preview.
    expect(_previewText('被折叠的思考内容'), findsOneWidget);
    expect(find.byType(SelectableText), findsOneWidget); // only expanded tool detail
    expect(find.textContaining('展开的工具详情', findRichText: true), findsWidgets);
    await tester.tap(find.text('Thought'));
    await tester.pump();
    expect(thinkingTap, isTrue);
    await tester.tap(find.text('terminal'));
    await tester.pump();
    expect(toolTap, isFalse);
  });
}