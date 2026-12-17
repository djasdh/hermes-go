import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _Call {
  _Call(this.method, this.params);
  final String method;
  final Map<String, Object?> params;
}

class _DesktopRuntime extends HermesRuntimeClient {
  final _stream = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_Call>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onRequest;
  Future<Map<Object?, Object?>> Function(Map<String, Object?> params)? onState;

  @override
  Stream<Map<Object?, Object?>> get events => _stream.stream;

  @override
  Future<HermesRuntimeStatus> status() async =>
      const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected', canonical: true);

  @override
  Future<Map<Object?, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_Call(method, safe));
    if (method == 'desktop.request') {
      final rpc = safe['method'] as String? ?? '';
      final rpcParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
      final handler = onRequest;
      if (handler != null) return handler(rpc, rpcParams);
      return _defaultRequest(rpc, rpcParams);
    }
    if (method == 'desktop.state') {
      final handler = onState;
      if (handler != null) return handler(safe);
      return null;
    }
    if (method == 'desktop.answer') return true;
    return null;
  }

  void emit(Map<Object?, Object?> event) => _stream.add(event);

  List<_Call> requests(String rpc) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == rpc) call,
  ];

  Future<void> close() => _stream.close();
}

Future<Map<Object?, Object?>> _defaultRequest(String method, Map<String, Object?> params) async {
  switch (method) {
    case 'model.options':
      return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
    case 'commands.catalog':
      return {'pairs': <Object?>[], 'categories': <Object?>[]};
    case 'config.get':
      return {'value': params['key'] == 'approvals.mode' ? 'smart' : '0'};
    case 'session.list':
      return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    default:
      return <Object?, Object?>{};
  }
}

Map<String, Object?> _desktopSnapshot({
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  String epoch = 'epoch-1',
  String profile = 'default',
  int version = 1,
  String title = '旧标题',
  String model = 'old-model',
  String provider = 'old-provider',
  int revision = 7,
  int executionGeneration = 3,
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  List<Object?> queue = const [],
}) => {
  'epoch': epoch,
  'profile': profile,
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'version': version,
  'state': {
    'messages': messages,
    'busy': false,
    'model': model,
    'provider': provider,
    'revision': revision,
    'executionGeneration': executionGeneration,
    'title': title,
    'prompts': prompts,
    'queue': queue,
  },
};

Map<String, Object?> _snapshot({
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  String epoch = 'epoch-1',
  String profile = 'default',
  int version = 1,
  String title = '旧标题',
  String model = 'old-model',
  String provider = 'old-provider',
  int revision = 7,
  int executionGeneration = 3,
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  List<Object?> queue = const [],
  int? resultRevision,
}) => {
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'revision': resultRevision ?? revision,
  'execution_generation': executionGeneration,
  'desktopState': _desktopSnapshot(
    sessionId: sessionId,
    storedSessionId: storedSessionId,
    epoch: epoch,
    profile: profile,
    version: version,
    title: title,
    model: model,
    provider: provider,
    revision: revision,
    executionGeneration: executionGeneration,
    messages: messages,
    prompts: prompts,
    queue: queue,
  ),
};

Map<Object?, Object?> _textMessage(String id, String role, String text) => {
  'id': id,
  'role': role,
  'parts': [
    {'type': 'text', 'text': text},
  ],
};

void main() {
  late _DesktopRuntime runtime;
  late HermesChatController controller;

  Future<void> setUpController() async {
    runtime = _DesktopRuntime();
    controller = HermesChatController(client: runtime);
    await controller.initialize();
    await Future<void>.delayed(const Duration(milliseconds: 5));
    runtime.calls.clear();
  }

  tearDown(() async {
    controller.dispose();
    await runtime.close();
  });

  test('desktop.changed replaces top-level patch fields and keeps message prefix before start', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(messages: [_textMessage('m1', 'assistant', 'A'), _textMessage('m2', 'assistant', 'B')]);
      }
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.messages.map((m) => m.text), ['A', 'B']);
    runtime.calls.clear();

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 1,
        'version': 2,
        'patch': {
          'title': '新标题',
          'model': 'new-model',
          'provider': 'new-provider',
          'revision': 9,
          'executionGeneration': 4,
          'queue': [
            {'id': 'q1', 'text': '排队', 'serverStatus': 'queued'},
          ],
        },
        'messageStart': 1,
        'messageTail': [_textMessage('m3', 'assistant', 'C')],
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));

    expect(controller.sessionTitle, '新标题');
    expect(controller.currentModel, 'new-model');
    expect(controller.currentProvider, 'new-provider');
    expect(controller.queuedPrompts.single.admissionId, 'q1');
    expect(controller.messages.where((m) => !m.queued).map((m) => m.text), ['A', 'C']);
    expect(controller.messages.where((m) => m.queued).single.text, '排队');

    await controller.runSetTitle('再次改名');
    final mutate = runtime.requests('session.mutate').single.params;
    final inner = (mutate['params'] as Map).cast<String, Object?>();
    expect(inner['expected_revision'], 9);
  });

  test('missing desktop.changed baseVersion fetches full desktop.state snapshot', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(messages: [_textMessage('old', 'assistant', '旧输出')]);
      }
      return _defaultRequest(method, params);
    };
    runtime.onState = (params) async {
      expect(params, {'session_id': 'runtime-1', 'profile': 'default'});
      return _desktopSnapshot(
        version: 5,
        title: '快照标题',
        model: 'fresh-model',
        provider: 'fresh-provider',
        revision: 12,
        executionGeneration: 2,
        messages: [_textMessage('fresh', 'assistant', '最新输出')],
      );
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    runtime.calls.clear();

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 2,
        'version': 3,
        'patch': {'title': '漏帧标题'},
      },
    });
    for (var i = 0; i < 40 && controller.sessionTitle != '快照标题'; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 5));
    }
    expect(runtime.calls.where((call) => call.method == 'desktop.state'), hasLength(1));
    expect(controller.sessionTitle, '快照标题');
    expect(controller.currentModel, 'fresh-model');
    expect(controller.messages.map((m) => m.text), ['最新输出']);

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 5,
        'version': 6,
        'patch': {'title': '续帧标题'},
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));
    expect(controller.sessionTitle, '续帧标题');
    expect(runtime.calls.where((call) => call.method == 'desktop.state'), hasLength(1));
  });

  test('history metadata resume/detach uses an independent consumer and keeps the foreground one', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        if (params['session_id'] == 'stored-1') {
          return _snapshot();
        }
        return {'session_id': 'runtime-2', 'stored_session_id': 'stored-2', 'revision': 2, 'subscription_id': 'sub-2'};
      }
      if (method == 'session.mutate') {
        return {'session_id': 'stored-2', 'title': '新标题', 'revision': 3};
      }
      if (method == 'session.detach') return {'ok': true};
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    final foreground = runtime.requests('session.resume').single;
    expect(foreground.params['consumer'], 'flutter');

    runtime.calls.clear();
    expect(await controller.renameSession('stored-2', '新标题'), isTrue);

    final historyResume = runtime.requests('session.resume').single;
    final historyDetach = runtime.requests('session.detach').single;
    final temporaryConsumer = historyResume.params['consumer'] as String?;
    expect(temporaryConsumer, isNotNull);
    expect(temporaryConsumer, isNot('flutter'));
    expect(historyDetach.params['consumer'], temporaryConsumer);
    expect(historyDetach.params['params'], {'session_id': 'runtime-2', 'subscription_id': 'sub-2'});
    expect(controller.sessionId, 'runtime-1');
  });

  test('native focus event keeps onFocus and resumes the focused session', () async {
    await setUpController();
    var focused = 0;
    controller.dispose();
    controller = HermesChatController(client: runtime, onFocus: () => focused++);
    await controller.initialize();
    await Future<void>.delayed(const Duration(milliseconds: 5));
    runtime.calls.clear();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        expect(params['session_id'], 'stored-1');
        return _snapshot(messages: [_textMessage('u1', 'user', '来自通知')]);
      }
      return _defaultRequest(method, params);
    };

    runtime.emit({'type': 'focus', 'session_id': 'stored-1'});
    for (var i = 0; i < 40 && controller.sessionId != 'runtime-1'; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 5));
    }
    expect(focused, 1);
    expect(controller.sessionId, 'runtime-1');
    expect(controller.messages.single.text, '来自通知');
  });

  test('official message parts render text/tool cards, skip reasoning-only and hidden rows', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          messages: [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': '看图'},
              ],
              'attachmentRefs': ['@image:a.png', '@file:notes.md'],
            },
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': '内部思考'},
                {'type': 'text', 'text': '回答'},
                {
                  'type': 'tool-call',
                  'toolName': 'terminal',
                  'toolCallId': 'tc-1',
                  'args': {'command': 'ls'},
                  'result': {'output': 'ok', 'exit_code': 0},
                  'completedAt': 10,
                },
                {
                  'type': 'tool-call',
                  'toolName': 'slow_tool',
                  'toolCallId': 'tc-2',
                  'args': {'preview': '等待结果'},
                },
              ],
            },
            {
              'id': 'a2',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': '只有思考'},
              ],
            },
            {
              'id': 'h1',
              'role': 'assistant',
              'hidden': true,
              'parts': [
                {'type': 'text', 'text': '隐藏消息'},
              ],
            },
            _textMessage('s1', 'system', '系统提示'),
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.messages.map((m) => m.role), [
      HermesChatRole.user,
      HermesChatRole.assistant,
      HermesChatRole.tool,
      HermesChatRole.tool,
      HermesChatRole.notice,
    ]);
    expect(controller.messages[0].text, '看图');
    expect(controller.messages[0].imageCount, 1);
    expect(controller.messages[1].text, '回答');
    final completedTool = controller.messages[2];
    expect(completedTool.toolName, 'terminal');
    expect(completedTool.toolId, 'tc-1');
    expect(completedTool.running, isFalse);
    expect(completedTool.detail, 'ok');
    final pendingTool = controller.messages[3];
    expect(pendingTool.toolName, 'slow_tool');
    expect(pendingTool.running, isTrue);
    expect(pendingTool.detail, '等待结果');
    expect(controller.messages[4].text, '系统提示');
    expect(controller.messages.any((m) => m.text.contains('隐藏消息')), isFalse);
    expect(controller.messages.any((m) => m.text.contains('内部思考')), isFalse);
  });
}
