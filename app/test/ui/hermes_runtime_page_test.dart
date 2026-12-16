import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_gateway_client.dart';
import 'package:hermes_go/runtime/hermes_runtime_api.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_runtime_page.dart';

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <({String method, Map<String, Object?> params})>[];

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    if (method != 'gateway.request') return null;
    final rpc = safe['method'] as String? ?? '';
    final rpcParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
    calls.add((method: rpc, params: rpcParams));
    if (rpc == 'runtime.describe') {
      return {
        'instance_id': 'inst-42',
        'profile_id': '/root/.hermes',
        'authority_epoch': 3,
        'capabilities': ['session.export', 'plugin-rpc-v1'],
        'session_create': <String, Object?>{},
      };
    }
    if (rpc == 'session.usage') {
      return {'session_id': rpcParams['session_id'], 'total': 1200, 'model': 'deepseek-chat'};
    }
    return <String, Object?>{'ok': true};
  }

  Future<void> close() => _events.close();
}

void main() {
  testWidgets('runtime panel runs probes through the gateway and renders raw JSON', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    final api = HermesRuntimeApi(gateway: HermesGatewayClient(client: client));

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: HermesRuntimePanel(api: api, sessionId: 'runtime-1'),
        ),
      ),
    );

    expect(find.text('运行时描述'), findsOneWidget);
    await tester.tap(find.text('运行时描述'));
    await tester.pumpAndSettle();
    expect(find.textContaining('"instance_id": "inst-42"'), findsOneWidget);
    expect(client.calls.last.method, 'runtime.describe');

    await tester.scrollUntilVisible(find.text('当前会话用量'), 160, scrollable: find.byType(Scrollable).first);
    await tester.tap(find.text('当前会话用量'));
    await tester.pumpAndSettle();
    expect(client.calls.last.method, 'session.usage');
    expect(client.calls.last.params, {'session_id': 'runtime-1'});
    expect(find.textContaining('"total": 1200'), findsOneWidget);
  });

  testWidgets('runtime panel reports a hint when a session probe has no active session', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    final api = HermesRuntimeApi(gateway: HermesGatewayClient(client: client));

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: HermesRuntimePanel(api: api),
        ),
      ),
    );

    await tester.scrollUntilVisible(find.text('回滚检查点'), 160, scrollable: find.byType(Scrollable).first);
    await tester.tap(find.text('回滚检查点'));
    await tester.pumpAndSettle();
    expect(find.textContaining('当前没有活动会话'), findsOneWidget);
    expect(client.calls, isEmpty);
  });
}
