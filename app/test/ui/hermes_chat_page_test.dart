import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/mini_pet_avatar.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/pet/pet_view.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_pet_state.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:hermes_go/ui/hermes/hermes_tool_card.dart';
import 'package:hermes_go/ui/theme/theme.dart';

const _connectedStatus = HermesRuntimeStatus(
  phase: HermesRuntimePhase.running,
  connection: 'connected',
  canonical: true,
  profileId: 'default',
);

Map<String, Object?> _sessionSnapshot() => {
  'session_id': 's1',
  'stored_session_id': 's1',
  'revision': 1,
  'execution_generation': 1,
  'info': {'model': 'm0', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
  'desktopState': {
    'epoch': 'epoch-1',
    'profile': 'default',
    'session_id': 's1',
    'stored_session_id': 's1',
    'version': 1,
    'state': {
      'messages': <Object?>[],
      'busy': false,
      'model': 'm0',
      'provider': 'auto',
      'revision': 1,
      'executionGeneration': 1,
      'title': '',
      'prompts': <Object?>[],
      'queue': <Object?>[],
    },
  },
};

class _FakeRuntime extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  final requests = <({String method, Map<String, Object?> params})>[];
  HermesRuntimeStatus statusValue = _connectedStatus;
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onRequest;

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => statusValue;

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    if (method == 'desktop.request') {
      final rpc = safe['method'] as String? ?? '';
      final raw = safe['params'];
      final inner = raw is Map ? raw.cast<String, Object?>() : const <String, Object?>{};
      requests.add((method: rpc, params: inner));
      final handler = onRequest;
      if (handler != null) return handler(rpc, inner);
      return _defaultRequest(rpc);
    }
    if (method == 'desktop.answer') return true;
    return null;
  }

  void emit(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

Future<Map<Object?, Object?>> _defaultRequest(String method) async {
  return switch (method) {
    'model.options' => {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'},
    'commands.catalog' => {'pairs': <Object?>[], 'categories': <Object?>[]},
    'config.get' => {'value': 'smart'},
    'approval.pending' => {'approvals': <Object?>[]},
    'session.list' => {'sessions': <Object?>[], 'scope': 'stored', 'next_cursor': null},
    'session.most_recent' => {'session_id': null},
    'session.create' => _sessionSnapshot(),
    'prompt.submit' => {'status': 'started'},
    'session.interrupt' => {'status': 'resolved'},
    _ => <Object?, Object?>{},
  };
}

class _TestController extends HermesChatController {
  _TestController({required super.client});

  @override
  bool hasActiveSubagents = false;

  bool? stopRequestedOverride;
  HermesPendingPrompt? pendingPromptOverride;

  @override
  bool get stopRequested => stopRequestedOverride ?? super.stopRequested;

  @override
  HermesPendingPrompt? get pendingPrompt => pendingPromptOverride ?? super.pendingPrompt;

  void emit() => notifyListeners();
}

class _ChatHarness {
  _ChatHarness(this.runtime, this.controller, this.live, this.events);

  final _FakeRuntime runtime;
  final _TestController controller;
  final LiveBinding live;
  final _DesktopEvents events;
}

class _DesktopEvents {
  _DesktopEvents(this.runtime);
  final _FakeRuntime runtime;
  int version = 1;

  void changed({Map<String, Object?> patch = const {}, List<Object?>? messages, int messageStart = 0}) {
    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 's1',
        'stored_session_id': 's1',
        'baseVersion': version,
        'version': version + 1,
        'patch': patch,
        'messageStart': ?(messages == null ? null : messageStart),
        'messageTail': ?messages,
      },
    });
    version++;
  }
}

Map<Object?, Object?> _userMessage(String id, String text) => {
  'id': id,
  'role': 'user',
  'parts': [
    {'type': 'text', 'text': text},
  ],
};

Map<Object?, Object?> _assistantMessage(
  String id, {
  String? text,
  String? reasoning,
  String? error,
  bool interrupted = false,
}) => {
  'id': id,
  'role': 'assistant',
  'error': ?error,
  if (interrupted) 'interrupted': true,
  'parts': [
    if (reasoning != null) {'type': 'reasoning', 'text': reasoning},
    if (text != null) {'type': 'text', 'text': text},
  ],
};

Future<_ChatHarness> _mountChat(WidgetTester tester, {Future<void> Function(_TestController controller)? seed}) async {
  tester.view.physicalSize = const Size(1170, 2532);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);

  final runtime = _FakeRuntime();
  final controller = _TestController(client: runtime);
  final live = LiveBinding(controller, client: runtime);
  final events = _DesktopEvents(runtime);
  addTearDown(() async {
    live.dispose();
    controller.dispose();
    await runtime.close();
  });
  await controller.initialize();
  await seed?.call(controller);
  await tester.pumpWidget(
    ProviderScope(
      child: MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: HermesChatPage(live: live),
      ),
    ),
  );
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
  return _ChatHarness(runtime, controller, live, events);
}

Future<void> _pumpFrames(WidgetTester tester, double seconds) async {
  final frames = (seconds * 60).round();
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 16));
  }
}

Future<void> _settleTurn(WidgetTester tester, {int milliseconds = 2500}) async {
  await tester.pump(Duration(milliseconds: milliseconds));
  await tester.pump(const Duration(milliseconds: 40));
}

void main() {
  test('model provider logos resolve from provider or model identifiers', () {
    expect(hermesModelProviderLogoAsset(provider: 'deepseek'), 'assets/model_logos/deepseek.svg');
    expect(hermesModelProviderLogoAsset(provider: 'openai-api'), 'assets/model_logos/openai.svg');
    expect(hermesModelProviderLogoAsset(model: 'anthropic/claude-sonnet-4'), 'assets/model_logos/anthropic.svg');
    expect(hermesModelProviderLogoAsset(provider: 'zhipuai', model: 'glm-4.5'), 'assets/model_logos/zai.png');
    expect(hermesModelProviderLogoAsset(provider: 'moonshot', model: 'kimi-k2'), 'assets/model_logos/kimi.png');
    expect(hermesModelProviderLogoAsset(provider: 'google', model: 'gemini-2.5-pro'), 'assets/model_logos/gemini.png');
    expect(
      hermesModelProviderLogoAsset(provider: 'auto', model: 'glm-5.3-flash', providerLabel: 'Z.ai 智谱'),
      'assets/model_logos/zai.png',
    );
    expect(
      hermesModelProviderLogoAsset(provider: 'auto', model: 'gemini-4-argon', providerLabel: 'Google'),
      'assets/model_logos/gemini.png',
    );
    expect(hermesModelProviderLogoAsset(provider: 'auto', model: 'gpt-5'), 'assets/model_logos/openai.svg');
    expect(hermesModelProviderLogoAsset(provider: 'auto', model: 'o3'), 'assets/model_logos/openai.svg');
    expect(hermesModelProviderLogoAsset(provider: 'auto', model: 'qwen3.7-plus'), 'assets/model_logos/qwen.png');
    expect(hermesModelProviderLogoAsset(provider: 'custom'), isNull);
  });

  test('chatPetState maps states, tool seeds, subagent priority and celebration rules', () async {
    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    final user = HermesChatMessage(id: 1, role: HermesChatRole.user, text: '问题');
    final assistant = HermesChatMessage(id: 2, role: HermesChatRole.assistant, reasoning: '推导');
    controller.messages.addAll([user, assistant]);
    controller.turnRunning = true;

    var state = chatPetState(controller, editing: true);
    expect(state.mood, PetMood.thinking);
    expect(state.preview, isFalse, reason: '运行中打字不覆盖当前状态');

    assistant.text = '流式正文';
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.speaking);

    final tool1 = HermesChatMessage(
      id: 3,
      role: HermesChatRole.tool,
      toolName: 'terminal',
      toolId: 'call-1',
      running: true,
    );
    controller.messages.add(tool1);
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.tool);
    expect(state.toolName, 'terminal');
    final firstSeed = state.toolSeed;
    expect(firstSeed, isNot(0));

    final tool2 = HermesChatMessage(
      id: 4,
      role: HermesChatRole.tool,
      toolName: 'terminal',
      toolId: 'call-2',
      running: true,
    );
    controller.messages.add(tool2);
    final secondState = chatPetState(controller, editing: false);
    expect(secondState.toolName, 'terminal');
    expect(secondState.toolSeed, isNot(firstSeed), reason: '同名工具的不同调用需要不同 seed');
    tool2.detail = '进度更新';
    expect(chatPetState(controller, editing: false).toolSeed, secondState.toolSeed, reason: '同一调用进度更新不换 seed');
    tool2.running = false;
    expect(chatPetState(controller, editing: false).toolSeed, firstSeed);

    controller.pendingPromptOverride = const HermesPendingPrompt(kind: HermesPromptKind.approval, promptId: 'p1');
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.curious);
    controller.pendingPromptOverride = null;

    controller.hasActiveSubagents = true;
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.agents, reason: '真实活跃子代理优先于工具');

    // 成功完成：从活跃状态回到 idle 时庆祝一次。
    controller.hasActiveSubagents = false;
    controller.turnRunning = false;
    controller.messages
      ..clear()
      ..addAll([user, HermesChatMessage(id: 5, role: HermesChatRole.assistant, text: '答案')]);
    final active = chatPetState(controller, editing: false);
    final beforeFinish = (
      session: active.session,
      afterUser: active.afterUser,
      preview: active.preview,
      mood: PetMood.speaking,
      toolName: null,
      toolSeed: 0,
      celebrate: false,
    );
    state = chatPetState(controller, editing: false, previous: beforeFinish);
    expect(state.mood, PetMood.idle);
    expect(state.celebrate, isTrue);

    // 停止请求、中断与失败都不庆祝；失败直接显示 alert。
    controller.stopRequestedOverride = true;
    expect(chatPetState(controller, editing: false, previous: beforeFinish).celebrate, isFalse);
    controller.stopRequestedOverride = false;
    controller.messages.last.interrupted = true;
    expect(chatPetState(controller, editing: false, previous: beforeFinish).celebrate, isFalse);
    controller.messages.last.interrupted = false;
    controller.messages.add(HermesChatMessage(id: 6, role: HermesChatRole.error, text: '失败'));
    state = chatPetState(controller, editing: false, previous: beforeFinish);
    expect(state.mood, PetMood.alert);
    expect(state.celebrate, isFalse);
    controller.messages.removeLast();
    final previousAlert = (
      session: state.session,
      afterUser: state.afterUser,
      preview: state.preview,
      mood: PetMood.alert,
      toolName: null,
      toolSeed: 0,
      celebrate: false,
    );
    expect(chatPetState(controller, editing: false, previous: previousAlert).celebrate, isFalse);

    // 空闲时的打字 / 提交 / 运行中打字。
    state = chatPetState(controller, editing: true);
    expect(state.preview, isTrue);
    expect(state.mood, PetMood.listening);
    controller.voiceRecording = true;
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.listening);
    expect(state.preview, isTrue);
    controller.voiceRecording = false;
    controller.submittingPrompt = true;
    state = chatPetState(controller, editing: false);
    expect(state.mood, PetMood.spin);
    expect(state.preview, isTrue);
    controller.submittingPrompt = false;

    // 初始化准备阶段使用单体 spin；重命名等普通 busy 不在这里。
    controller.status = const HermesRuntimeStatus(phase: HermesRuntimePhase.installing, connection: 'connecting');
    expect(chatPetState(controller, editing: false).mood, PetMood.spin);
    controller.status = const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'reconnecting');
    expect(chatPetState(controller, editing: false).mood, PetMood.spin);
    controller.status = _connectedStatus;
  });

  testWidgets('message list follows near-bottom updates without yanking a reader who scrolled up', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    for (var i = 0; i < 24; i++) {
      controller.messages.add(
        HermesChatMessage(id: i + 1, role: HermesChatRole.user, text: '第 $i 条消息，用于验证消息列表滚动与局部重建不会让阅读位置跳动。'),
      );
    }
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));

    final list = tester.widget<ListView>(find.byType(ListView).first);
    final scroll = list.controller!;
    expect(scroll.position.maxScrollExtent, greaterThan(120));
    expect((scroll.position.maxScrollExtent - scroll.offset).abs(), lessThan(1));

    // 用户向上翻历史消息后，流式内容继续更新不应把他强行拉回底部。
    await tester.drag(find.byType(ListView).first, const Offset(0, 500));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    final beforeUpdate = scroll.offset;
    expect(scroll.position.maxScrollExtent - beforeUpdate, greaterThan(120));

    controller.messages.add(HermesChatMessage(id: 99, role: HermesChatRole.user, text: '新到的消息'));
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect((scroll.offset - beforeUpdate).abs(), lessThan(1));
  });

  testWidgets('top-bar mini pet follows thinking, tools and completion', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;
    expect(find.byType(MiniPetAvatar), findsNothing);
    expect(find.byType(PetView), findsOneWidget);
    final welcome = tester.getCenter(find.byType(PetView));

    controller.messages.add(HermesChatMessage(id: 0, role: HermesChatRole.user, text: '帮我查一下'));
    controller.turnRunning = true;
    controller.emit();
    await tester.pump();
    expect(find.text('帮我查一下'), findsOneWidget);
    expect(find.byType(PetView), findsNothing);
    final header = tester.getCenter(find.byType(MiniPetAvatar));
    final flight = find.byKey(const ValueKey('pet-flight'));
    await tester.pump(const Duration(milliseconds: 225));
    expect(tester.getCenter(flight).dy, inExclusiveRange(header.dy, welcome.dy));
    await tester.pump(const Duration(milliseconds: 255));
    expect(flight, findsNothing);
    expect(find.byKey(const ValueKey('hermes-mini-pet-thinking')), findsOneWidget);

    final tool = HermesChatMessage(id: 1, role: HermesChatRole.tool, toolName: 'terminal', running: true);
    controller.messages.add(tool);
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 280));
    expect(find.byKey(const ValueKey('hermes-mini-pet-tool')), findsOneWidget);

    controller.hasActiveSubagents = true;
    controller.emit();
    await tester.pump();
    expect(tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar)).mood.name, 'agents');
    controller.hasActiveSubagents = false;
    tool.running = false;
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 850));
    expect(find.byKey(const ValueKey('hermes-mini-pet-thinking')), findsOneWidget);

    controller.turnRunning = false;
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 120));
    expect(find.byKey(const ValueKey('hermes-mini-pet-completed')), findsOneWidget);

    await tester.pump(const Duration(milliseconds: 560));
    await tester.pump(const Duration(milliseconds: 80));
    await tester.pump(const Duration(milliseconds: 520));
    expect(find.byKey(const ValueKey('hermes-mini-pet-idle')), findsOneWidget);

    controller.messages.clear();
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 225));
    expect(tester.getCenter(flight).dy, inExclusiveRange(header.dy, welcome.dy));
    await tester.pump(const Duration(milliseconds: 255));
    expect(flight, findsNothing);
    expect(find.byType(MiniPetAvatar), findsNothing);
    expect(find.byType(PetView), findsOneWidget);
  });

  testWidgets('real tap, typing and send keeps focus; finish stays idle until user types again', (tester) async {
    final harness = await _mountChat(tester);
    final runtime = harness.runtime;
    final events = harness.events;

    expect(find.byType(PetView), findsOneWidget);
    expect(find.byType(MiniPetAvatar), findsNothing);
    final field = find.byType(TextField);
    final focusNode = tester.widget<TextField>(field).focusNode!;

    await tester.tap(field);
    await tester.pump();
    expect(focusNode.hasFocus, isTrue);
    expect(tester.widget<PetView>(find.byType(PetView)).controller.mood, PetMood.listening);

    await tester.enterText(field, '第一条消息');
    await tester.pump();
    expect(find.text('第一条消息'), findsOneWidget);

    await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    final submit = runtime.requests.where((request) => request.method == 'prompt.submit').single;
    expect(submit.params['text'], '第一条消息');
    expect(tester.widget<TextField>(field).controller!.text, isEmpty);
    expect(focusNode.hasFocus, isTrue, reason: '点击发送后软键盘可以保持聚焦');

    // 服务器回显用户消息并开始回合：吉祥物进入顶栏与最新用户消息下方。
    events.changed(
      patch: {'busy': true, 'executionGeneration': 4},
      messages: [
        _userMessage('u1', '第一条消息'),
        _assistantMessage('a1', text: ''),
      ],
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(PetView), findsNothing);
    expect(find.byType(MiniPetAvatar), findsOneWidget);
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    expect(tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar)).mood, PetMood.thinking);
    expect(tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar)).mood, PetMood.thinking);

    // 回合结束，键盘仍聚焦且输入框为空：不能错误出现第二条预备头像。
    events.changed(
      patch: {'busy': false},
      messages: [
        _userMessage('u1', '第一条消息'),
        _assistantMessage('a1', text: '已经完成'),
      ],
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 120));
    expect(focusNode.hasFocus, isTrue);
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-mini-pet-completed')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-completed')), findsOneWidget);
    final completedY = tester.getCenter(find.byType(TurnPetAvatar)).dy;
    await _settleTurn(tester);
    expect(find.byKey(const ValueKey('hermes-mini-pet-idle')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-idle')), findsOneWidget);
    expect(find.byType(TurnPetAvatar), findsOneWidget);

    // 只有真正继续输入时，旧轮头像在原位置淡出，末尾出现预备聚焦头像。
    await tester.enterText(field, '下一轮草稿');
    await tester.pump();
    expect(find.byType(TurnPetAvatar), findsNWidgets(2));
    await tester.pump(const Duration(milliseconds: 100));
    expect(find.byType(TurnPetAvatar), findsNWidgets(2), reason: '旧轮 200ms 淡出期间仍占位');
    await tester.pump(const Duration(milliseconds: 140));
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    final preview = tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar));
    expect(preview.mood, PetMood.listening);
    expect(tester.getCenter(find.byType(TurnPetAvatar)).dy, greaterThan(completedY));

    // 取消空草稿并失焦：预备头像消失，原轮头像回到原位。
    await tester.enterText(field, '');
    await tester.pump();
    focusNode.unfocus();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-idle')), findsOneWidget);
    expect(tester.getCenter(find.byType(TurnPetAvatar)).dy, closeTo(completedY, 1));
  });

  testWidgets('only the latest turn keeps a turn pet below user and before process summary', (tester) async {
    final harness = await _mountChat(
      tester,
      seed: (controller) async {
        controller.messages.addAll([
          HermesChatMessage(id: 1, role: HermesChatRole.user, text: '旧问题'),
          HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '旧回答'),
          HermesChatMessage(id: 3, role: HermesChatRole.user, text: '新问题'),
          HermesChatMessage(id: 4, role: HermesChatRole.assistant, reasoning: '推导', text: '新回答'),
        ]);
      },
    );
    await tester.pump(const Duration(milliseconds: 80));

    expect(find.byType(TurnPetAvatar), findsOneWidget);
    final petY = tester.getCenter(find.byType(TurnPetAvatar)).dy;
    final newUserY = tester.getCenter(find.text('新问题')).dy;
    final oldUserY = tester.getCenter(find.text('旧问题')).dy;
    final summaryY = tester.getCenter(find.byKey(const ValueKey('hermes-process-summary'))).dy;
    final answerY = tester.getCenter(find.textContaining('新回答', findRichText: true)).dy;
    expect(oldUserY, lessThan(newUserY));
    expect(petY, greaterThan(newUserY));
    expect(petY, lessThan(summaryY));
    expect(summaryY, lessThan(answerY));
    expect(find.byKey(const ValueKey('hermes-process-summary')).evaluate(), isNotEmpty);

    // 历史轮次不占位：没有旧轮头像，只有最新轮一个。
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    expect(harness.controller.messages.where((m) => m.role == HermesChatRole.user), hasLength(2));
  });

  testWidgets('tool seed stays in sync between header and turn, then subagent completion hops to idle', (tester) async {
    final tool = HermesChatMessage(
      id: 2,
      role: HermesChatRole.tool,
      toolName: 'terminal',
      toolId: 'call-1',
      running: true,
    );
    final harness = await _mountChat(
      tester,
      seed: (controller) async {
        controller.messages.addAll([HermesChatMessage(id: 1, role: HermesChatRole.user, text: '查一下'), tool]);
        controller.turnRunning = true;
      },
    );
    final controller = harness.controller;
    await tester.pump(const Duration(milliseconds: 80));

    var mini = tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar));
    var turn = tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar));
    expect(mini.mood, PetMood.tool);
    expect(turn.mood, PetMood.tool);
    expect(mini.toolName, 'terminal');
    expect(turn.toolName, 'terminal');
    expect(mini.toolSeed, turn.toolSeed);
    final firstSeed = mini.toolSeed;

    final secondTool = HermesChatMessage(
      id: 3,
      role: HermesChatRole.tool,
      toolName: 'terminal',
      toolId: 'call-2',
      running: true,
    );
    controller.messages
      ..remove(tool)
      ..add(secondTool);
    controller.emit();
    await tester.pump();
    mini = tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar));
    turn = tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar));
    expect(mini.toolSeed, turn.toolSeed);
    expect(mini.toolSeed, isNot(firstSeed));

    // 子代理优先于仍在运行的工具（先让视觉过渡到达分身，再结束回合）。
    controller.hasActiveSubagents = true;
    controller.emit();
    await tester.pump();
    expect(tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar)).mood, PetMood.agents);
    expect(tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar)).mood, PetMood.agents);
    await _pumpFrames(tester, 1.2);
    expect(find.byKey(const ValueKey('hermes-mini-pet-agents')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-agents')), findsOneWidget);

    // 工具与子代理一起完成：先完整合体，再成功轻跳，最后待机。
    secondTool.running = false;
    controller.hasActiveSubagents = false;
    controller.turnRunning = false;
    controller.messages.add(HermesChatMessage(id: 4, role: HermesChatRole.assistant, text: '完成'));
    controller.emit();
    await tester.pump();
    expect(find.byKey(const ValueKey('hermes-mini-pet-agents')), findsOneWidget);
    await _pumpFrames(tester, 0.75);
    expect(find.byKey(const ValueKey('hermes-mini-pet-completed')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-completed')), findsOneWidget);
    await _pumpFrames(tester, 1.0);
    expect(find.byKey(const ValueKey('hermes-mini-pet-idle')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-turn-pet-idle')), findsOneWidget);
  });

  testWidgets('connecting, reconnecting and installing show in-place spin in empty and conversation states', (
    tester,
  ) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;
    expect(tester.widget<PetView>(find.byType(PetView)).controller.mood, PetMood.idle);

    controller.status = const HermesRuntimeStatus(
      phase: HermesRuntimePhase.running,
      connection: 'connecting',
      canonical: true,
      profileId: 'default',
    );
    controller.emit();
    await tester.pump();
    final spinController = tester.widget<PetView>(find.byType(PetView)).controller;
    expect(spinController.mood, PetMood.spin);
    await _pumpFrames(tester, 0.3);
    final spinPose = spinController.visualPose().actors.single;
    expect(spinPose.center, const Offset(160, 160));
    expect(spinPose.width, 260);
    expect(spinPose.eyes[0].center.dy, 156.5);
    expect(spinPose.eyes[1].center.dy, 156.5);
    controller.status = const HermesRuntimeStatus(
      phase: HermesRuntimePhase.running,
      connection: 'reconnecting',
      canonical: true,
      profileId: 'default',
    );
    controller.emit();
    await tester.pump();
    expect(tester.widget<PetView>(find.byType(PetView)).controller.mood, PetMood.spin);

    controller.status = const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected');
    controller.emit();
    await _pumpFrames(tester, 1.0);
    expect(tester.widget<PetView>(find.byType(PetView)).controller.mood, PetMood.idle);

    // 会话已存在时顶栏和轮次头像同样显示 spin。
    controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '你好'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '在'),
    ]);
    controller.status = const HermesRuntimeStatus(phase: HermesRuntimePhase.installing, installProgress: 30);
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar)).mood, PetMood.spin);
    expect(tester.widget<TurnPetAvatar>(find.byType(TurnPetAvatar)).mood, PetMood.spin);
    expect(find.byKey(const ValueKey('hermes-mini-pet-spin')), findsOneWidget);
    final miniSpin =
        (tester
                    .widget<CustomPaint>(
                      find.descendant(of: find.byType(MiniPetAvatar), matching: find.byType(CustomPaint)),
                    )
                    .painter!
                as MiniPetPainter)
            .pose
            .actors
            .single;
    final turnSpin =
        (tester
                    .widget<CustomPaint>(
                      find.descendant(of: find.byType(TurnPetAvatar), matching: find.byType(CustomPaint)),
                    )
                    .painter!
                as MiniPetPainter)
            .pose
            .actors
            .single;
    for (final actor in [miniSpin, turnSpin]) {
      expect(actor.center, const Offset(160, 160));
      expect(actor.width, 260);
      expect(actor.eyes[0].center.dy, 156.5);
      expect(actor.eyes[1].center.dy, 156.5);
    }

    controller.status = _connectedStatus;
    controller.emit();
    await tester.pump();
    expect(tester.widget<MiniPetAvatar>(find.byType(MiniPetAvatar)).mood, PetMood.idle);
  });

  testWidgets('tool calls and thoughts collapse into one summary row that expands and minimizes', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    controller.messages.addAll([
      HermesChatMessage(id: 0, role: HermesChatRole.user, text: '帮我查一下'),
      HermesChatMessage(id: 1, role: HermesChatRole.assistant, reasoning: '先想一下'),
      HermesChatMessage(id: 2, role: HermesChatRole.tool, toolName: 'terminal', detail: 'ls -la'),
      HermesChatMessage(id: 3, role: HermesChatRole.assistant, text: '答案在这里'),
    ]);
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));

    expect(find.byKey(const ValueKey('hermes-process-summary')), findsOneWidget);
    expect(find.text('1 tool, 1 thought'), findsOneWidget);
    expect(find.byType(HermesThinkingPanel), findsNothing);
    expect(find.byType(HermesToolCard), findsNothing);
    expect(find.textContaining('答案在这里', findRichText: true), findsOneWidget);
    expect(find.text('正在思考'), findsNothing);
    expect(find.text('思考中…'), findsNothing);

    await tester.tap(find.byKey(const ValueKey('hermes-process-summary-toggle')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(HermesThinkingPanel), findsOneWidget);
    expect(find.byType(HermesToolCard), findsOneWidget);
    expect(find.textContaining('答案在这里', findRichText: true), findsOneWidget);
    expect(find.byIcon(Icons.minimize_rounded), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('hermes-process-summary-toggle')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(HermesThinkingPanel), findsNothing);
    expect(find.byType(HermesToolCard), findsNothing);
    expect(find.textContaining('答案在这里', findRichText: true), findsOneWidget);
  });

  testWidgets('running thought joins the summary row and can be expanded live', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    controller.messages.addAll([
      HermesChatMessage(id: 0, role: HermesChatRole.user, text: '思考一下'),
      HermesChatMessage(id: 1, role: HermesChatRole.assistant, reasoning: '正在推导'),
    ]);
    controller.turnRunning = true;
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));

    expect(find.byKey(const ValueKey('hermes-process-summary')), findsOneWidget);
    expect(find.byType(HermesThinkingPanel), findsNothing);
    expect(find.byKey(const ValueKey('hermes-process-summary')).evaluate().isNotEmpty, isTrue);
    expect(find.text('正在思考'), findsNothing);

    await tester.tap(find.byKey(const ValueKey('hermes-process-summary-toggle')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(HermesThinkingPanel), findsOneWidget);
    expect(find.textContaining('正在推导', findRichText: true), findsOneWidget);
    expect(find.text('Thinking'), findsOneWidget);
  });

  testWidgets('assistant message with both reasoning and final text keeps text when grouped', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    controller.messages.addAll([
      HermesChatMessage(id: 0, role: HermesChatRole.user, text: '你好'),
      HermesChatMessage(id: 1, role: HermesChatRole.assistant, reasoning: '内部推理', text: '最终回答'),
    ]);
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));

    expect(find.byKey(const ValueKey('hermes-process-summary')), findsOneWidget);
    expect(find.byType(HermesThinkingPanel), findsNothing);
    expect(find.textContaining('最终回答', findRichText: true), findsOneWidget);
  });

  testWidgets('user messages render attached image previews inside the bubble', (tester) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    const pixel =
        'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
    controller.messages.add(
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '看看', imageCount: 1, imageRefs: const [pixel]),
    );
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));

    expect(find.byKey(const ValueKey('user-message-image-single')), findsOneWidget);
    expect(find.byType(Image), findsOneWidget);
    expect(find.text('图片'), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('60dp/63dp mascots and enlarged empty mascot are actually visible at 1.5x without clipping', (
    tester,
  ) async {
    final harness = await _mountChat(tester);
    final controller = harness.controller;

    // 空会话中央吉祥物相对旧版 148–184dp 放大 50%（222–276dp）。
    final emptySize = tester.getSize(find.byType(PetView));
    expect(emptySize.width, greaterThanOrEqualTo(222));
    expect(emptySize.height, greaterThanOrEqualTo(222));
    expect(emptySize.width, lessThanOrEqualTo(276));

    // 顶栏 42→63dp、轮次 40→60dp，实际布局尺寸必须被放大而非被约束缩回。
    controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '看尺寸'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '好的'),
    ]);
    controller.emit();
    await tester.pump();
    await _pumpFrames(tester, 1.0);
    final miniSize = tester.getSize(find.byType(MiniPetAvatar));
    final turnSize = tester.getSize(find.byType(TurnPetAvatar));
    expect(miniSize, const Size(63, 63));
    expect(turnSize, const Size(60, 60));
    expect(miniSize.width / 42, greaterThanOrEqualTo(1.5));
    expect(turnSize.width / 40, greaterThanOrEqualTo(1.5));
    // 顶栏与消息条目实际未被裁剪到更小。
    final miniRect = tester.getRect(find.byType(MiniPetAvatar));
    final turnRect = tester.getRect(find.byType(TurnPetAvatar));
    expect(miniRect.height, 63);
    expect(turnRect.height, 60);
    expect(tester.takeException(), isNull);
  });

  testWidgets('narrow 320dp screen fits enlarged top-bar/turn avatars and enlarged empty mascot', (tester) async {
    final harness = await _mountChat(tester);
    tester.view.physicalSize = const Size(960, 1704); // 320×568 @3x
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    final emptySize = tester.getSize(find.byType(PetView));
    expect(emptySize.width, greaterThanOrEqualTo(222));
    expect(emptySize.height, greaterThanOrEqualTo(222));
    expect(emptySize.width, lessThanOrEqualTo(272));
    expect(emptySize.height, lessThanOrEqualTo(272));
    expect(tester.takeException(), isNull);

    harness.controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '窄屏检查'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '已显示'),
    ]);
    harness.controller.emit();
    await tester.pump();
    await _pumpFrames(tester, 1.0);
    expect(tester.getSize(find.byType(MiniPetAvatar)), const Size(63, 63));
    expect(tester.getSize(find.byType(TurnPetAvatar)), const Size(60, 60));
    expect(tester.takeException(), isNull, reason: '320dp 窄屏顶栏/消息行不能溢出');
  });
}
