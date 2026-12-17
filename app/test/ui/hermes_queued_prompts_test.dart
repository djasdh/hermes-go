import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_queued_prompts.dart';

class _QueuedClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  final calls = <Map<String, Object?>>[];

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async =>
      const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected', canonical: true);

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    if (method == 'desktop.request') {
      final safe = params ?? const <String, Object?>{};
      calls.add(safe);
      final gatewayMethod = safe['method'];
      if (gatewayMethod == 'session.resume') {
        return <Object?, Object?>{
          'session_id': 's1',
          'stored_session_id': 'stored-1',
          'revision': 4,
          'execution_generation': 1,
          'info': {'title': '队列会话', 'model': 'deepseek-chat', 'provider': 'deepseek', 'approval_mode': 'smart'},
          'desktopState': {
            'epoch': 'epoch-1',
            'profile': 'default',
            'session_id': 's1',
            'stored_session_id': 'stored-1',
            'version': 1,
            'state': {
              'messages': <Object?>[],
              'busy': true,
              'model': 'deepseek-chat',
              'provider': 'deepseek',
              'revision': 4,
              'executionGeneration': 1,
              'title': '队列会话',
              'prompts': <Object?>[],
              'queue': [
                {'id': 'adm-1', 'text': '排队消息一', 'serverStatus': 'queued'},
                {'id': 'adm-2', 'text': '排队消息二', 'serverStatus': 'queued'},
              ],
            },
          },
        };
      }
      if (gatewayMethod == 'prompt.cancel') {
        _events.add({
          'type': 'bridge',
          'event': 'desktop.changed',
          'data': {
            'epoch': 'epoch-1',
            'profile': 'default',
            'session_id': 's1',
            'stored_session_id': 'stored-1',
            'baseVersion': 1,
            'version': 2,
            'patch': {
              'queue': [
                {'id': 'adm-2', 'text': '排队消息二', 'serverStatus': 'queued'},
              ],
            },
          },
        });
        return <Object?, Object?>{'status': 'cancelled'};
      }
      if (gatewayMethod == 'session.list') {
        return <Object?, Object?>{
          'sessions': <Object?>[],
          'scope': (safe['params'] as Map?)?['scope'] ?? 'stored',
          'next_cursor': null,
        };
      }
      if (gatewayMethod == 'model.options') {
        return <Object?, Object?>{'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
      }
      if (gatewayMethod == 'approval.pending') {
        return <Object?, Object?>{'approvals': <Object?>[]};
      }
      return <Object?, Object?>{};
    }
    return null;
  }

  Future<void> close() => _events.close();
}

void main() {
  testWidgets('renders queued prompts and cancels one through prompt.cancel', (tester) async {
    final client = _QueuedClient();
    final controller = HermesChatController(client: client);
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });
    await controller.initialize();
    expect(await controller.resumeSession('stored-1'), isTrue);
    client.calls.clear();
    expect(controller.queuedPrompts.map((prompt) => prompt.admissionId), ['adm-1', 'adm-2']);

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AnimatedBuilder(
            animation: controller,
            builder: (context, _) => HermesQueuedPromptsStrip(controller: controller),
          ),
        ),
      ),
    );

    expect(find.text('排队中 · 2 条'), findsOneWidget);
    expect(find.text('排队消息一'), findsOneWidget);
    expect(find.text('排队消息二'), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('queued-prompt-adm-1')), findsOneWidget);

    await tester.tap(find.byTooltip('取消排队').first);
    await tester.pumpAndSettle();

    final cancel = client.calls.where((call) => call['method'] == 'prompt.cancel').toList();
    expect(cancel, hasLength(1));
    expect(cancel.single['params'], equals({'session_id': 's1', 'admission_id': 'adm-1'}));
    expect(controller.queuedPrompts.map((prompt) => prompt.admissionId), ['adm-2']);
    expect(find.text('排队中 · 1 条'), findsOneWidget);
    expect(find.text('排队消息一'), findsNothing);
  });
}
