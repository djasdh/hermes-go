import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_connection_sheet.dart';
import 'package:hermes_go/ui/hermes/hermes_settings_sheet.dart';

import '../support/ui/chat_harness.dart';

class _Runtime extends FakeRuntime {
  Map<String, Object?>? saved;

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async => saved = config;
}

void main() {
  testWidgets('320dp 窄屏键盘打开后可滚动到测试连接，缺少密码时停留在设置', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 568);
    addTearDown(tester.view.reset);
    final runtime = _Runtime();
    final controller = HermesChatController(client: runtime);
    addTearDown(runtime.close);
    addTearDown(controller.dispose);
    await tester.pumpWidget(
      ProviderScope(
        child: MaterialApp(
          home: Scaffold(
            body: Builder(
              builder: (context) =>
                  TextButton(onPressed: () => showHermesSettingsSheet(context, controller), child: const Text('打开')),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('服务器'));
    await tester.pumpAndSettle();
    final fields = find.descendant(of: find.byType(HermesConnectionPanel), matching: find.byType(TextField));
    await tester.enterText(fields.first, 'https://example.org');
    await tester.enterText(fields.at(1), 'alice');
    tester.view.viewInsets = const FakeViewPadding(bottom: 260);
    await tester.pumpAndSettle();
    final button = find.text('测试连接');
    for (var i = 0; i < 8 && button.hitTestable().evaluate().isEmpty; i++) {
      await tester.drag(find.byType(HermesConnectionPanel), const Offset(0, -80));
      await tester.pumpAndSettle();
    }
    expect(button.hitTestable(), findsOneWidget);
    await tester.tap(button);
    await tester.pumpAndSettle();
    expect(find.text('请填写用户名和密码'), findsOneWidget);
    expect(runtime.saved, isNull);
  });

  testWidgets('测试连接不切换后端，编辑密码后重新认证，保存只传会话', (tester) async {
    final runtime = _Runtime();
    final controller = HermesChatController(client: runtime);
    addTearDown(runtime.close);
    addTearDown(controller.dispose);
    final attempts = <String>[];
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: HermesConnectionPanel(
            controller: controller,
            login: (config, password) async {
              expect(config.connectUrl, 'wss://example.org/api/ws');
              expect(config.username, 'alice');
              attempts.add(password);
              if (password == 'bad') throw const HermesRuntimeException('AUTH_FAILED', '登录失败');
              return 'hermes_session_at=verified';
            },
          ),
        ),
      ),
    );
    Future<void> tap(String text) async {
      await tester.ensureVisible(find.text(text));
      await tester.tap(find.text(text));
      await tester.pumpAndSettle();
    }

    await tap('服务器');
    final fields = find.byType(TextField);
    await tester.enterText(fields.at(0), 'https://example.org');
    await tester.enterText(fields.at(1), 'alice');
    expect(tester.widget<TextField>(fields.at(2)).obscureText, isTrue);
    await tester.enterText(fields.at(2), 'first');
    await tap('测试连接');
    expect(find.textContaining('登录成功，网关握手正常'), findsOneWidget);
    expect(runtime.saved, isNull);
    expect(controller.connectionConfig.isRemote, isFalse);
    await tester.enterText(fields.at(2), 'bad');
    await tap('保存并切换');
    expect(find.text('登录失败'), findsOneWidget);
    expect(runtime.saved, isNull);
    await tester.enterText(fields.at(2), ' new password ');
    await tap('测试连接');
    await tap('保存并切换');
    expect(attempts, ['first', 'bad', ' new password ']);
    expect(runtime.saved!['cookie'], 'hermes_session_at=verified');
    expect(runtime.saved!.toString(), isNot(contains('password')));
    expect(controller.connectionConfig.toMap().containsKey('cookie'), isFalse);
  });
}
