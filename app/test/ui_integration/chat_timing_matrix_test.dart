import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_process_summary.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';
import '../support/ui/chat_morph_probe.dart';

// 时序变形矩阵：在真实的 HermesChatPage 上按固定种子生成可重放的穿插时刻表，
// 把菜单开关/系统返回、键盘与焦点变化、尺寸变化、流式事件放进尚未结束的动画窗口里，
// 再与每个事件都等待动画结束的稳定时序比较终态。
//
// 官方依据：
// - WidgetTester.pump 推进的是测试绑定的 FakeAsync 时钟而不是真实时间；下一帧只需显式
//   pump 固定时长。真实聊天页的吉祥物会持续绘制，不能用 pumpAndSettle 等待静止，否则
//   会一直等到超时。见：
//   https://api.flutter.dev/flutter/flutter_test/WidgetTester/pump.html
//   https://api.flutter.dev/flutter/flutter_test/WidgetTester/pumpAndSettle.html
// - TestFlutterView.physicalSize / viewInsets / devicePixelRatio 是测试专用的窗口指标，
//   可以直接模拟旋转/分屏尺寸变化和软键盘弹出/收起，并通过 resetViewInsets 清理。
//   见：https://api.flutter.dev/flutter/flutter_test/TestFlutterView-class.html
// - WidgetsBinding.handlePopRoute 模拟系统返回键。见：
//   https://api.flutter.dev/flutter/widgets/WidgetsBinding/handlePopRoute.html
// - showModalBottomSheet 的 ModalBottomSheetRoute 默认入场 250ms、退场 200ms
//   （Flutter 3.47.7 packages/flutter/lib/src/material/bottom_sheet.dart 中的
//   _kBottomSheetEnterDuration / _kBottomSheetExitDuration）。见：
//   https://api.flutter.dev/flutter/material/showModalBottomSheet.html

const Size _finalSize = Size(390, 844);
const String _prompt = '请验证时序交错';
const String _draft = '时序草稿第一行\n时序草稿第二行\n时序草稿第三行';
const String _finalAnswer = '最终回答：时序稳定。';

const Set<String> _coreActions = <String>{'历史会话', 'Live 语音', '更多', '上传图片', '语音输入', '输入框', '发送'};

typedef _StreamFrame = ({String reasoning, String? text, bool busy});

const List<_StreamFrame> _streamFrames = <_StreamFrame>[
  (reasoning: '思考一', text: null, busy: true),
  (reasoning: '思考一\n思考二', text: null, busy: true),
  (reasoning: '思考一\n思考二', text: '回答片段', busy: true),
  (reasoning: '思考一\n思考二', text: '回答片段继续', busy: true),
  (reasoning: '思考一\n思考二', text: '回答片段继续，准备收尾', busy: true),
  (reasoning: '思考一\n思考二', text: _finalAnswer, busy: false),
];

sealed class _TimingEvent {
  const _TimingEvent();
}

class _TapMore extends _TimingEvent {
  const _TapMore();
}

class _CloseMenu extends _TimingEvent {
  const _CloseMenu({required this.viaBarrier});

  final bool viaBarrier;
}

class _KeyboardEvent extends _TimingEvent {
  const _KeyboardEvent(this.inset);

  final double inset;
}

class _ResizeEvent extends _TimingEvent {
  const _ResizeEvent(this.size);

  final Size size;
}

class _StreamEvent extends _TimingEvent {
  const _StreamEvent(this.frameIndex);

  final int frameIndex;
}

class _FocusEvent extends _TimingEvent {
  const _FocusEvent(this.focused, {this.verify = false});

  final bool focused;
  final bool verify;
}

class _ScheduledEvent {
  const _ScheduledEvent(this.atMs, this.event);

  final int atMs;
  final _TimingEvent event;
}

class _Burst {
  const _Burst(this.label, this.events, {this.opensMenu = false});

  final String label;
  final List<_ScheduledEvent> events;
  final bool opensMenu;

  String describe() {
    return '$label{${events.map((event) => '${event.atMs}ms:${_eventName(event.event)}').join(', ')}}';
  }
}

class _Scenario {
  _Scenario(this.seed) : bursts = _buildBursts(seed);

  final int seed;
  final List<_Burst> bursts;

  String describe() => 'seed=$seed ${bursts.map((burst) => burst.describe()).join(' | ')}';
}

String _eventName(_TimingEvent event) {
  return switch (event) {
    _TapMore() => '打开菜单',
    _CloseMenu(viaBarrier: true) => '点击遮罩关闭',
    _CloseMenu(viaBarrier: false) => '系统返回关闭',
    _KeyboardEvent(:final inset) => '键盘=$inset',
    _ResizeEvent(:final size) => '尺寸=${size.width.toInt()}x${size.height.toInt()}',
    _StreamEvent(:final frameIndex) => '流式#$frameIndex',
    _FocusEvent(:final focused) => focused ? '焦点=true' : '焦点=false',
  };
}

List<_Burst> _buildBursts(int seed) {
  final random = math.Random(seed);
  const sizes = <Size>[Size(320, 568), Size(360, 640), Size(430, 640), Size(480, 640)];
  const insets = <double>[200, 240, 260];
  final midA = sizes[seed % sizes.length];
  final midB = sizes[(seed + 1) % sizes.length];
  final midC = sizes[(seed + 2) % sizes.length];
  final insetA = insets[seed % insets.length];
  final insetB = insets[(seed + 1) % insets.length];
  final insetC = insets[(seed + 2) % insets.length];

  // 固定种子只决定 16/32ms 的帧间隔与中间尺寸/键盘值，所有时刻都会落在
  // 250ms 入场或 200ms 退场动画尚未结束的窗口内。
  int gapMs() => (1 + random.nextInt(2)) * 16;

  List<_ScheduledEvent> schedule(int startMs, List<_TimingEvent> events) {
    final scheduled = <_ScheduledEvent>[];
    var at = startMs;
    for (final event in events) {
      at += gapMs();
      scheduled.add(_ScheduledEvent(at, event));
    }
    return scheduled;
  }

  final menuBackEnter = <_ScheduledEvent>[
    const _ScheduledEvent(0, _TapMore()),
    ...schedule(0, <_TimingEvent>[
      const _StreamEvent(0),
      _KeyboardEvent(insetA),
      _ResizeEvent(midA),
      const _StreamEvent(1),
      const _CloseMenu(viaBarrier: false),
    ]),
  ];
  final menuBackAt = menuBackEnter.last.atMs;
  final menuBack = _Burst('菜单返回', <_ScheduledEvent>[
    ...menuBackEnter,
    ...schedule(menuBackAt, <_TimingEvent>[
      const _KeyboardEvent(0),
      const _ResizeEvent(_finalSize),
      const _StreamEvent(2),
      const _FocusEvent(false),
    ]),
  ], opensMenu: true);

  final focusBurst = _Burst('焦点键盘', <_ScheduledEvent>[
    const _ScheduledEvent(0, _FocusEvent(true, verify: true)),
    ...schedule(0, <_TimingEvent>[
      _KeyboardEvent(insetB),
      const _StreamEvent(3),
      _ResizeEvent(midB),
      const _KeyboardEvent(0),
      const _ResizeEvent(_finalSize),
      const _FocusEvent(false, verify: true),
    ]),
  ]);

  final menuBarrierEnter = <_ScheduledEvent>[
    const _ScheduledEvent(0, _TapMore()),
    ...schedule(0, <_TimingEvent>[
      const _StreamEvent(4),
      _ResizeEvent(midC),
      _KeyboardEvent(insetC),
      const _CloseMenu(viaBarrier: true),
    ]),
  ];
  final menuBarrierAt = menuBarrierEnter.last.atMs;
  final menuBarrier = _Burst('遮罩关闭', <_ScheduledEvent>[
    ...menuBarrierEnter,
    ...schedule(menuBarrierAt, <_TimingEvent>[
      const _KeyboardEvent(0),
      const _ResizeEvent(_finalSize),
      const _FocusEvent(false),
      const _StreamEvent(5),
    ]),
  ], opensMenu: true);

  return <_Burst>[menuBack, focusBurst, menuBarrier];
}

class _ScenarioOutcome {
  const _ScenarioOutcome({required this.state, required this.issues, required this.submittedDraft});

  final Map<String, Object?> state;
  final List<String> issues;
  final String? submittedDraft;
}

List<String> _checkField(WidgetTester tester, String? expectedDraft) {
  final fields = find.byType(TextField);
  if (fields.evaluate().length != 1) {
    return <String>['输入框数量异常：${fields.evaluate().length}'];
  }
  if (expectedDraft != null) {
    final text = tester.widget<TextField>(fields).controller?.text;
    if (text != expectedDraft) return <String>['草稿被改为「$text」'];
  }
  return const <String>[];
}

/// 以 16ms 为步长逐帧推进，真实渲染动画中间帧并排空每一帧的 Flutter 异常。
Future<List<String>> _pumpFor(
  WidgetTester tester,
  Duration duration, {
  required String label,
  String? expectedDraft,
  void Function(int elapsedMs)? onFrame,
}) async {
  final issues = <String>[];
  final seen = <String>{};
  var elapsedMs = 0;

  void add(String message) {
    if (seen.add(message)) issues.add('$label：$message');
  }

  void collect() {
    for (final error in drainFlutterExceptions(tester)) {
      add('+${elapsedMs}ms 异常 $error');
    }
    for (final issue in _checkField(tester, expectedDraft)) {
      add('+${elapsedMs}ms $issue');
    }
    onFrame?.call(elapsedMs);
  }

  var remaining = duration.inMilliseconds;
  if (remaining == 0) {
    await tester.pump();
    collect();
    return issues;
  }
  while (remaining > 0) {
    final step = math.min(16, remaining);
    await tester.pump(Duration(milliseconds: step));
    remaining -= step;
    elapsedMs += step;
    collect();
  }
  return issues;
}

/// 稳定时序：只在几个关键节点 pump，让动画完整走完后再执行下一个事件。
/// 这不是被测的逐帧路径，而是用来提供“同逻辑事件、稳定时序”的对照终态。
Future<List<String>> _settleStable(WidgetTester tester, String label, String draft) async {
  final issues = <String>[];
  final seen = <String>{};

  void add(String message) {
    if (seen.add(message)) issues.add('$label：$message');
  }

  for (final step in const <int>[0, 20, 40, 600]) {
    await tester.pump(Duration(milliseconds: step));
    for (final error in drainFlutterExceptions(tester)) {
      add('+${step}ms 异常 $error');
    }
    for (final issue in _checkField(tester, draft)) {
      add('+${step}ms $issue');
    }
  }
  return issues;
}

Future<void> _tapTarget(WidgetTester tester, Finder finder, String label, List<String> issues) async {
  final count = finder.evaluate().length;
  if (count != 1) {
    issues.add('$label：目标数量 $count');
    return;
  }
  if (finder.hitTestable().evaluate().length != 1) {
    issues.add('$label：目标不可命中');
    return;
  }
  try {
    await tester.tap(finder);
  } on Object catch (error) {
    issues.add('$label：点击抛错 $error');
  }
}

void _emitStreamFrame(ChatHarness chat, int index) {
  final frame = _streamFrames[index];
  chat.events.changed(
    patch: <String, Object?>{'busy': frame.busy, 'model': 'm0', 'provider': 'auto', 'executionGeneration': 1},
    messages: <Object?>[
      userMessage('u1', _prompt),
      assistantMessage('a1', reasoning: frame.reasoning, text: frame.text),
    ],
  );
}

Future<List<String>> _applyEvent(
  WidgetTester tester,
  ChatHarness chat,
  _TimingEvent event,
  String label,
  String draft,
) async {
  final issues = <String>[];
  if (event is _TapMore) {
    await _tapTarget(tester, find.byTooltip('更多'), '$label 点击更多', issues);
  } else if (event is _CloseMenu) {
    if (event.viaBarrier) {
      try {
        // 菜单遮罩铺满全屏，左上角 12,12 只可能命中遮罩而不是菜单项。
        await tester.tapAt(const Offset(12, 12));
      } on Object catch (error) {
        issues.add('$label 点击遮罩抛错 $error');
      }
    } else {
      try {
        await tester.binding.handlePopRoute();
      } on Object catch (error) {
        issues.add('$label 系统返回抛错 $error');
      }
    }
  } else if (event is _KeyboardEvent) {
    if (event.inset == 0) {
      tester.view.resetViewInsets();
    } else {
      setKeyboardInset(tester, event.inset);
    }
  } else if (event is _ResizeEvent) {
    setLogicalSize(tester, event.size);
  } else if (event is _StreamEvent) {
    _emitStreamFrame(chat, event.frameIndex);
  } else if (event is _FocusEvent) {
    final fields = find.byType(TextField);
    if (fields.evaluate().length != 1) {
      issues.add('$label：输入框数量异常 ${fields.evaluate().length}');
    } else {
      final node = tester.widget<TextField>(fields).focusNode!;
      if (event.focused) {
        node.requestFocus();
      } else {
        node.unfocus();
      }
      if (event.verify) {
        await tester.pump();
        for (final error in drainFlutterExceptions(tester)) {
          issues.add('$label 焦点变化帧异常 $error');
        }
        if (node.hasFocus != event.focused) {
          issues.add('$label：焦点应为 ${event.focused}，实际 ${node.hasFocus}');
        }
        for (final issue in _checkField(tester, draft)) {
          issues.add('$label 焦点变化后$issue');
        }
      }
    }
  }
  return issues;
}

Future<List<String>> _runTimedBurst(WidgetTester tester, ChatHarness chat, _Burst burst, int seed, String draft) async {
  final issues = <String>[];
  final seen = <String>{};

  void add(String message) {
    if (seen.add(message)) issues.add(message);
  }

  var elapsedMs = 0;
  var closeSeen = false;
  var sawEnterMid = false;
  var sawExitMid = false;
  ModalRoute<dynamic>? sheetRoute;

  void probeExit(int frameMs) {
    if (!closeSeen || sheetRoute == null) return;
    if (find.byType(BottomSheet).evaluate().isEmpty) return;
    final animation = sheetRoute.animation;
    if (animation != null &&
        animation.status == AnimationStatus.reverse &&
        animation.value > 0 &&
        animation.value < 1) {
      sawExitMid = true;
    }
  }

  for (final scheduled in burst.events) {
    final deltaMs = scheduled.atMs - elapsedMs;
    if (deltaMs < 0) {
      add('种子 $seed ${burst.label}：时刻表非单调 ${scheduled.atMs} < $elapsedMs');
    }
    if (deltaMs > 0) {
      final frameIssues = await _pumpFor(
        tester,
        Duration(milliseconds: deltaMs),
        label: '种子 $seed ${burst.label} @${scheduled.atMs}ms 前',
        expectedDraft: draft,
        onFrame: probeExit,
      );
      for (final issue in frameIssues) {
        add(issue);
      }
      elapsedMs = scheduled.atMs;
    }
    final eventLabel = '种子 $seed ${burst.label} @${scheduled.atMs}ms';
    if (scheduled.event is _CloseMenu) {
      final sheet = find.byType(BottomSheet);
      if (sheet.evaluate().length != 1) {
        add('$eventLabel：关闭前 BottomSheet 数量 ${sheet.evaluate().length}');
      } else {
        sheetRoute = ModalRoute.of(tester.element(sheet));
        final animation = sheetRoute?.animation;
        final value = animation?.value;
        if (sheetRoute == null || animation == null || value == null || value <= 0 || value >= 1) {
          add('$eventLabel：关闭时入场动画应未完成，实际 value=$value status=${animation?.status}');
        } else {
          sawEnterMid = true;
        }
      }
    }
    for (final issue in await _applyEvent(tester, chat, scheduled.event, eventLabel, draft)) {
      add(issue);
    }
    if (scheduled.event is _CloseMenu) closeSeen = true;
  }

  final tailIssues = await _pumpFor(
    tester,
    const Duration(milliseconds: 512),
    label: '种子 $seed ${burst.label} 尾帧',
    expectedDraft: draft,
    onFrame: probeExit,
  );
  for (final issue in tailIssues) {
    add(issue);
  }

  if (burst.opensMenu) {
    if (!sawEnterMid) add('种子 $seed ${burst.label}：未在入场动画未结束时关闭菜单');
    if (!sawExitMid) add('种子 $seed ${burst.label}：未在退场动画未结束时渲染中间帧');
    if (find.byType(BottomSheet).evaluate().isNotEmpty) {
      add('种子 $seed ${burst.label}：尾帧结算后仍残留 BottomSheet');
    }
    if (find.byType(AnimatedModalBarrier).evaluate().isNotEmpty) {
      add('种子 $seed ${burst.label}：尾帧结算后仍残留 AnimatedModalBarrier');
    }
  }
  return issues;
}

Future<List<String>> _runStableBurst(
  WidgetTester tester,
  ChatHarness chat,
  _Burst burst,
  int seed,
  String draft,
) async {
  final issues = <String>[];
  final seen = <String>{};

  void add(String message) {
    if (seen.add(message)) issues.add(message);
  }

  for (final scheduled in burst.events) {
    final eventLabel = '种子 $seed ${burst.label} @${scheduled.atMs}ms 稳定';
    if (scheduled.event is _CloseMenu) {
      final sheet = find.byType(BottomSheet);
      if (sheet.evaluate().length != 1) {
        add('$eventLabel：关闭前 BottomSheet 数量 ${sheet.evaluate().length}');
      } else {
        final route = ModalRoute.of(tester.element(sheet));
        final value = route?.animation?.value;
        if (route == null || value != 1.0) {
          add('$eventLabel：关闭前入场动画应已完成，实际 value=$value status=${route?.animation?.status}');
        }
      }
    }
    for (final issue in await _applyEvent(tester, chat, scheduled.event, eventLabel, draft)) {
      add(issue);
    }
    for (final issue in await _settleStable(tester, eventLabel, draft)) {
      add(issue);
    }
  }
  return issues;
}

({List<String> actions, List<String> issues}) _auditFinal(WidgetTester tester, String step) {
  final issues = <String>[];
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  final area = Rect.fromLTWH(0, 0, size.width, size.height - keyboard);
  final field = find.byType(TextField);
  final labels = tester
      .widgetList<Tooltip>(find.byType(Tooltip))
      .map((widget) => widget.message)
      .whereType<String>()
      .toSet();
  final targets = <String, Finder>{
    for (final label in labels) label: find.byTooltip(label),
    '输入框': field,
    if (find.byIcon(Icons.arrow_upward_rounded).evaluate().isNotEmpty) '发送': find.byIcon(Icons.arrow_upward_rounded),
  };
  final actions = <String>[];
  for (final entry in targets.entries) {
    final name = entry.key;
    final target = entry.value;
    final reason = '$step：$name，可用区域 $area';
    final count = target.evaluate().length;
    if (count == 0) {
      issues.add('$reason 缺失');
      continue;
    }
    if (count > 1) {
      issues.add('$reason 数量为 $count');
      continue;
    }
    actions.add(name);
    final rect = tester.getRect(target);
    if (rect.isEmpty || area.intersect(rect) != rect) {
      issues.add('$reason，控件 $rect 超出可用区域');
    }
    if (target.hitTestable().evaluate().length != 1) {
      issues.add('$reason，控件 $rect 中心无法命中');
    }
  }
  issues.addAll(composerShellIssues(tester, step));
  if (find.byType(BottomSheet).evaluate().isNotEmpty) {
    issues.add('$step：终态仍有残留 BottomSheet');
  }
  if (find.byType(AnimatedModalBarrier).evaluate().isNotEmpty) {
    issues.add('$step：终态仍有残留 AnimatedModalBarrier');
  }
  actions.sort();
  return (actions: actions, issues: issues);
}

Map<String, Object?> _captureState(WidgetTester tester, ChatHarness chat, List<String> actions) {
  final fields = find.byType(TextField);
  final field = fields.evaluate().length == 1 ? tester.widget<TextField>(fields) : null;
  final summaryFinder = find.byType(HermesProcessSummary);
  final summary = summaryFinder.evaluate().length == 1 ? tester.widget<HermesProcessSummary>(summaryFinder) : null;
  final thinkingFinder = find.byType(HermesThinkingPanel);
  final thinking = thinkingFinder.evaluate().length == 1 ? tester.widget<HermesThinkingPanel>(thinkingFinder) : null;
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  return <String, Object?>{
    'draft': field?.controller?.text,
    'focus': field?.focusNode?.hasFocus,
    'size': '${size.width.toStringAsFixed(1)}x${size.height.toStringAsFixed(1)}',
    'keyboard': keyboard,
    'actions': actions,
    'messages': <Object?>[
      for (final message in chat.controller.messages)
        <String, Object?>{
          'id': message.id,
          'role': message.role.name,
          'text': message.text,
          'reasoning': message.reasoning,
          'running': message.running,
          'queued': message.queued,
          'failed': message.failed,
          'interrupted': message.interrupted,
        },
    ],
    'summaryLabel': summary?.label,
    'summaryExpanded': summary?.expanded,
    'thinkingText': thinking?.text,
    'thinkingActive': thinking?.active,
    'thinkingExpanded': thinking?.expanded,
    'thinkingBodyCount': thinking == null
        ? 0
        : find.descendant(of: thinkingFinder, matching: find.byType(SelectableText)).evaluate().length,
    'turnRunning': chat.controller.turnRunning,
    'pendingPrompts': chat.controller.pendingPrompts.length,
    'error': chat.controller.error,
  };
}

Future<({List<String> issues, String? submittedDraft})> _clickAudit(
  WidgetTester tester,
  ChatHarness chat,
  String draft,
) async {
  final issues = <String>[];
  final beforeSubmits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').length;

  await _tapTarget(tester, find.byTooltip('更多'), '终态实际点击更多', issues);
  for (final issue in await _pumpFor(
    tester,
    const Duration(milliseconds: 512),
    label: '终态实际点击更多',
    expectedDraft: draft,
  )) {
    issues.add(issue);
  }
  if (find.byType(BottomSheet).evaluate().length != 1) {
    issues.add('终态实际点击更多后 BottomSheet 数量 ${find.byType(BottomSheet).evaluate().length}');
  }
  final canvas = find.text('智能画布');
  if (canvas.hitTestable().evaluate().length != 1) {
    issues.add('终态菜单中的「智能画布」不可命中');
  }
  if (find.byType(BottomSheet).evaluate().isNotEmpty) {
    await tester.binding.handlePopRoute();
    for (final issue in await _pumpFor(
      tester,
      const Duration(milliseconds: 512),
      label: '终态实际关闭菜单',
      expectedDraft: draft,
    )) {
      issues.add(issue);
    }
  }
  if (find.byType(BottomSheet).evaluate().isNotEmpty) {
    issues.add('终态实际关闭菜单后仍残留 BottomSheet');
  }
  if (find.byType(AnimatedModalBarrier).evaluate().isNotEmpty) {
    issues.add('终态实际关闭菜单后仍残留 AnimatedModalBarrier');
  }

  await _tapTarget(tester, find.byIcon(Icons.arrow_upward_rounded), '终态实际点击发送', issues);
  for (final issue in await _pumpFor(tester, const Duration(milliseconds: 240), label: '终态实际发送')) {
    issues.add(issue);
  }
  final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
  final submitted = submits.length > beforeSubmits ? submits.last.params['text'] as String? : null;
  if (submitted != draft) {
    issues.add('终态实际点击发送后提交文本为「$submitted」，预期「$draft」');
  }
  if (find.byType(TextField).evaluate().length == 1 &&
      tester.widget<TextField>(find.byType(TextField)).controller!.text.isNotEmpty) {
    issues.add('终态实际发送后草稿未清空');
  }
  return (issues: issues, submittedDraft: submitted);
}

Future<_ScenarioOutcome> _runScenario(WidgetTester tester, _Scenario scenario, {required bool timed}) async {
  tester.view.resetViewInsets();
  final chat = await mountChat(tester);
  final issues = <String>[];
  final seen = <String>{};

  void add(String message) {
    if (seen.add(message)) issues.add(message);
  }

  for (final issue in await _pumpFor(
    tester,
    const Duration(milliseconds: 160),
    label: '种子 ${scenario.seed} ${timed ? '交错' : '稳定'} 挂载',
  )) {
    add(issue);
  }

  final fieldFinder = find.byType(TextField);
  if (fieldFinder.evaluate().length != 1) {
    add('种子 ${scenario.seed}：初始输入框数量异常 ${fieldFinder.evaluate().length}');
  } else {
    await _tapTarget(tester, fieldFinder, '初始聚焦', issues);
    for (final issue in await _pumpFor(tester, const Duration(milliseconds: 16), label: '初始聚焦')) {
      add(issue);
    }
    await tester.enterText(fieldFinder, _prompt);
    for (final issue in await _pumpFor(tester, const Duration(milliseconds: 16), label: '初始输入')) {
      add(issue);
    }
    await _tapTarget(tester, find.byIcon(Icons.arrow_upward_rounded), '初始发送', issues);
    for (final issue in await _pumpFor(tester, const Duration(milliseconds: 200), label: '初始发送')) {
      add(issue);
    }
  }
  final initialSubmits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
  if (initialSubmits.length != 1 || initialSubmits.single.params['text'] != _prompt) {
    add('种子 ${scenario.seed}：初始发送请求异常 ${initialSubmits.map((r) => r.params['text']).toList()}');
  }

  final readyField = find.byType(TextField);
  if (readyField.evaluate().length == 1) {
    await tester.tap(readyField);
    for (final issue in await _pumpFor(tester, const Duration(milliseconds: 16), label: '草稿聚焦')) {
      add(issue);
    }
    await tester.enterText(readyField, _draft);
    for (final issue in await _pumpFor(tester, const Duration(milliseconds: 16), label: '草稿录入')) {
      add(issue);
    }
    tester.widget<TextField>(readyField).focusNode!.unfocus();
  } else {
    add('种子 ${scenario.seed}：录入草稿前输入框数量异常 ${readyField.evaluate().length}');
  }
  tester.view.resetViewInsets();
  setLogicalSize(tester, _finalSize);
  for (final issue in await _settleStable(tester, '种子 ${scenario.seed} 脚本准备', _draft)) {
    add(issue);
  }
  if (find.byType(BottomSheet).evaluate().isNotEmpty) {
    add('种子 ${scenario.seed}：脚本开始前残留 BottomSheet');
  }
  final baselineBarriers = find.byType(ModalBarrier).evaluate().length;

  for (final burst in scenario.bursts) {
    final burstIssues = timed
        ? await _runTimedBurst(tester, chat, burst, scenario.seed, _draft)
        : await _runStableBurst(tester, chat, burst, scenario.seed, _draft);
    for (final issue in burstIssues) {
      add(issue);
    }
  }

  final step = '种子 ${scenario.seed} ${timed ? '交错' : '稳定'} 终态';
  final audit = _auditFinal(tester, step);
  for (final issue in audit.issues) {
    add(issue);
  }
  for (final core in _coreActions) {
    if (!audit.actions.contains(core)) {
      add('$step：缺少入口 $core，实际 ${audit.actions}');
    }
  }
  final finalAnswer = find.textContaining(_finalAnswer, findRichText: true);
  if (finalAnswer.evaluate().length != 1) {
    add('$step：终态最终回答渲染数量异常 ${finalAnswer.evaluate().length}');
  }
  final finalBarriers = find.byType(ModalBarrier).evaluate().length;
  if (finalBarriers != baselineBarriers) {
    add('$step：ModalBarrier 数量从 $baselineBarriers 变为 $finalBarriers');
  }
  final state = _captureState(tester, chat, audit.actions);
  if (state['draft'] != _draft) {
    add('$step：终态草稿为「${state['draft']}」');
  }

  final click = await _clickAudit(tester, chat, _draft);
  for (final issue in click.issues) {
    add(issue);
  }
  return _ScenarioOutcome(state: state, issues: issues, submittedDraft: click.submittedDraft);
}

Future<void> _unmount(WidgetTester tester) async {
  final issues = <String>[];
  await tester.pumpWidget(const SizedBox.shrink());
  issues.addAll(drainFlutterExceptions(tester));
  await tester.pump(const Duration(milliseconds: 500));
  issues.addAll(drainFlutterExceptions(tester));
  expect(issues, isEmpty, reason: '卸载真实聊天页时出现异常：${issues.join('; ')}');
}

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues(<String, Object>{});
  });

  for (final seed in const <int>[11, 29]) {
    testWidgets('变形：种子 $seed 在动画未结束时穿插菜单返回、键盘焦点、尺寸与流式事件，终态与稳定时序一致', (tester) async {
      final scenario = _Scenario(seed);
      final stable = await _runScenario(tester, scenario, timed: false);
      await _unmount(tester);
      final timed = await _runScenario(tester, scenario, timed: true);
      await _unmount(tester);

      expect(stable.issues, isEmpty, reason: '稳定时序出现异常：\n${stable.issues.join('\n')}\n时刻表：${scenario.describe()}');
      expect(
        timed.issues,
        isEmpty,
        reason: '种子 $seed 交错时序出现真实异常：\n${timed.issues.join('\n')}\n时刻表：${scenario.describe()}',
      );
      expect(stable.submittedDraft, _draft);
      expect(timed.submittedDraft, stable.submittedDraft);
      expect(
        timed.state,
        equals(stable.state),
        reason: '种子 $seed 交错时序与稳定时序终态不一致\n稳定：${stable.state}\n交错：${timed.state}\n时刻表：${scenario.describe()}',
      );
      expect(timed.state['draft'], _draft);
      for (final core in _coreActions) {
        expect(timed.state['actions'], contains(core), reason: '终态缺少入口 $core');
      }
    });
  }
}
