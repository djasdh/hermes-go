import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:hermes_go/ui/hermes/hermes_tool_card.dart';
import 'package:hermes_go/ui/theme/theme.dart';

class _FakeRuntime extends HermesRuntimeClient {
  @override
  Stream<Map<Object?, Object?>> get events => const Stream<Map<Object?, Object?>>.empty();

  @override
  Future<HermesRuntimeStatus> status() async => const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connecting',
    canonical: true,
    profileId: 'default',
  );

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async => null;
}

class _TestController extends HermesChatController {
  _TestController({required super.client});

  void emit() => notifyListeners();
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

  testWidgets('message list follows near-bottom updates without yanking a reader who scrolled up', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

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
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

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
    expect(find.byKey(const ValueKey('hermes-mini-pet-idle')), findsOneWidget);

    controller.turnRunning = true;
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 420));
    expect(find.byKey(const ValueKey('hermes-mini-pet-thinking')), findsOneWidget);

    final tool = HermesChatMessage(id: 1, role: HermesChatRole.tool, toolName: 'terminal', running: true);
    controller.messages.add(tool);
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 280));
    expect(find.byKey(const ValueKey('hermes-mini-pet-tool')), findsOneWidget);

    tool.running = false;
    controller.emit();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 260));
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
  });

  testWidgets('tool calls and thoughts collapse into one summary row that expands and minimizes', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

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
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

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

    await tester.tap(find.byKey(const ValueKey('hermes-process-summary-toggle')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    expect(find.byType(HermesThinkingPanel), findsOneWidget);
    expect(find.textContaining('正在推导', findRichText: true), findsOneWidget);
  });

  testWidgets('assistant message with both reasoning and final text keeps text when grouped', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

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
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = _TestController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() {
      live.dispose();
      controller.dispose();
    });

    await tester.pumpWidget(
      ProviderScope(
        child: MaterialApp(
          theme: buildLightTheme(accent: AppAccent.rhine),
          home: HermesChatPage(live: live),
        ),
      ),
    );
    await tester.pump();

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
}
