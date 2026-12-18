import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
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
}
