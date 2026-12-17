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
  int _version = 1;
  List<Object?> _prompts = const [];

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    if (method == 'desktop.answer') {
      sent = safe;
      final ok = await response.future;
      if (ok && safe['prompt_id'] is String) {
        _prompts = _prompts.where((raw) => raw is! Map || raw['prompt_id'] != safe['prompt_id']).toList();
        _emitChanged(patch: {'prompts': _prompts});
      }
      return ok;
    }
    if (method != 'desktop.request') return null;
    return switch (safe['method']) {
      'session.create' => {
        'session_id': 'chat',
        'desktopState': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 'chat',
          'stored_session_id': 'chat',
          'version': 1,
          'state': {
            'messages': <Object?>[],
            'busy': false,
            'model': 'm0',
            'provider': 'auto',
            'revision': 0,
            'executionGeneration': 0,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
        },
      },
      'prompt.submit' => () {
        _emitChanged(
          patch: {'busy': true, 'executionGeneration': 4, 'queue': <Object?>[]},
          messages: [
            {
              'id': 'user-1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': safe['params'] is Map ? ((safe['params'] as Map)['text'] ?? '') : ''},
              ],
            },
          ],
        );
        return {'execution_generation': 4};
      }(),
      'session.interrupt' when stale => throw const HermesRuntimeException('stale_generation', '已过期'),
      'session.interrupt' => {'execution_generation': 4},
      _ => throw StateError('意外的请求'),
    };
  }

  void _emitChanged({Map<String, Object?> patch = const {}, List<Object?>? messages}) {
    final event = <String, Object?>{
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 'chat',
        'stored_session_id': 'chat',
        'baseVersion': _version,
        'version': ++_version,
        'patch': patch,
      },
    };
    if (messages != null) {
      (event['data'] as Map)['messageStart'] = 0;
      (event['data'] as Map)['messageTail'] = messages;
    }
    stream.add(event);
  }

  void prompt(String session, String? id) {
    if (session != 'chat') {
      stream.add({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': session,
          'stored_session_id': session,
          'baseVersion': _version,
          'version': _version + 1,
          'patch': {
            'prompts': [
              {
                'kind': 'approval',
                'prompt_id': id ?? 'other',
                'session_id': session,
                'execution_generation': 4,
                'choices': ['deny'],
              },
            ],
          },
        },
      });
      return;
    }
    _prompts = id == null
        ? const []
        : [
            {
              'kind': 'approval',
              'prompt_id': id,
              'session_id': session,
              'execution_generation': 4,
              'choices': ['deny'],
            },
          ];
    _emitChanged(patch: {'prompts': _prompts});
  }

  void setPrompts(List<Object?> prompts) {
    _prompts = prompts;
    _emitChanged(patch: {'prompts': prompts});
  }

  void setMessages(List<Object?> messages) {
    _emitChanged(patch: {'prompts': _prompts}, messages: messages);
  }

  @override
  Stream<Map<Object?, Object?>> get events => stream.stream;

  @override
  Future<HermesRuntimeStatus> status() async => const HermesRuntimeStatus(connection: 'connected');

  void tool(String type, Map<String, Object?> fields) {
    final part = <String, Object?>{
      'type': 'tool-call',
      'toolName': fields['name'],
      if (fields['args'] != null) 'args': fields['args'],
      if (fields['result'] != null) 'result': fields['result'],
      if (type == 'complete') 'completedAt': 10,
      if (type == 'complete' && fields['result'] == null) 'result': null,
    };
    setMessages([
      {
        'id': 'a-tool',
        'role': 'assistant',
        'parts': [part],
      },
    ]);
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
    gateway.tool('start', {
      'name': 'phone_type',
      'args': {'preview': '敏感输入'},
    });
    gateway.tool('progress', {
      'name': 'phone_type',
      'args': {'preview': '敏感输入'},
    });
    expect(chat.messages.lastWhere((m) => m.role == HermesChatRole.tool).detail, isNot(contains('敏感输入')));
    expect(chat.messages.lastWhere((m) => m.role == HermesChatRole.tool).running, isTrue);
    gateway.tool('complete', {'name': 'phone_type', 'result': '{"success":false,"error":{"message":"未授权"}}'});
    final failedTool = chat.messages.lastWhere((m) => m.role == HermesChatRole.tool);
    expect(failedTool.failed, isTrue);
    expect(failedTool.detail, '未授权');
  });

  test('原生通知和聊天共用 desktop.answer，旧回执不清除后继问题', () async {
    gateway.prompt('chat', 'p1');
    gateway.prompt('other', 'p2');
    expect(chat.pendingPrompt!.choices, ['deny']);
    final done = chat.respondPrompt('deny');
    expect(gateway.sent!['epoch'], 'epoch-1');
    expect(gateway.sent!['profile'], 'default');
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

  test('桌面状态提示合并多题澄清，非首项按独立问题编号回复', () async {
    final questions = [
      {'qid': 'q1', 'question': '分支？'},
      {'qid': 'q2', 'question': '是否继续？'},
    ];
    gateway.setPrompts([
      {
        'kind': 'approval',
        'prompt_id': 'p',
        'session_id': 'chat',
        'choices': ['deny'],
      },
      {'kind': 'clarify', 'prompt_id': 'srv', 'requestId': 'srv', 'session_id': 'chat', 'questions': questions},
    ]);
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
      'name': 'phone_screen',
      'result': {
        '_multimodal': true,
        'content': ['图片编码'],
        'text_summary': '{"success":true,"data":{"text":"屏幕 s7"}}',
      },
    });
    expect(chat.messages.lastWhere((m) => m.role == HermesChatRole.tool).detail, '屏幕 s7');
  });
}
