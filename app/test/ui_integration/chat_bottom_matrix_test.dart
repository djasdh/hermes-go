import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';
import '../support/ui/chat_morph_probe.dart';

const _errorText = '同步失败：连接已中断，请稍后重试';
const _pixelPngBase64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
final Uint8List _tinyPng = base64Decode(_pixelPngBase64);
final String _pixelDataUri = 'data:image/png;base64,$_pixelPngBase64';

class _Dimension {
  const _Dimension(this.name, this.values);
  final String name;
  final List<String> values;
}

class _Scenario {
  _Scenario(this.id, this.values);

  final int id;
  final Map<String, String> values;

  String value(String name) => values[name]!;

  String get signature => dimensions.map((d) => '${d.name}=${values[d.name]}').join('|');

  String get label => dimensions.map((d) => '${d.name}=${values[d.name]}').join(' · ');

  String get tag => '[底部矩阵 #$id] $label';
}

class _Env {
  const _Env(this.width, this.height, this.keyboard);
  final double width;
  final double height;
  final double keyboard;
}

const Map<String, _Env> _environments = {
  '320x568-k0': _Env(320, 568, 0),
  '320x568-k260': _Env(320, 568, 260),
  '360x640-k280': _Env(360, 640, 280),
  '430x720-k0': _Env(430, 720, 0),
};

const List<_Dimension> dimensions = [
  _Dimension('promptState', ['none', 'approval1', 'approval2', 'clarify', 'mixed']),
  _Dimension('extras', ['none', 'images', 'queue', 'error', 'all']),
  _Dimension('draftLines', ['3', '4', '5']),
  _Dimension('fontScale', ['1.0', '1.3', '1.6', '2.0']),
  _Dimension('environment', ['320x568-k0', '320x568-k260', '360x640-k280', '430x720-k0']),
  _Dimension('busy', ['false', 'true']),
];

String _pairKey(String dimA, String valueA, String dimB, String valueB) => '$dimA=$valueA|$dimB=$valueB';

/// 确定性贪心两两覆盖矩阵：先生成前两因子的全组合并贪心补齐其余因子，
/// 再为尚未覆盖的因子对补行并删除冗余行。测试会校验所有因子对确实出现。
List<_Scenario> _buildMatrix() {
  final rows = <List<String>>[];
  final covered = <String>{};

  Iterable<String> pairsOf(List<String> row, {int? onlyWithIndex}) sync* {
    for (var i = 0; i < dimensions.length; i++) {
      if (i == onlyWithIndex) continue;
      for (var j = i + 1; j < dimensions.length; j++) {
        if (j == onlyWithIndex) continue;
        yield _pairKey(dimensions[i].name, row[i], dimensions[j].name, row[j]);
      }
    }
  }

  void addRow(List<String> row) {
    rows.add(row);
    covered.addAll(pairsOf(row));
  }

  final first = dimensions[0];
  final second = dimensions[1];
  for (final a in first.values) {
    for (final b in second.values) {
      final row = List<String>.filled(dimensions.length, '');
      row[0] = a;
      row[1] = b;
      for (var k = 2; k < dimensions.length; k++) {
        var bestValue = dimensions[k].values.first;
        var bestGain = -1;
        for (final candidate in dimensions[k].values) {
          row[k] = candidate;
          var gain = 0;
          for (var j = 0; j < k; j++) {
            final pair = j == 0
                ? _pairKey(dimensions[0].name, row[0], dimensions[k].name, candidate)
                : _pairKey(dimensions[j].name, row[j], dimensions[k].name, candidate);
            if (!covered.contains(pair)) gain++;
          }
          if (gain > bestGain) {
            bestGain = gain;
            bestValue = candidate;
          }
        }
        row[k] = bestValue;
      }
      addRow(row);
    }
  }

  final allPairs = <String>[];
  for (var i = 0; i < dimensions.length; i++) {
    for (var j = i + 1; j < dimensions.length; j++) {
      for (final a in dimensions[i].values) {
        for (final b in dimensions[j].values) {
          allPairs.add(_pairKey(dimensions[i].name, a, dimensions[j].name, b));
        }
      }
    }
  }

  while (true) {
    final missing = allPairs.firstWhereOrNull((pair) => !covered.contains(pair));
    if (missing == null) break;
    final parts = missing.split('|');
    final left = parts[0].split('=');
    final right = parts[1].split('=');
    final i = dimensions.indexWhere((d) => d.name == left[0]);
    final j = dimensions.indexWhere((d) => d.name == right[0]);
    final row = List<String>.filled(dimensions.length, '');
    row[i] = left[1];
    row[j] = right[1];
    final assigned = <int>{i, j};
    for (var k = 0; k < dimensions.length; k++) {
      if (assigned.contains(k)) continue;
      var bestValue = dimensions[k].values.first;
      var bestGain = -1;
      for (final candidate in dimensions[k].values) {
        var gain = 0;
        for (final idx in assigned) {
          final pair = _pairKey(dimensions[idx].name, row[idx], dimensions[k].name, candidate);
          if (!covered.contains(pair)) gain++;
        }
        if (gain > bestGain) {
          bestGain = gain;
          bestValue = candidate;
        }
      }
      row[k] = bestValue;
      assigned.add(k);
    }
    addRow(row);
  }

  // 删除不承担任何唯一因子对的行，保持矩阵紧凑且结果确定。
  final counts = <String, int>{};
  for (final row in rows) {
    for (final pair in pairsOf(row)) {
      counts[pair] = (counts[pair] ?? 0) + 1;
    }
  }
  for (var r = rows.length - 1; r >= 0; r--) {
    final row = rows[r];
    final rowPairs = pairsOf(row).toList();
    if (rowPairs.every((pair) => (counts[pair] ?? 0) > 1)) {
      for (final pair in rowPairs) {
        counts[pair] = counts[pair]! - 1;
      }
      rows.removeAt(r);
    }
  }

  return [
    for (var i = 0; i < rows.length; i++)
      _Scenario(i + 1, {for (var d = 0; d < dimensions.length; d++) dimensions[d].name: rows[i][d]}),
  ];
}

extension _FirstWhereOrNull<E> on Iterable<E> {
  E? firstWhereOrNull(bool Function(E element) test) {
    for (final element in this) {
      if (test(element)) return element;
    }
    return null;
  }
}

Finder _composerField() => find.byWidgetPredicate(
  (widget) =>
      widget is TextField &&
      (widget.decoration?.hintText == '和 Hermes 说点什么……' || widget.decoration?.hintText == '排队消息……'),
);

Rect _visibleViewport(WidgetTester tester) {
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  return Rect.fromLTWH(0, 0, size.width, size.height - keyboard);
}

String _draftFor(int lines) => [for (var i = 1; i <= lines; i++) '第$i行草稿'].join('\n');

Future<void> _pumpSettle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
}

Future<void> _expectReachable(
  WidgetTester tester,
  Finder finder,
  String tag,
  String label, {
  bool reveal = false,
}) async {
  expect(finder, findsOneWidget, reason: '$tag：$label 应存在且唯一');
  if (reveal) {
    await tester.ensureVisible(finder);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(finder, findsOneWidget, reason: '$tag：$label 滚动后应仍存在且唯一');
  }
  final rect = tester.getRect(finder);
  final visible = _visibleViewport(tester);
  expect(
    rect.isEmpty || visible.intersect(rect) != rect,
    isFalse,
    reason:
        '$tag：$label 未完整落在可见区域，控件 $rect，可见区域 $visible，键盘 ${tester.view.viewInsets.bottom / tester.view.devicePixelRatio}dp',
  );
  expect(finder.hitTestable(), findsOneWidget, reason: '$tag：$label 中心无法命中，控件 $rect，可见区域 $visible');
}

Future<void> _expectVisibleContent(
  WidgetTester tester,
  Finder finder,
  String tag,
  String label, {
  bool reveal = false,
}) async {
  expect(finder, findsOneWidget, reason: '$tag：$label 应存在且唯一');
  if (reveal) {
    await tester.ensureVisible(finder);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
  }
  final rect = tester.getRect(finder);
  final visible = _visibleViewport(tester);
  expect(rect.isEmpty || visible.intersect(rect) != rect, isFalse, reason: '$tag：$label 不可见，内容区域 $rect，可见区域 $visible');
}

void _expectNoFlutterErrors(List<String> errors, String tag) {
  expect(errors, isEmpty, reason: '$tag：布局/绘制异常：${errors.join(' | ')}');
}

Future<void> _enterDraft(WidgetTester tester, String text, String tag) async {
  final field = _composerField();
  expect(field, findsOneWidget, reason: '$tag：聊天输入框应唯一存在');
  await tester.tap(field);
  await tester.pump();
  await tester.enterText(field, text);
  await tester.pump();
}

Map<String, Object?> _approvalCommand(String id) => {
  'kind': 'approval',
  'prompt_id': id,
  'session_id': 's1',
  'execution_generation': 1,
  'approvalKind': 'command',
  'command': 'echo hermes-matrix-$id',
  'description': '执行矩阵测试命令 $id',
  'choices': ['once', 'session', 'deny'],
};

Map<String, Object?> _approvalPath(String id) => {
  'kind': 'approval',
  'prompt_id': id,
  'session_id': 's1',
  'execution_generation': 1,
  'approvalKind': 'access',
  'description': '写入工作区报告 $id',
  'path': '/workspace/reports/$id.txt',
  'access': 'read_write',
  'host': 'build.local',
  'toolName': 'write_file',
  'risk': 'high',
  'choices': ['once', 'always', 'deny'],
};

Map<String, Object?> _clarifyQuestionnaire(String id) => {
  'kind': 'clarify',
  'prompt_id': id,
  'session_id': 's1',
  'execution_generation': 1,
  'description': '请先补充发布参数',
  'questions': [
    {
      'qid': 'env',
      'question': '选择部署环境',
      'choices': ['预发', '生产'],
    },
    {
      'qid': 'platforms',
      'question': '选择目标平台',
      'choices': ['iOS', 'Android'],
      'multiSelect': true,
    },
    {'qid': 'note', 'question': '补充发布说明'},
  ],
};

Map<String, Object?> _clarifyInteractionQuestionnaire(String id) => {
  'kind': 'clarify',
  'prompt_id': id,
  'session_id': 's1',
  'execution_generation': 1,
  'description': '请先补充发布参数',
  'questions': [
    {
      'qid': 'platforms',
      'question': '选择目标平台',
      'choices': ['iOS', 'Android'],
      'multiSelect': true,
    },
    {'qid': 'note', 'question': '补充发布说明'},
  ],
};

List<Map<String, Object?>> _promptsFor(String state) => switch (state) {
  'none' => const [],
  'approval1' => [_approvalCommand('p1')],
  'approval2' => [_approvalCommand('p1'), _approvalPath('p2')],
  'clarify' => [_clarifyQuestionnaire('q1')],
  'mixed' => [_approvalCommand('p1'), _clarifyQuestionnaire('q1')],
  _ => throw ArgumentError.value(state, 'state'),
};

List<Map<String, Object?>> _queueItems() => [
  {'id': 'adm-1', 'text': '排队的补充说明一', 'serverStatus': 'queued'},
  {'id': 'adm-2', 'text': '排队的补充说明二', 'displayText': '排队显示文本二', 'serverStatus': 'queued'},
];

bool _hasQueue(String extras) => extras == 'queue' || extras == 'all';
bool _hasImages(String extras) => extras == 'images' || extras == 'all';
bool _hasError(String extras) => extras == 'error' || extras == 'all';

Future<void> _checkApprovalCard(
  WidgetTester tester,
  String promptId,
  String tag, {
  required String title,
  required List<String> choices,
  String? description,
  String? command,
  String? path,
  String? host,
  String? risk,
}) async {
  final card = find.byKey(ValueKey('prompt-$promptId'));
  await _expectVisibleContent(tester, card, tag, '审批卡 $promptId');
  final titleFinder = find.descendant(of: card, matching: find.text(title));
  await _expectVisibleContent(tester, titleFinder, tag, '审批卡 $promptId 标题 $title', reveal: true);
  if (description != null) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.textContaining(description)),
      tag,
      '审批卡 $promptId 描述',
      reveal: true,
    );
  }
  if (command != null) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.textContaining(command)),
      tag,
      '审批卡 $promptId 命令',
      reveal: true,
    );
  }
  if (path != null) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.textContaining(path)),
      tag,
      '审批卡 $promptId 路径',
      reveal: true,
    );
  }
  if (host != null) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.textContaining(host)),
      tag,
      '审批卡 $promptId 主机',
      reveal: true,
    );
  }
  if (risk != null) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.textContaining(risk)),
      tag,
      '审批卡 $promptId 风险',
      reveal: true,
    );
  }
  for (final label in choices) {
    final action = find.descendant(of: card, matching: find.text(label));
    await _expectReachable(tester, action, tag, '审批卡 $promptId 操作 $label', reveal: true);
  }
}

Future<void> _checkClarifyCard(WidgetTester tester, String promptId, String tag) async {
  final card = find.byKey(ValueKey('prompt-$promptId'));
  await _expectVisibleContent(tester, card, tag, '提问卡 $promptId');
  await _expectVisibleContent(
    tester,
    find.descendant(of: card, matching: find.text('需要补充信息')),
    tag,
    '提问卡 $promptId 标题',
    reveal: true,
  );
  for (final question in const ['选择部署环境', '选择目标平台', '补充发布说明']) {
    await _expectVisibleContent(
      tester,
      find.descendant(of: card, matching: find.text(question)),
      tag,
      '提问卡 $promptId 问题 $question',
      reveal: true,
    );
  }
  for (final choice in const ['预发', '生产', 'iOS', 'Android']) {
    await _expectReachable(
      tester,
      find.descendant(of: card, matching: find.text(choice)),
      tag,
      '提问卡 $promptId 选项 $choice',
      reveal: true,
    );
  }
  final freeForm = find.descendant(of: card, matching: find.byType(TextFormField));
  expect(freeForm, findsOneWidget, reason: '$tag：提问卡 $promptId 应有自由输入框');
  await _expectReachable(tester, freeForm, tag, '提问卡 $promptId 自由输入', reveal: true);
  await _expectReachable(
    tester,
    find.descendant(of: card, matching: find.widgetWithText(FilledButton, '提交')),
    tag,
    '提问卡 $promptId 提交按钮',
    reveal: true,
  );
}

Future<void> _checkPromptState(WidgetTester tester, String state, String tag) async {
  final prompts = _promptsFor(state);
  expect(find.byType(HermesPromptCard), findsNWidgets(prompts.length), reason: '$tag：待处理卡片数量与状态不符');
  switch (state) {
    case 'none':
      return;
    case 'approval1':
      await _checkApprovalCard(
        tester,
        'p1',
        tag,
        title: '需要授权：执行命令',
        choices: const ['允许一次', '本会话允许', '拒绝'],
        description: '执行矩阵测试命令 p1',
        command: 'echo hermes-matrix-p1',
      );
    case 'approval2':
      await _checkApprovalCard(
        tester,
        'p1',
        tag,
        title: '需要授权：执行命令',
        choices: const ['允许一次', '本会话允许', '拒绝'],
        description: '执行矩阵测试命令 p1',
        command: 'echo hermes-matrix-p1',
      );
      await _checkApprovalCard(
        tester,
        'p2',
        tag,
        title: '需要授权：访问文件',
        choices: const ['允许一次', '始终允许', '拒绝'],
        description: '写入工作区报告 p2',
        path: '/workspace/reports/p2.txt',
        host: 'build.local',
        risk: '风险 high',
      );
    case 'clarify':
      await _checkClarifyCard(tester, 'q1', tag);
    case 'mixed':
      await _checkApprovalCard(
        tester,
        'p1',
        tag,
        title: '需要授权：执行命令',
        choices: const ['允许一次', '本会话允许', '拒绝'],
        description: '执行矩阵测试命令 p1',
        command: 'echo hermes-matrix-p1',
      );
      await _checkClarifyCard(tester, 'q1', tag);
  }
}

Future<void> _checkExtras(WidgetTester tester, ChatHarness chat, String extras, bool busy, String tag) async {
  if (_hasError(extras)) {
    expect(chat.controller.error, _errorText, reason: '$tag：错误状态应已设置');
    await _expectVisibleContent(tester, find.text(_errorText), tag, '错误条文本');
  } else {
    expect(chat.controller.error, isNull, reason: '$tag：不应出现错误状态');
    expect(find.text(_errorText), findsNothing, reason: '$tag：不应渲染错误条');
  }

  if (_hasQueue(extras)) {
    await _expectVisibleContent(tester, find.text('排队中 · 2 条'), tag, '排队标题', reveal: true);
    for (final entry in const [('adm-1', '排队的补充说明一'), ('adm-2', '排队显示文本二')]) {
      final chip = find.byKey(ValueKey('queued-prompt-${entry.$1}'));
      final text = find.descendant(of: chip, matching: find.text(entry.$2));
      await _expectVisibleContent(tester, text, tag, '排队项 ${entry.$1}', reveal: true);
      final cancel = find.descendant(of: chip, matching: find.byTooltip('取消排队'));
      await _expectReachable(tester, cancel, tag, '排队项 ${entry.$1} 取消按钮', reveal: true);
    }
    if (!busy) {
      await _expectVisibleContent(tester, find.text('会话已中断，排队消息未执行'), tag, '中断排队提示', reveal: true);
      await _expectReachable(tester, find.text('新建会话'), tag, '中断排队新建会话按钮', reveal: true);
    } else {
      expect(find.text('会话已中断，排队消息未执行'), findsNothing, reason: '$tag：运行中不应出现中断排队提示');
    }
  } else {
    expect(find.textContaining('排队中 ·'), findsNothing, reason: '$tag：不应渲染排队条');
    expect(find.text('会话已中断，排队消息未执行'), findsNothing, reason: '$tag：不应渲染中断排队提示');
  }

  if (_hasImages(extras)) {
    await _expectVisibleContent(tester, find.text('待发送图片 · 2/4'), tag, '待发送图片标题', reveal: true);
    for (final image in chat.controller.pendingImages) {
      final tile = find.byTooltip(image.name);
      expect(tile, findsOneWidget, reason: '$tag：待发送图片 ${image.name} 应存在');
      final imageFinder = find.descendant(of: tile, matching: find.byType(Image));
      expect(imageFinder, findsOneWidget, reason: '$tag：待发送图片 ${image.name} 缩略图应存在');
      await _expectVisibleContent(tester, imageFinder, tag, '待发送图片 ${image.name} 缩略图', reveal: true);
      final remove = find.descendant(of: tile, matching: find.byTooltip('移除图片'));
      await _expectReachable(tester, remove, tag, '移除图片 ${image.name}', reveal: true);
    }
  } else {
    expect(find.textContaining('待发送图片'), findsNothing, reason: '$tag：不应渲染待发送图片');
  }
}

Future<void> _checkTopAndComposer(
  WidgetTester tester,
  String tag,
  String draft,
  int lines,
  double fontScale,
  bool busy,
) async {
  for (final label in const ['历史会话', 'Live 语音', '更多']) {
    await _expectReachable(tester, find.byTooltip(label), tag, '顶栏 $label');
  }

  final fieldFinder = _composerField();
  await _expectReachable(tester, fieldFinder, tag, '聊天输入框');
  final field = tester.widget<TextField>(fieldFinder);
  expect(field.controller!.text, draft, reason: '$tag：草稿文本应保持完整');
  expect(field.maxLines, 5, reason: '$tag：多行草稿应使用最多 5 行输入框');
  final style = field.style!;
  final lineHeight = style.fontSize! * (style.height ?? 1.2) * fontScale;
  final fieldHeight = tester.getSize(fieldFinder).height;
  expect(
    fieldHeight,
    greaterThanOrEqualTo(lineHeight * (lines - 0.35)),
    reason: '$tag：$lines 行草稿应实际展开为多行高度，实际 $fieldHeight，单行约 $lineHeight',
  );

  await _expectReachable(tester, find.byTooltip('上传图片'), tag, '上传图片按钮');
  final send = find.byIcon(Icons.arrow_upward_rounded);
  await _expectReachable(tester, send, tag, '发送按钮');
  final labels = find
      .ancestor(of: send, matching: find.byType(Semantics))
      .evaluate()
      .map((element) => (element.widget as Semantics).properties.label)
      .whereType<String>()
      .toList();
  expect(labels, contains(busy ? '排队发送' : '发送'), reason: '$tag：运行中发送按钮语义应为排队发送，实际语义标签 $labels');

  final shellIssues = composerShellIssues(tester, tag);
  expect(shellIssues, isEmpty, reason: '$tag：${shellIssues.join(' | ')}');
}

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });

  final matrix = _buildMatrix();

  test('确定性覆盖矩阵包含所有因子两两组合且无重复行', () {
    expect(matrix.map((scenario) => scenario.signature).toSet(), hasLength(matrix.length));
    final seen = <String>{};
    for (final scenario in matrix) {
      for (var i = 0; i < dimensions.length; i++) {
        for (var j = i + 1; j < dimensions.length; j++) {
          seen.add(
            _pairKey(
              dimensions[i].name,
              scenario.value(dimensions[i].name),
              dimensions[j].name,
              scenario.value(dimensions[j].name),
            ),
          );
        }
      }
    }
    var expectedPairs = 0;
    for (var i = 0; i < dimensions.length; i++) {
      for (var j = i + 1; j < dimensions.length; j++) {
        expectedPairs += dimensions[i].values.length * dimensions[j].values.length;
      }
    }
    expect(seen, hasLength(expectedPairs), reason: '矩阵应覆盖全部因子对');
    debugPrint('底部矩阵：${dimensions.length} 个因子 ${expectedPairs} 对组合 -> ${matrix.length} 个确定性场景');
  });

  for (final scenario in matrix) {
    testWidgets('${scenario.tag}', (tester) async {
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final tag = scenario.tag;
      final promptState = scenario.value('promptState');
      final extras = scenario.value('extras');
      final lines = int.parse(scenario.value('draftLines'));
      final fontScale = double.parse(scenario.value('fontScale'));
      final env = _environments[scenario.value('environment')]!;
      final busy = scenario.value('busy') == 'true';
      final draft = _draftFor(lines);

      final chat = await mountChat(
        tester,
        seed: (controller) async {
          await controller.ensureSession();
          if (_hasImages(extras)) {
            expect(controller.addPendingImage(name: 'matrix-1.png', bytes: _tinyPng), isNull);
            expect(controller.addPendingImage(name: 'matrix-2.png', bytes: _tinyPng), isNull);
          }
        },
      );
      final errors = <String>[];
      errors.addAll(drainFlutterExceptions(tester));

      tester.platformDispatcher.textScaleFactorTestValue = fontScale;
      setLogicalSize(tester, Size(env.width, env.height));
      await _pumpSettle(tester);
      errors.addAll(drainFlutterExceptions(tester));

      chat.events.changed(
        patch: {
          'busy': busy,
          'model': 'm0',
          'provider': 'auto',
          'execution_generation': 1,
          'prompts': _promptsFor(promptState),
          'queue': _hasQueue(extras) ? _queueItems() : const <Object?>[],
        },
        messages: [
          userMessage('u0', '历史问题'),
          assistantMessage('a0', text: '历史回答'),
        ],
      );
      if (_hasError(extras)) {
        chat.controller.error = _errorText;
        chat.controller.emit();
      }
      await _pumpSettle(tester);
      errors.addAll(drainFlutterExceptions(tester));

      await _enterDraft(tester, draft, tag);
      await _pumpSettle(tester);
      errors.addAll(drainFlutterExceptions(tester));

      if (env.keyboard > 0) {
        setKeyboardInset(tester, env.keyboard);
        await _pumpSettle(tester);
        errors.addAll(drainFlutterExceptions(tester));
      }

      _expectNoFlutterErrors(errors, tag);

      await _checkTopAndComposer(tester, tag, draft, lines, fontScale, busy);
      errors.addAll(drainFlutterExceptions(tester));
      _expectNoFlutterErrors(errors, tag);

      await _checkExtras(tester, chat, extras, busy, tag);
      errors.addAll(drainFlutterExceptions(tester));
      _expectNoFlutterErrors(errors, tag);

      await _checkPromptState(tester, promptState, tag);
      errors.addAll(drainFlutterExceptions(tester));
      _expectNoFlutterErrors(errors, tag);

      expect(_composerField(), findsOneWidget, reason: '$tag：操作检查后输入框仍应存在');
      expect(tester.widget<TextField>(_composerField()).controller!.text, draft, reason: '$tag：操作检查后草稿不应丢失');
    });
  }

  testWidgets('交互：双审批卡可逐条允许并随服务端快照保留剩余审批', (tester) async {
    const tag = '[交互 双审批] 430x720 1.0x';
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.0;
    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(430, 720));
    await _pumpSettle(tester);

    chat.events.changed(
      patch: {
        'busy': true,
        'model': 'm0',
        'provider': 'auto',
        'execution_generation': 1,
        'prompts': [_approvalCommand('p1'), _approvalPath('p2')],
      },
      messages: [
        userMessage('u1', '请执行两个操作'),
        assistantMessage('a1', reasoning: '等待审批'),
      ],
    );
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：初始渲染不应异常');
    expect(find.byType(HermesPromptCard), findsNWidgets(2), reason: '$tag：应显示两张审批卡');

    final p2 = find.byKey(const ValueKey('prompt-p2'));
    final allowP2 = find.descendant(of: p2, matching: find.text('允许一次'));
    await _expectReachable(tester, allowP2, tag, '第二审批卡允许一次', reveal: true);
    await tester.tap(allowP2);
    await _pumpSettle(tester);
    expect(chat.controller.error, isNull, reason: '$tag：第二审批允许不应报错');
    expect(chat.controller.pendingPrompts, hasLength(2), reason: '$tag：回复成功后等待服务端快照移除卡片');

    chat.events.changed(
      patch: {
        'busy': true,
        'prompts': [_approvalCommand('p1')],
      },
      messages: [
        userMessage('u1', '请执行两个操作'),
        assistantMessage('a1', reasoning: '等待审批'),
      ],
    );
    await _pumpSettle(tester);
    expect(find.byKey(const ValueKey('prompt-p2')), findsNothing, reason: '$tag：服务端移除后第二审批卡应消失');
    expect(find.byKey(const ValueKey('prompt-p1')), findsOneWidget, reason: '$tag：第一审批卡应保留');

    final p1 = find.byKey(const ValueKey('prompt-p1'));
    final allowP1 = find.descendant(of: p1, matching: find.text('允许一次'));
    await _expectReachable(tester, allowP1, tag, '第一审批卡允许一次', reveal: true);
    await tester.tap(allowP1);
    await _pumpSettle(tester);
    expect(chat.controller.error, isNull, reason: '$tag：第一审批允许不应报错');
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：交互结束后不应出现布局异常');
  });

  testWidgets('交互：多问题提问卡需全部回答才启用提交并成功提交', (tester) async {
    const tag = '[交互 多问题] 430x720 1.0x';
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.0;
    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(430, 720));
    await _pumpSettle(tester);

    chat.events.changed(
      patch: {
        'busy': true,
        'model': 'm0',
        'provider': 'auto',
        'execution_generation': 1,
        'prompts': [_clarifyInteractionQuestionnaire('q1')],
      },
      messages: [
        userMessage('u1', '帮我发布'),
        assistantMessage('a1', reasoning: '需要更多信息'),
      ],
    );
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：初始渲染不应异常');

    final card = find.byKey(const ValueKey('prompt-q1'));
    expect(card, findsOneWidget, reason: '$tag：提问卡应存在');
    final submitFinder = find.descendant(of: card, matching: find.widgetWithText(FilledButton, '提交'));
    expect(tester.widget<FilledButton>(submitFinder).onPressed, isNull, reason: '$tag：未回答前提交按钮应禁用');

    for (final label in const ['iOS', 'Android']) {
      final option = find.descendant(of: card, matching: find.text(label));
      await _expectReachable(tester, option, tag, '多选项 $label', reveal: true);
      await tester.tap(option);
      await tester.pump();
    }
    final freeForm = find.descendant(of: card, matching: find.byType(TextFormField));
    await _expectReachable(tester, freeForm, tag, '自由输入', reveal: true);
    await tester.enterText(freeForm, '周五晚间发布');
    await tester.pump();

    expect(tester.widget<FilledButton>(submitFinder).onPressed, isNotNull, reason: '$tag：全部问题回答后提交按钮应可用');
    await _expectReachable(tester, submitFinder, tag, '提交按钮', reveal: true);
    await tester.tap(submitFinder);
    await _pumpSettle(tester);
    expect(chat.controller.error, isNull, reason: '$tag：提交回答不应报错');
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：提交后不应出现布局异常');

    chat.events.changed(
      patch: {'busy': false, 'prompts': const <Object?>[]},
      messages: [
        userMessage('u1', '帮我发布'),
        assistantMessage('a1', text: '已收到发布参数'),
      ],
    );
    await _pumpSettle(tester);
    expect(find.byType(HermesPromptCard), findsNothing, reason: '$tag：服务端移除后提问卡应消失');
    expect(find.textContaining('已收到发布参数', findRichText: true), findsOneWidget, reason: '$tag：后续回答应显示');
  });

  testWidgets('交互：图片附件可挑选、移除、上传并随消息发送显示', (tester) async {
    const tag = '[交互 图片附件] 360x640 1.2x';
    SharedPreferences.setMockInitialValues({});
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.2;
    final tempRoot = Directory.systemTemp.createTempSync('hermes_bottom_matrix_');
    addTearDown(() {
      if (tempRoot.existsSync()) tempRoot.deleteSync(recursive: true);
    });
    const channel = MethodChannel('hermes/app');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    var pickCalls = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'getStorageDir') return tempRoot.path;
      if (call.method == 'pickImages') {
        pickCalls++;
        return <Object?>[
          {'name': 'screen.png', 'bytes': _tinyPng},
          {'name': 'photo.png', 'bytes': _tinyPng},
        ];
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(360, 640));
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：初始渲染不应异常');

    await _expectReachable(tester, find.byTooltip('上传图片'), tag, '上传图片');
    await tester.tap(find.byTooltip('上传图片'));
    await _pumpSettle(tester);
    expect(pickCalls, 1, reason: '$tag：应通过原生通道挑选一次图片');
    expect(chat.controller.pendingImages.map((image) => image.name).toList(), [
      'screen.png',
      'photo.png',
    ], reason: '$tag：应加入两张待发送图片');
    expect(find.text('待发送图片 · 2/4'), findsOneWidget, reason: '$tag：待发送图片计数应更新');
    expect(find.descendant(of: find.byTooltip('screen.png'), matching: find.byType(Image)), findsOneWidget);
    expect(find.descendant(of: find.byTooltip('photo.png'), matching: find.byType(Image)), findsOneWidget);

    final removeFirst = find.descendant(of: find.byTooltip('screen.png'), matching: find.byTooltip('移除图片'));
    await _expectReachable(tester, removeFirst, tag, '移除第一张图片');
    await tester.tap(removeFirst);
    await _pumpSettle(tester);
    expect(chat.controller.pendingImages.map((image) => image.name).toList(), ['photo.png'], reason: '$tag：移除后应剩下一张图片');
    expect(find.text('待发送图片 · 1/4'), findsOneWidget, reason: '$tag：移除后计数应更新');

    await _enterDraft(tester, '请查看这张图片', tag);
    await tester.pump();
    chat.runtime.onRequest = (method, params) async {
      if (method == 'image.attach_bytes') {
        return <Object?, Object?>{'attached': true, 'path': '/images/${params['filename']}', 'mime': 'image/png'};
      }
      if (method == 'prompt.submit') {
        return <Object?, Object?>{'status': 'started'};
      }
      return defaultRequest(method);
    };
    await _expectReachable(tester, find.byIcon(Icons.arrow_upward_rounded), tag, '发送图片消息');
    await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
    await _pumpSettle(tester);
    final attachCalls = chat.runtime.requests.where((request) => request.method == 'image.attach_bytes').toList();
    expect(attachCalls, hasLength(1), reason: '$tag：发送前应调用一次图片上传');
    final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
    expect(submits, hasLength(1), reason: '$tag：应提交一次消息');
    final attachments = submits.single.params['attachments'] as List?;
    expect(attachments, hasLength(1), reason: '$tag：消息应携带图片附件');
    expect((attachments!.single as Map)['path'], '/images/photo.png', reason: '$tag：附件路径应来自上传结果');
    expect(chat.controller.pendingImages, isEmpty, reason: '$tag：发送成功后待发送图片应清空');

    chat.events.changed(
      patch: {
        'busy': false,
        'model': 'm0',
        'provider': 'auto',
        'execution_generation': 1,
        'prompts': const <Object?>[],
        'queue': const <Object?>[],
      },
      messages: [
        {
          'id': 'u-img',
          'role': 'user',
          'parts': [
            {'type': 'text', 'text': '请查看这张图片'},
          ],
          'attachmentRefs': [_pixelDataUri],
        },
        assistantMessage('a-img', text: '图片已收到'),
      ],
    );
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：发送后渲染不应异常');
    expect(find.byKey(const ValueKey('user-message-image-single')), findsOneWidget, reason: '$tag：用户消息应显示图片附件');
    expect(find.textContaining('图片已收到', findRichText: true), findsOneWidget, reason: '$tag：后续助手回复应显示');
  });

  testWidgets('交互：排队条可取消指定排队消息并随快照更新', (tester) async {
    const tag = '[交互 排队] 360x640 1.3x';
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.3;
    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(360, 640));
    await _pumpSettle(tester);

    chat.events.changed(
      patch: {
        'busy': true,
        'model': 'm0',
        'provider': 'auto',
        'execution_generation': 1,
        'prompts': const <Object?>[],
        'queue': _queueItems(),
      },
      messages: [
        userMessage('u1', '正在运行的消息'),
        assistantMessage('a1', reasoning: '运行中'),
      ],
    );
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：初始渲染不应异常');
    expect(find.text('排队中 · 2 条'), findsOneWidget, reason: '$tag：应显示两条排队消息');

    final firstChip = find.byKey(const ValueKey('queued-prompt-adm-1'));
    final firstCancel = find.descendant(of: firstChip, matching: find.byTooltip('取消排队'));
    await _expectReachable(tester, firstCancel, tag, '第一条排队消息取消按钮', reveal: true);
    await tester.tap(firstCancel);
    await _pumpSettle(tester);
    final cancels = chat.runtime.requests.where((request) => request.method == 'prompt.cancel').toList();
    expect(cancels, hasLength(1), reason: '$tag：应调用一次 prompt.cancel');
    expect(cancels.single.params, {'session_id': 's1', 'admission_id': 'adm-1'}, reason: '$tag：取消参数应匹配第一条排队消息');

    chat.events.changed(
      patch: {
        'busy': true,
        'queue': [
          {'id': 'adm-2', 'text': '排队的补充说明二', 'displayText': '排队显示文本二', 'serverStatus': 'queued'},
        ],
      },
      messages: [
        userMessage('u1', '正在运行的消息'),
        assistantMessage('a1', reasoning: '运行中'),
      ],
    );
    await _pumpSettle(tester);
    expect(find.text('排队中 · 1 条'), findsOneWidget, reason: '$tag：排队计数应更新为一条');
    expect(find.text('排队的补充说明一'), findsNothing, reason: '$tag：已取消的排队消息应消失');
    expect(find.text('排队显示文本二'), findsOneWidget, reason: '$tag：剩余排队消息应保留');
    expect(chat.controller.error, isNull, reason: '$tag：取消排队不应报错');
  });

  testWidgets('交互：发送失败显示错误条，重试成功后错误条消失', (tester) async {
    const tag = '[交互 错误条] 360x640 1.3x 3行草稿';
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.3;
    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(360, 640));
    await _pumpSettle(tester);

    var failSubmit = true;
    chat.runtime.onRequest = (method, params) async {
      if (method == 'prompt.submit') {
        if (failSubmit) {
          throw const HermesRuntimeException('PROMPT_FAILED', '网关正在重启，请稍后重试');
        }
        return <Object?, Object?>{'status': 'started'};
      }
      return defaultRequest(method);
    };

    const failedDraft = '第一行错误重试\n第二行错误重试\n第三行错误重试';
    await _enterDraft(tester, failedDraft, tag);
    await _pumpSettle(tester);
    await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：失败提示渲染不应异常');
    expect(chat.controller.error, contains('网关正在重启'), reason: '$tag：发送失败应记录错误');
    await _expectVisibleContent(tester, find.textContaining('网关正在重启'), tag, '错误条文本');
    expect(tester.widget<TextField>(_composerField()).controller!.text, isEmpty, reason: '$tag：失败后输入框已清空');
    await _expectReachable(tester, _composerField(), tag, '错误条下方聊天输入框');
    expect(composerShellIssues(tester, tag), isEmpty, reason: '$tag：错误条出现后输入条应仍在可见区域');

    failSubmit = false;
    await _enterDraft(tester, '重试成功消息', tag);
    await tester.pump();
    await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
    await _pumpSettle(tester);
    expect(chat.controller.error, isNull, reason: '$tag：重试成功后错误应清除');
    expect(find.textContaining('网关正在重启'), findsNothing, reason: '$tag：错误条应消失');
    final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
    expect(submits, hasLength(2), reason: '$tag：应尝试提交两次');
    expect(submits.last.params['text'], '重试成功消息', reason: '$tag：重试发送文本应正确');
  });

  testWidgets('交互：审批拒绝对话框输入原因并确认关闭', (tester) async {
    const tag = '[交互 拒绝审批] 430x720 1.0x';
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.0;
    final chat = await mountChat(tester, seed: (controller) => controller.ensureSession());
    setLogicalSize(tester, const Size(430, 720));
    await _pumpSettle(tester);

    chat.events.changed(
      patch: {
        'busy': true,
        'model': 'm0',
        'provider': 'auto',
        'execution_generation': 1,
        'prompts': [_approvalCommand('p1')],
      },
      messages: [
        userMessage('u1', '请执行命令'),
        assistantMessage('a1', reasoning: '等待审批'),
      ],
    );
    await _pumpSettle(tester);
    expect(drainFlutterExceptions(tester), isEmpty, reason: '$tag：初始渲染不应异常');

    final card = find.byKey(const ValueKey('prompt-p1'));
    final deny = find.descendant(of: card, matching: find.text('拒绝'));
    await _expectReachable(tester, deny, tag, '拒绝按钮', reveal: true);
    await tester.tap(deny);
    await _pumpSettle(tester);
    expect(find.text('拒绝授权'), findsOneWidget, reason: '$tag：应打开拒绝原因对话框');
    final dialog = find.byType(AlertDialog);
    final reasonField = find.descendant(of: dialog, matching: find.byType(TextField));
    await tester.enterText(reasonField, '不接受该命令');
    await tester.pump();
    final confirm = find.descendant(of: dialog, matching: find.text('确认拒绝'));
    await _expectReachable(tester, confirm, tag, '确认拒绝按钮');
    await tester.tap(confirm);
    await _pumpSettle(tester);
    final errors = drainFlutterExceptions(tester);
    expect(errors, isEmpty, reason: '$tag：关闭拒绝对话框后不应出现异常：${errors.join(' | ')}');
    expect(find.text('拒绝授权'), findsNothing, reason: '$tag：对话框应关闭');
    expect(chat.controller.error, isNull, reason: '$tag：拒绝回复不应设置错误条');
  });
}
