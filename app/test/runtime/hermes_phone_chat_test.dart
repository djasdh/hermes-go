import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

import '../phone/support.dart';

class _Gateway extends HermesRuntimeClient {
  final stream = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  bool stale = false;
  final response = Completer<bool>();
  Map<String, Object?>? sent;

  @override
  Future<bool> respondInteraction(Map<String, Object?> value) {
    sent = value;
    return response.future;
  }

  void prompt(String session, String? id) {
    stream.add({
      'type': 'interaction',
      'session_id': session,
      'prompt': id == null
          ? null
          : {
              'kind': 'approval',
              'prompt_id': id,
              'session_id': session,
              'execution_generation': 4,
              'choices': ['deny'],
            },
    });
  }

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
    final native = FakePhoneNative(
      status: {
        ...phoneStatus(),
        'taskProtocol': 1,
        'tasks': [
          {'sessionId': 'other', 'id': 7, 'active': true},
          {'sessionId': 'chat', 'id': 8, 'active': false},
          {'sessionId': 'chat', 'id': 9, 'active': true},
        ],
      },
    )..install();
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

  test('原生通知和聊天共用请求，旧回执不清除后继问题', () async {
    gateway.prompt('chat', 'p1');
    gateway.prompt('other', 'p2');
    expect(chat.pendingPrompt!.choices, ['deny']);
    final done = chat.respondPrompt('deny');
    expect(gateway.sent!['prompt_id'], 'p1');
    expect(gateway.sent!['execution_generation'], 4);
    gateway.prompt('chat', 'p3');
    gateway.response.complete(true);
    await done;
    expect(chat.pendingPrompt!.promptId, 'p3');
    gateway.prompt('chat', null);
    expect(chat.pendingPrompt, isNull);
  });

  test('回复未送达时允许重试', () async {
    gateway.prompt('chat', 'p1');
    gateway.response.complete(false);
    await chat.respondPrompt('deny');
    expect(chat.pendingPrompt!.promptId, 'p1');
    expect(chat.error, contains('未送达'));
  });

  test('原生队列与网关重投合并，非首项按独立问题编号回复', () async {
    final questions = [
      {'qid': 'q1', 'question': '分支？'},
      {'qid': 'q2', 'question': '是否继续？'},
    ];
    gateway.stream.add({
      'type': 'interaction',
      'session_id': 'chat',
      'prompts': [
        {'kind': 'approval', 'prompt_id': 'p', 'choices': ['deny']},
        {'kind': 'clarify', 'prompt_id': 'srv', 'requestId': 'srv', 'questions': questions},
      ],
    });
    gateway.stream.add({
      'type': 'bridge',
      'event': 'gateway.server_request',
      'data': {
        'method': 'clarify',
        'requestId': 'srv',
        'params': {'session_id': 'chat', 'questions': questions},
      },
    });
    expect(chat.pendingPrompts, hasLength(2));
    final clarify = chat.pendingPrompts.last;
    expect(clarify.questions, questions);
    const answers = {'q1': 'main', 'q2': '是'};
    gateway.response.complete(true);
    await chat.respondToPrompt(clarify, 'main', answers: answers);
    expect(gateway.sent!['answers'], answers);
    expect(gateway.sent!['requestId'], 'srv');
    expect(chat.pendingPrompts.single.promptId, 'p');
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
