import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/state/interface_settings_state.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
import 'package:hermes_go/ui/hermes/hermes_code_block.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown_extensions.dart';
import 'package:hermes_go/ui/hermes/hermes_process_summary.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:hermes_go/ui/hermes/hermes_tool_card.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';
import '../support/ui/chat_morph_probe.dart';

const String _userLongRun = '用户长串起点连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符连续用户字符用户长串终点';
const String _assistantLongRun =
    '助手长串起点ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
    'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
    'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
    'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789助手长串终点';

final List<String> _codeLines = <String>[
  "final longLine = 'CODE_HEAD_${'0123456789abcdef' * 12}_CODE_TAIL';",
  for (var i = 1; i <= 24; i++) "final value$i = $i; // CODE_LINE_$i",
  "final finalLine = 'CODE_FINAL_LINE';",
];

final List<String> _answerChunks = <String>[
  '## 富文本标题标记\n\n$_assistantLongRun',
  '\n\n段落包含 **粗体标记**、*斜体标记*、==高亮标记==、||剧透秘密标记||、<kbd>Ctrl标记</kbd> 和 `行内代码标记`。',
  '\n\n> [!TIP]\n> 提示卡片标记内容\n\n'
      '| 列一 | 列二 | 列三 |\n'
      '| --- | --- | --- |\n'
      '| 表格甲标记 | 表格乙标记 | 表格丙标记 |\n\n'
      '<details>\n<summary>展开详情标记</summary>\n\n隐藏详情正文标记\n\n</details>',
  '\n\n```dart\n${_codeLines.take(4).join('\n')}',
  '\n${_codeLines.skip(4).join('\n')}\n```\n\n结尾标记',
];

const List<String> _reasoningChunks = <String>['思考片段标记：先梳理富文本与代码。', '\n思考续段标记：再检查窄屏与横竖屏切换。', '\n思考终段标记：最后确认操作效果。'];

String _streamAnswer(int chunks) => _answerChunks.take(chunks).join();

String _streamReasoning(int chunks) => _reasoningChunks.take(chunks).join();

Map<String, Object?> _toolMessage(String id, {required bool running}) => {
  'id': id,
  'role': 'tool',
  'parts': [
    {
      'type': 'tool-call',
      'toolName': 'terminal',
      'args': {'command': 'echo TOOL_DETAIL_MARKER'},
      if (!running) 'result': {'output': 'TOOL_DETAIL_MARKER 执行完成', 'exit_code': 0},
    },
  ],
};

Future<List<String>> _settle(WidgetTester tester) async {
  final errors = <String>[];
  errors.addAll(await settleAndCollectErrors(tester));
  for (var i = 0; i < 3; i++) {
    await tester.pump(const Duration(milliseconds: 16));
    errors.addAll(drainFlutterExceptions(tester));
  }
  return errors;
}

void _expectClean(List<String> errors, String step) {
  expect(errors, isEmpty, reason: '$step 出现 Flutter 异常：$errors');
}

Future<void> _sendMessage(WidgetTester tester, String text) async {
  final field = find.byType(TextField);
  expect(field, findsOneWidget);
  await tester.tap(field);
  await tester.pump();
  await tester.enterText(field, text);
  await tester.pump();
  await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
  await tester.pump();
}

void _turnFrame(
  ChatHarness chat, {
  required bool busy,
  required int chunks,
  List<Map<Object?, Object?>> history = const <Map<Object?, Object?>>[],
}) {
  chat.events.changed(
    patch: {'busy': busy, 'model': 'm0', 'provider': 'auto', 'executionGeneration': 1},
    messages: [
      ...history,
      userMessage('u1', '请检查长内容：$_userLongRun'),
      assistantMessage('a1', reasoning: _streamReasoning(chunks.clamp(1, _reasoningChunks.length)), text: ''),
      _toolMessage('t1', running: busy),
      assistantMessage('a2', text: _streamAnswer(chunks.clamp(1, _answerChunks.length))),
    ],
  );
}

Finder _chatList() => find.byType(ListView).first;

Finder _horizontalCodeScroll([Finder? codeBlock]) => find.descendant(
  of: codeBlock ?? find.byType(HermesCodeBlock),
  matching: find.byWidgetPredicate(
    (widget) => widget is SingleChildScrollView && widget.scrollDirection == Axis.horizontal,
  ),
);

Finder _scrollableInside(Finder ancestor) => find.descendant(of: ancestor, matching: find.byType(Scrollable)).first;

bool _richTextContains(WidgetTester tester, Finder scope, String needle) {
  final elements = find.descendant(of: scope, matching: find.byType(RichText)).evaluate();
  for (final element in elements) {
    final widget = element.widget as RichText;
    if (widget.text.toPlainText().contains(needle)) return true;
  }
  return false;
}

Finder _markerWidgetFinder(String marker) {
  return find.byWidgetPredicate(
    (widget) =>
        (widget is RichText && widget.text.toPlainText().contains(marker)) ||
        (widget is EditableText && widget.controller.text.contains(marker)),
  );
}

/// 返回 [marker] 在所有 RichText / 可编辑文本（可限定在 [scope] 内）中的实际字形盒，坐标已转为全局。
List<Rect> _markerGlyphRects(WidgetTester tester, String marker, {Finder? scope}) {
  final renders = <RenderObject>[];
  if (scope == null) {
    renders.addAll(tester.allRenderObjects);
  } else {
    final elements = find
        .descendant(
          of: scope,
          matching: find.byWidgetPredicate((widget) => widget is RichText || widget is EditableText),
        )
        .evaluate();
    for (final element in elements) {
      final render = element.renderObject;
      if (render != null) renders.add(render);
    }
  }
  final rects = <Rect>[];
  for (final render in renders) {
    final String plain;
    final List<TextBox> Function(TextSelection) boxesFor;
    final RenderBox boxRender;
    if (render is RenderParagraph) {
      plain = render.text.toPlainText();
      boxesFor = render.getBoxesForSelection;
      boxRender = render;
    } else if (render is RenderEditable) {
      plain = render.plainText;
      boxesFor = render.getBoxesForSelection;
      boxRender = render;
    } else {
      continue;
    }
    var cursor = 0;
    while (cursor < plain.length) {
      final index = plain.indexOf(marker, cursor);
      if (index < 0) break;
      final boxes = boxesFor(TextSelection(baseOffset: index, extentOffset: index + marker.length));
      for (final box in boxes) {
        final local = box.toRect();
        rects.add(boxRender.localToGlobal(local.topLeft) & local.size);
      }
      cursor = index + marker.length;
    }
  }
  return rects;
}

bool _rectFullyInside(Rect outer, Rect inner, {double tolerance = 1.0}) {
  return inner.left >= outer.left - tolerance &&
      inner.right <= outer.right + tolerance &&
      inner.top >= outer.top - tolerance &&
      inner.bottom <= outer.bottom + tolerance;
}

Future<void> _expectChrome(WidgetTester tester, String step) async {
  final errors = await _settle(tester);
  _expectClean(errors, '$step 布局');
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  final visible = Rect.fromLTWH(0, 0, size.width, size.height - keyboard);
  final targets = <String, Finder>{
    '历史会话': find.byTooltip('历史会话'),
    '更多': find.byTooltip('更多'),
    '输入框': find.byType(TextField),
    if (find.byIcon(Icons.arrow_upward_rounded).evaluate().isNotEmpty) '发送': find.byIcon(Icons.arrow_upward_rounded),
  };
  for (final MapEntry(key: name, value: target) in targets.entries) {
    final reason = '$step：$name，可用区域 $visible';
    expect(target, findsOneWidget, reason: reason);
    final rect = tester.getRect(target);
    expect(rect.isEmpty || visible.intersect(rect) != rect, isFalse, reason: '$reason，控件 $rect');
    expect(target.hitTestable(), findsOneWidget, reason: '$reason，控件 $rect 中心无法命中');
  }
  final shellIssues = composerShellIssues(tester, step);
  expect(shellIssues, isEmpty, reason: shellIssues.join('\n'));
}

Future<void> _reveal(WidgetTester tester, Finder finder, String step, {bool requireHitTest = true}) async {
  if (finder.evaluate().isEmpty) {
    final scroll = tester.widget<ListView>(_chatList()).controller!;
    if (scroll.hasClients) {
      final step = (tester.getRect(_chatList()).height * 0.5).clamp(60.0, 160.0);
      // ListView.builder 只构建可见区域附近的条目：小步遍历前后位置，避免跨越目标。
      while (finder.evaluate().isEmpty && scroll.position.pixels < scroll.position.maxScrollExtent) {
        final next = (scroll.position.pixels + step).clamp(0.0, scroll.position.maxScrollExtent);
        scroll.jumpTo(next);
        final errors = await _settle(tester);
        _expectClean(errors, '$step 向后查找目标');
      }
      if (finder.evaluate().isEmpty) {
        scroll.jumpTo(scroll.position.maxScrollExtent);
        final errors = await _settle(tester);
        _expectClean(errors, '$step 跳到末尾查找目标');
        while (finder.evaluate().isEmpty && scroll.position.pixels > 0) {
          final next = (scroll.position.pixels - step).clamp(0.0, scroll.position.maxScrollExtent);
          scroll.jumpTo(next);
          final findErrors = await _settle(tester);
          _expectClean(findErrors, '$step 向前查找目标');
        }
      }
    }
  }
  expect(finder, findsWidgets, reason: '$step：目标不存在');
  final target = finder.first;
  await tester.ensureVisible(target);
  final errors = await _settle(tester);
  _expectClean(errors, '$step 滚动到目标');
  final listRect = tester.getRect(_chatList());
  final rect = tester.getRect(target);
  expect(rect.overlaps(listRect), isTrue, reason: '$step：目标不在消息视口内，目标 $rect，消息视口 $listRect');
  if (requireHitTest) {
    expect(finder.hitTestable(), findsWidgets, reason: '$step：目标存在但不可命中，目标 $rect');
  }
}

Future<void> _revealMarker(WidgetTester tester, String marker, String step) async {
  final rich = _markerWidgetFinder(marker);
  await _reveal(tester, rich, step, requireHitTest: false);
  final scroll = tester.widget<ListView>(_chatList()).controller!;
  Rect? visible;
  for (var i = 0; i < 90; i++) {
    final listRect = tester.getRect(_chatList());
    final rects = _markerGlyphRects(tester, marker);
    for (final rect in rects) {
      if (_rectFullyInside(listRect, rect)) {
        visible = rect;
        break;
      }
    }
    if (visible != null) break;
    if (rects.isEmpty) break;
    final first = rects.first;
    double? delta;
    if (first.top < listRect.top + 0.5) {
      delta = -80;
    } else if (first.bottom > listRect.bottom - 0.5) {
      delta = 80;
    }
    if (delta == null) break;
    final next = (scroll.position.pixels + delta).clamp(0.0, scroll.position.maxScrollExtent);
    if ((next - scroll.position.pixels).abs() < 0.1) break;
    scroll.jumpTo(next);
    _expectClean(await _settle(tester), '$step 对齐字形');
  }
  expect(
    visible,
    isNotNull,
    reason:
        '$step：标记「$marker」字形未完整进入消息视口，字形盒=${_markerGlyphRects(tester, marker)}，'
        '消息视口=${tester.getRect(_chatList())}',
  );
}

Future<void> _dragList(WidgetTester tester, double dy, String step, {int times = 1}) async {
  final listRect = tester.getRect(_chatList());
  for (var i = 0; i < times; i++) {
    await tester.dragFrom(listRect.center, Offset(0, dy));
    final errors = await _settle(tester);
    _expectClean(errors, '$step 第 ${i + 1} 次拖动');
  }
}

Future<void> _dragHorizontal(WidgetTester tester, Finder horizontal, String step, double dx) async {
  final rect = tester.getRect(horizontal);
  final listRect = tester.getRect(_chatList());
  final visible = rect.intersect(listRect);
  expect(visible.isEmpty, isFalse, reason: '$step：横向滚动区不在可见区域内，区域 $rect，视口 $listRect');
  await tester.dragFrom(visible.center, Offset(dx, 0));
  final errors = await _settle(tester);
  _expectClean(errors, '$step 横向拖动');
}

Future<void> _dragHorizontalToMax(WidgetTester tester, Finder horizontal, ScrollableState state, String step) async {
  for (var i = 0; i < 40; i++) {
    final remaining = state.position.maxScrollExtent - state.position.pixels;
    if (remaining <= 1) break;
    final dx = -(remaining + 80).clamp(100.0, 500.0).toDouble();
    await _dragHorizontal(tester, horizontal, '$step 第 ${i + 1} 次', dx);
  }
  expect(state.position.maxScrollExtent - state.position.pixels, lessThanOrEqualTo(1), reason: '$step：连续手势后应能横向滚动到最右端');
}

Future<void> _setAppMessageScale(WidgetTester tester, MessageTextScale scale) async {
  final element = tester.element(find.byType(HermesChatPage));
  final container = ProviderScope.containerOf(element);
  await container.read(interfaceSettingsProvider.notifier).update(messageTextScale: scale);
}

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });

  testWidgets('矩阵：长连续字符、富文本、宽代码与过程摘要跨窄屏/字体/横竖屏的流式与终态均可见可达且操作有效', (tester) async {
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final copied = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        final arguments = call.arguments;
        if (arguments is Map && arguments['text'] is String) copied.add(arguments['text'] as String);
      }
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
    final chat = await mountChat(tester);
    await _sendMessage(tester, '开始内容矩阵检查');
    await _settle(tester);

    Future<void> applyConfiguration({
      required String label,
      required Size size,
      required double fontScale,
      required MessageTextScale messageScale,
      required int chunks,
      required bool busy,
    }) async {
      if (tester.view.physicalSize / tester.view.devicePixelRatio != size) {
        setLogicalSize(tester, size);
      }
      if (tester.platformDispatcher.textScaleFactor != fontScale) {
        tester.platformDispatcher.textScaleFactorTestValue = fontScale;
      }
      await _setAppMessageScale(tester, messageScale);
      final beforeErrors = await _settle(tester);
      _expectClean(beforeErrors, '$label 切换布局/字体');

      _turnFrame(chat, busy: busy, chunks: chunks);
      final errors = await _settle(tester);
      _expectClean(errors, '$label 更新消息');
      await _expectChrome(tester, label);

      final marker = switch (chunks) {
        1 => '富文本标题标记',
        2 => '粗体标记',
        3 => '提示卡片标记内容',
        4 => 'CODE_HEAD_',
        _ => '结尾标记',
      };
      if (chunks == 4) {
        final block = tester.widget<HermesCodeBlock>(find.byType(HermesCodeBlock));
        expect(block.code, contains('CODE_HEAD_'), reason: '$label：流式代码围栏应已渲染为代码卡片');
        await _reveal(tester, find.byType(HermesCodeBlock), label, requireHitTest: false);
      } else {
        await _reveal(tester, find.textContaining(marker, findRichText: true), label, requireHitTest: false);
      }
    }

    // 流式第 1 片：基准竖屏。
    await applyConfiguration(
      label: '390x844 1.0x 标准字号 流式第1片',
      size: const Size(390, 844),
      fontScale: 1.0,
      messageScale: MessageTextScale.standard,
      chunks: 1,
      busy: true,
    );

    // 窄屏 + 第 2 片。
    await applyConfiguration(
      label: '320x568 1.0x 标准字号 流式第2片',
      size: const Size(320, 568),
      fontScale: 1.0,
      messageScale: MessageTextScale.standard,
      chunks: 2,
      busy: true,
    );

    // 窄屏 + 2x 系统字体 + 应用内大字号 + 第 3 片，并在流式中展开过程摘要。
    await applyConfiguration(
      label: '320x568 2.0x 大字号 流式第3片',
      size: const Size(320, 568),
      fontScale: 2.0,
      messageScale: MessageTextScale.large,
      chunks: 3,
      busy: true,
    );
    final summaryToggle = find.byKey(const ValueKey('hermes-process-summary-toggle'));
    await _reveal(tester, summaryToggle, '流式第3片展开过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isFalse);
    await tester.tap(summaryToggle);
    _expectClean(await _settle(tester), '流式第3片点击过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
    expect(find.byType(HermesThinkingPanel), findsOneWidget);
    expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).text, contains('思考片段标记'));
    await _reveal(tester, find.byType(HermesToolCard), '流式第3片展开后的工具卡片');
    expect(find.byType(HermesToolCard), findsOneWidget);

    // 横屏 + 2x + 大字号 + 第 4 片（未闭合代码围栏）。
    await applyConfiguration(
      label: '568x320 2.0x 大字号 横屏流式第4片',
      size: const Size(568, 320),
      fontScale: 2.0,
      messageScale: MessageTextScale.large,
      chunks: 4,
      busy: true,
    );
    await _reveal(tester, summaryToggle, '横屏流式第4片过程摘要');
    expect(find.byType(HermesProcessSummary), findsOneWidget, reason: '横屏流式更新后过程摘要不应消失');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
    await _reveal(tester, find.byType(HermesThinkingPanel), '横屏流式第4片思考面板', requireHitTest: false);
    expect(
      tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).text,
      contains('思考续段标记'),
      reason: '流式更新后已展开的思考内容应更新到最新分片',
    );

    // 横屏终态。
    await applyConfiguration(
      label: '568x320 1.0x 标准字号 横屏终态',
      size: const Size(568, 320),
      fontScale: 1.0,
      messageScale: MessageTextScale.standard,
      chunks: 5,
      busy: false,
    );
    await _reveal(tester, summaryToggle, '横屏终态过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);

    // 回到竖屏终态。
    await applyConfiguration(
      label: '390x844 1.0x 标准字号 竖屏终态回正',
      size: const Size(390, 844),
      fontScale: 1.0,
      messageScale: MessageTextScale.standard,
      chunks: 5,
      busy: false,
    );
    await _reveal(tester, summaryToggle, '竖屏终态过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
    await _reveal(tester, find.byType(HermesThinkingPanel), '竖屏终态思考面板', requireHitTest: false);
    expect(
      tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).text,
      contains('思考终段标记'),
      reason: '终态后过程摘要保持展开且思考内容完整',
    );

    // 在最苛刻的窄屏 + 2x + 应用内大字号下验证所有内容与操作。
    setLogicalSize(tester, const Size(320, 568));
    tester.platformDispatcher.textScaleFactorTestValue = 2.0;
    await _setAppMessageScale(tester, MessageTextScale.large);
    _expectClean(await _settle(tester), '终态切换到 320x568 2.0x 大字号');
    await _expectChrome(tester, '终态操作基准 320x568 2.0x 大字号');

    // 长连续字符：助手大段落按字形确认首尾都真正进入窄屏视口，用户气泡整段不横向溢出。
    await _revealMarker(tester, '助手长串起点', '助手长连续字符起点');
    await _revealMarker(tester, '助手长串终点', '助手长连续字符终点');
    await _revealMarker(tester, '用户长串起点', '用户长连续字符起点');
    await _revealMarker(tester, '用户长串终点', '用户长连续字符终点');

    // 过程摘要：收起再展开，内容与开关状态一致。
    await _reveal(tester, summaryToggle, '终态过程摘要');
    await tester.tap(summaryToggle);
    _expectClean(await _settle(tester), '终态收起过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isFalse);
    expect(find.byType(HermesThinkingPanel), findsNothing);
    expect(find.byType(HermesToolCard), findsNothing);
    await tester.tap(summaryToggle);
    _expectClean(await _settle(tester), '终态重新展开过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
    expect(find.byType(HermesThinkingPanel), findsOneWidget);
    expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isTrue);
    await _reveal(tester, find.byType(HermesToolCard), '终态重新展开后的工具卡片');
    expect(find.byType(HermesToolCard), findsOneWidget);
    final toolCard = find.byType(HermesToolCard);
    final expandTool = find.descendant(of: toolCard, matching: find.byTooltip('展开工具详情'));
    expect(expandTool, findsOneWidget);
    expect(find.textContaining('执行完成', findRichText: true), findsNothing);
    await tester.tap(expandTool);
    _expectClean(await _settle(tester), '展开工具详情');
    expect(tester.widget<HermesToolCard>(toolCard).expanded, isTrue);
    final toolDetail = find.textContaining('执行完成', findRichText: true);
    expect(toolDetail, findsWidgets, reason: '展开工具卡片后应显示工具执行结果');
    await _reveal(tester, toolDetail, '工具执行详情', requireHitTest: false);
    final thoughtText = find.textContaining('思考终段标记', findRichText: true);
    await _reveal(tester, thoughtText, '终态思考正文', requireHitTest: false);

    // 富文本：提示卡片、剧透揭晓、详情展开与宽表格横向滚动。
    await _reveal(tester, find.textContaining('提示卡片标记内容', findRichText: true), '提示卡片正文', requireHitTest: false);

    expect(find.textContaining('剧透秘密标记', findRichText: true), findsNothing);
    final spoiler = find.byType(HermesSpoilerText);
    await _reveal(tester, spoiler, '剧透遮罩');
    await tester.tap(spoiler);
    _expectClean(await _settle(tester), '点击揭晓剧透');
    final revealedSpoiler = find.textContaining('剧透秘密标记', findRichText: true);
    expect(revealedSpoiler, findsWidgets, reason: '点击防剧透后应显示正文');
    await _reveal(tester, revealedSpoiler, '剧透揭晓正文', requireHitTest: false);

    expect(find.textContaining('隐藏详情正文标记', findRichText: true), findsNothing);
    final detailsSummary = find.text('展开详情标记');
    await _reveal(tester, detailsSummary, '详情折叠条');
    await tester.tap(detailsSummary);
    _expectClean(await _settle(tester), '点击展开详情');
    final detailsBody = find.textContaining('隐藏详情正文标记', findRichText: true);
    expect(detailsBody, findsWidgets, reason: '点击详情条后应显示折叠正文');
    await _reveal(tester, detailsBody, '详情正文', requireHitTest: false);

    final tableHorizontal = find.ancestor(
      of: find.byType(Table),
      matching: find.byWidgetPredicate(
        (widget) => widget is SingleChildScrollView && widget.scrollDirection == Axis.horizontal,
      ),
    );
    expect(tableHorizontal, findsWidgets, reason: '窄屏大字号下宽表格应提供横向滚动容器');
    await _reveal(tester, find.byType(Table), '富文本表格', requireHitTest: false);
    final tableState = tester.state<ScrollableState>(_scrollableInside(tableHorizontal.first));
    final tableBefore = tableState.position.pixels;
    expect(tableState.position.maxScrollExtent, greaterThan(0), reason: '320dp/2x 下三列表格应超出可视宽度');
    await _dragHorizontalToMax(tester, tableHorizontal.first, tableState, '富文本表格');
    expect(tableState.position.pixels, greaterThan(tableBefore + 1), reason: '横向拖动表格应改变滚动位置');
    await _revealMarker(tester, '表格丙标记', '表格最右列文字');
    final tableRect = tester.getRect(tableHorizontal.first);
    final tableColumnRects = _markerGlyphRects(tester, '表格丙标记');
    expect(
      tableColumnRects.any((rect) => rect.left >= tableRect.left - 1 && rect.right <= tableRect.right + 1),
      isTrue,
      reason: '横向滚到最右后第三列表格文字应落在表格视口内，实际 $tableColumnRects，表格视口 $tableRect',
    );

    // 宽代码块。
    final codeBlock = find.byType(HermesCodeBlock);
    await _reveal(tester, codeBlock, '宽代码块', requireHitTest: false);
    final code = tester.widget<HermesCodeBlock>(codeBlock).code;
    expect(code, _codeLines.join('\n'), reason: '终态代码块应包含完整多行代码');
    expect(find.text('展开剩余 14 行'), findsOneWidget);
    expect(_richTextContains(tester, codeBlock, 'CODE_FINAL_LINE'), isFalse, reason: '折叠的 26 行代码不应提前渲染第 26 行');

    final horizontal = _horizontalCodeScroll(codeBlock);
    expect(horizontal, findsOneWidget, reason: '默认不换行代码块应有横向滚动区');
    final codeScrollState = tester.state<ScrollableState>(_scrollableInside(horizontal));
    expect(codeScrollState.position.maxScrollExtent, greaterThan(0), reason: '超宽代码行应产生横向滚动范围');
    await _reveal(tester, find.byKey(const ValueKey('hermes-code-copy')), '代码块顶栏');
    final codeBefore = codeScrollState.position.pixels;
    await _dragHorizontalToMax(tester, horizontal, codeScrollState, '宽代码行');
    expect(codeScrollState.position.pixels, greaterThan(codeBefore + 1), reason: '横向拖动宽代码应改变滚动位置');
    final codeViewport = tester.getRect(horizontal);
    final codeListRect = tester.getRect(_chatList());
    final tailRects = _markerGlyphRects(tester, 'CODE_TAIL', scope: codeBlock);
    expect(
      tailRects.any(
        (rect) =>
            rect.left >= codeViewport.left - 1 && rect.right <= codeViewport.right + 1 && rect.overlaps(codeListRect),
      ),
      isTrue,
      reason: '横向滚到最右后宽代码尾部应真正进入代码视口，实际 $tailRects，代码视口 $codeViewport',
    );

    // 自动换行开关应移除横向滚动并保留完整代码。
    await _reveal(tester, find.byKey(const ValueKey('hermes-code-wrap')), '代码自动换行开关');
    await tester.tap(find.byKey(const ValueKey('hermes-code-wrap')));
    _expectClean(await _settle(tester), '打开代码自动换行');
    expect(_horizontalCodeScroll(codeBlock), findsNothing, reason: '自动换行后代码卡片不应再横向滚动');
    expect(find.byTooltip('关闭自动换行'), findsOneWidget);
    final codeRect = tester.getRect(codeBlock);
    final listRect = tester.getRect(_chatList());
    expect(codeRect.left, greaterThanOrEqualTo(listRect.left - 0.5), reason: '自动换行后的代码卡片不应溢出消息视口左侧');
    expect(codeRect.right, lessThanOrEqualTo(listRect.right + 0.5), reason: '自动换行后的代码卡片不应溢出消息视口右侧');
    expect(tester.widget<HermesCodeBlock>(codeBlock).code, _codeLines.join('\n'));

    // 再切回不换行，恢复横向滚动。
    await tester.tap(find.byKey(const ValueKey('hermes-code-wrap')));
    _expectClean(await _settle(tester), '关闭代码自动换行');
    expect(_horizontalCodeScroll(codeBlock), findsOneWidget);
    expect(find.byTooltip('自动换行'), findsOneWidget);

    // 复制操作反馈。
    final copyFinder = find.byKey(const ValueKey('hermes-code-copy'));
    await _reveal(tester, copyFinder, '代码复制按钮');
    await tester.tap(copyFinder);
    _expectClean(await _settle(tester), '复制代码');
    expect(find.text('代码已复制'), findsOneWidget);
    expect(copied, [_codeLines.join('\n')], reason: '复制操作应把完整代码写入剪贴板');
    await tester.pump(const Duration(seconds: 5));
    _expectClean(await _settle(tester), '复制提示消失');

    // 折叠/展开代码。
    final codeFold = find.byKey(const ValueKey('hermes-code-fold'));
    await _reveal(tester, codeFold, '代码折叠开关');
    expect(find.text('展开剩余 14 行'), findsOneWidget);
    await tester.tap(codeFold);
    _expectClean(await _settle(tester), '展开全部代码');
    expect(find.text('收起代码'), findsOneWidget);
    expect(_richTextContains(tester, codeBlock, 'CODE_FINAL_LINE'), isTrue, reason: '展开后应渲染末行代码');

    // 全屏查看与返回。
    await _reveal(tester, find.byKey(const ValueKey('hermes-code-fullscreen')), '代码全屏按钮');
    await tester.tap(find.byKey(const ValueKey('hermes-code-fullscreen')));
    _expectClean(await _settle(tester), '进入代码全屏');
    await tester.pump(const Duration(milliseconds: 350));
    _expectClean(await _settle(tester), '代码全屏路由动画');
    expect(find.byType(AppBar), findsOneWidget);
    final fullscreenBlocks = tester
        .widgetList<HermesCodeBlock>(find.byType(HermesCodeBlock))
        .where((block) => block.fullscreen);
    expect(fullscreenBlocks, hasLength(1), reason: '全屏页应展示一个全屏代码块');
    expect(fullscreenBlocks.single.code, _codeLines.join('\n'));
    final fullscreenCode = find.byWidgetPredicate((widget) => widget is HermesCodeBlock && widget.fullscreen);
    expect(_richTextContains(tester, fullscreenCode, 'CODE_FINAL_LINE'), isTrue);
    expect(_horizontalCodeScroll(fullscreenCode), findsOneWidget, reason: '全屏页沿用不换行模式时仍可横向查看超宽代码');

    await tester.binding.handlePopRoute();
    await _settle(tester);
    await tester.pump(const Duration(milliseconds: 350));
    _expectClean(await _settle(tester), '退出代码全屏');
    expect(find.byType(AppBar), findsNothing);
    expect(find.byType(HermesCodeBlock), findsOneWidget);
    await _expectChrome(tester, '退出代码全屏后');
  });

  testWidgets('滚动阅读：流式分片增长与横竖屏/字体切换不拽回阅读位置，手动回到底部后继续跟随终态', (tester) async {
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final chat = await mountChat(tester);
    await _sendMessage(tester, '开始滚动阅读检查');
    await _settle(tester);
    setLogicalSize(tester, const Size(320, 568));
    _expectClean(await _settle(tester), '滚动测试初始化 320x568');

    final history = <Map<Object?, Object?>>[
      for (var i = 0; i < 8; i++) ...[
        userMessage('hu$i', '历史问题 $i：请检查消息列表滚动阅读与流式更新。'),
        assistantMessage('ha$i', text: '历史回答 $i：长内容滚动时应保持用户阅读位置，不被流式分片强行拽到底部。'),
      ],
    ];

    _turnFrame(chat, busy: true, chunks: 1, history: history);
    _expectClean(await _settle(tester), '滚动测试首帧流式内容');
    await _expectChrome(tester, '滚动测试首帧');

    final list = _chatList();
    final scroll = tester.widget<ListView>(list).controller!;
    expect(scroll.position.maxScrollExtent, greaterThan(200), reason: '历史 + 流式内容应产生足够滚动范围');
    expect((scroll.position.maxScrollExtent - scroll.position.pixels).abs(), lessThan(1), reason: '首帧后应贴近底部');

    // 在流式阶段展开过程摘要，后续应保持展开。
    final summaryToggle = find.byKey(const ValueKey('hermes-process-summary-toggle'));
    await _reveal(tester, summaryToggle, '滚动测试展开摘要');
    await tester.tap(summaryToggle);
    _expectClean(await _settle(tester), '滚动测试点击摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);

    // 用户向上翻到历史消息阅读。
    await _dragList(tester, 600, '滚动阅读向上翻历史', times: 2);
    await _reveal(tester, find.textContaining('历史问题', findRichText: true), '滚动阅读历史消息', requireHitTest: false);
    final readingOffset = scroll.position.pixels;
    expect(scroll.position.maxScrollExtent - readingOffset, greaterThan(120), reason: '用户应已离开底部阅读历史');
    expect(find.textContaining('历史问题', findRichText: true), findsWidgets, reason: '滚动阅读时应能看到历史消息');

    // 阅读中流式分片继续增长：不应拽回底部。
    _turnFrame(chat, busy: true, chunks: 2, history: history);
    _expectClean(await _settle(tester), '阅读中流式第2片');
    expect((scroll.position.pixels - readingOffset).abs(), lessThan(1), reason: '用户阅读历史时流式分片不应改变滚动位置');
    await _expectChrome(tester, '阅读中流式第2片');

    // 阅读中切换横屏并放大字体。
    setLogicalSize(tester, const Size(568, 320));
    tester.platformDispatcher.textScaleFactorTestValue = 1.6;
    _expectClean(await _settle(tester), '阅读中切横屏与 1.6x 字体');
    await _expectChrome(tester, '阅读中横屏 1.6x');
    final afterGeometryOffset = scroll.position.pixels;
    expect(scroll.position.maxScrollExtent - afterGeometryOffset, greaterThan(120), reason: '切横屏后仍在阅读位置而非底部');

    _turnFrame(chat, busy: true, chunks: 3, history: history);
    _expectClean(await _settle(tester), '阅读中流式第3片（横屏 1.6x）');
    expect((scroll.position.pixels - afterGeometryOffset).abs(), lessThan(1), reason: '横屏大字体下阅读历史时流式分片仍不应改变滚动位置');

    // 用户手动滑回底部。
    for (var i = 0; i < 12; i++) {
      if ((scroll.position.maxScrollExtent - scroll.position.pixels).abs() < 1) break;
      await _dragList(tester, -620, '手动滑回底部第 ${i + 1} 次');
    }
    expect((scroll.position.maxScrollExtent - scroll.position.pixels).abs(), lessThan(1), reason: '用户手动向上滑动后应能回到底部');
    await _reveal(tester, find.textContaining('展开详情标记', findRichText: true), '回到底部后的详情条', requireHitTest: false);

    // 回到底部后接收终态：自动跟随到底，最新结尾可见。
    _turnFrame(chat, busy: false, chunks: 5, history: history);
    _expectClean(await _settle(tester), '回到底部后的终态更新');
    expect(
      (scroll.position.maxScrollExtent - scroll.position.pixels).abs(),
      lessThan(2),
      reason: '用户回到底部后终态内容应自动跟随到最新底部',
    );
    final endMarker = find.textContaining('结尾标记', findRichText: true);
    await _reveal(tester, endMarker, '终态结尾标记', requireHitTest: false);
    final listRect = tester.getRect(list);
    final endRect = tester.getRect(endMarker.first);
    expect(
      endRect.top >= listRect.top - 0.5 && endRect.bottom <= listRect.bottom + 0.5,
      isTrue,
      reason: '终态结尾标记应完整落在消息视口内，实际 $endRect，视口 $listRect',
    );

    // 滚动位置与摘要状态未丢失。
    await _reveal(tester, summaryToggle, '终态过程摘要');
    expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
    expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).text, contains('思考终段标记'));
    await _expectChrome(tester, '终态滚动验证结束');
  });
}
