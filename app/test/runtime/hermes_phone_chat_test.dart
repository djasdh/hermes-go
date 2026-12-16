import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

import '../phone/support.dart';

class _Gateway extends HermesRuntimeClient {
  final stream = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  bool stale = false;

  @override
  Stream<Map<Object?, Object?>> get events => stream.stream;

  @override
  Future<HermesRuntimeStatus> status() async => const HermesRuntimeStatus(connection: 'connected');

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    return switch (params?['method']) {
      'session.create' => {'session_id': 'chat'},
      'prompt.submit' => {'execution_generation': 4},
      'session.interrupt' when stale => throw const HermesRuntimeException('stale_generation', '已过期'),
      'session.interrupt' => {'execution_generation': 4},
      _ => throw StateError('意外的请求'),
    };
  }

  void tool(String type, Map<String, Object?> fields) {
    stream.add({
      'type': 'bridge',
      'event': 'gateway.event',
      'data': {
        'session_id': 'chat',
        'type': 'tool.$type',
        'payload': {'tool_id': 'test', ...fields},
      },
    });
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late _Gateway gateway;
  late HermesChatController chat;

  setUp(() async {
    gateway = _Gateway();
    chat = HermesChatController(client: gateway);
    await chat.initialize();
    await chat.send('测试');
  });
  tearDown(() async {
    chat.dispose();
    await gateway.stream.close();
  });

  test('先确认中断代数，只停止本会话活动的手机任务', () async {
    final native = FakePhoneNative(status: {
      ...phoneStatus(),
      'taskProtocol': 1,
      'tasks': [
        {'sessionId': 'other', 'id': 7, 'active': true},
        {'sessionId': 'chat', 'id': 8, 'active': false},
        {'sessionId': 'chat', 'id': 9, 'active': true},
      ],
    })..install();
    gateway.stale = true;
    await chat.stopTurn();
    expect(native.callsOf('stopTask'), isEmpty);
    gateway.stale = false;
    await chat.stopTurn();
    expect(native.callsOf('stopTask').single.arguments, {'taskId': 9});
  });

  test('工具卡片隐藏输入原文并展示原生拒绝原因', () {
    gateway.tool('start', {'name': 'phone_type', 'preview': '敏感输入'});
    gateway.tool('progress', {'message': '敏感输入'});
    expect(chat.messages.last.detail, isNot(contains('敏感输入')));
    gateway.tool('complete', {'result': '{"success":false,"error":{"message":"未授权"}}'});
    expect(chat.messages.last.failed, isTrue);
    expect(chat.messages.last.detail, '未授权');
  });

  test('读屏截图只展示文本摘要', () {
    gateway.tool('start', {'name': 'phone_screen'});
    gateway.tool('complete', {
      'result': {
        '_multimodal': true,
        'content': ['图片编码'],
        'text_summary': '{"success":true,"data":{"text":"屏幕 s7"}}',
      },
    });
    expect(chat.messages.last.detail, '屏幕 s7');
  });
}
