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
  Future<bool> Function(Map<String, Object?> params)? onAnswer;
  Future<Object?> Function(Map<String, Object?> params)? onHistory;
  HermesRuntimeStatus statusValue = const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connected',
    canonical: true,
  );

  @override
  Stream<Map<Object?, Object?>> get events => _stream.stream;

  @override
  Future<HermesRuntimeStatus> status() async => statusValue;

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
    if (method == 'desktop.answer') {
      final handler = onAnswer;
      if (handler != null) return handler(safe);
      return true;
    }
    if (method == 'desktop.history') {
      final handler = onHistory;
      if (handler != null) return handler(safe);
      return null;
    }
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
  List<Object?> subagents = const [],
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
  bool busy = false,
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  List<Object?> queue = const [],
  Map<String, Object?>? historyTail,
}) => {
  'epoch': epoch,
  'profile': profile,
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'version': version,
  'state': {
    'subagents': subagents,
    'messages': messages,
    'busy': busy,
    'model': model,
    'provider': provider,
    'revision': revision,
    'executionGeneration': executionGeneration,
    'title': title,
    'prompts': prompts,
    'queue': queue,
    'historyTail': ?historyTail,
  },
};

Map<String, Object?> _snapshot({
  List<Object?> subagents = const [],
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
  bool busy = false,
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  List<Object?> queue = const [],
  Map<String, Object?>? historyTail,
  int? resultRevision,
}) => {
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'revision': resultRevision ?? revision,
  'execution_generation': executionGeneration,
  'desktopState': _desktopSnapshot(
    subagents: subagents,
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
    busy: busy,
    messages: messages,
    prompts: prompts,
    queue: queue,
    historyTail: historyTail,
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
  TestWidgetsFlutterBinding.ensureInitialized();
  late _DesktopRuntime runtime;
  late HermesChatController controller;

  Future<void> setUpController({bool initialize = true}) async {
    runtime = _DesktopRuntime();
    controller = HermesChatController(client: runtime);
    if (initialize) {
      await controller.initialize();
      await Future<void>.delayed(const Duration(milliseconds: 5));
    }
    runtime.calls.clear();
  }

  tearDown(() async {
    controller.dispose();
    await runtime.close();
  });

  test('分身只跟随当前会话的真实子代理，主回合结束仍可活跃，断线后等待新事件', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method != 'session.resume') return _defaultRequest(method, params);
      return _snapshot(
        subagents: [
          {'id': 'sa-1', 'status': 'queued'},
        ],
      );
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.hasActiveSubagents, isTrue);
    final changes = <bool>[];
    controller.addListener(() => changes.add(controller.hasActiveSubagents));

    Future<void> patch(int base, Map<String, Object?> fields, {String session = 'runtime-1'}) async {
      runtime.emit({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': session,
          'baseVersion': base,
          'version': base + 1,
          'patch': fields,
        },
      });
      await Future<void>.delayed(Duration.zero);
    }

    await patch(1, {'subagents': []}, session: 'other');
    expect(controller.hasActiveSubagents, isTrue);
    await patch(1, {'busy': false});
    expect(controller.turnRunning, isFalse);
    expect(changes.last, isTrue);
    await patch(2, {
      'subagents': [
        {'id': 'sa-1', 'status': 'completed'},
        {'id': 'sa-2', 'status': 'interrupted'},
        {'id': 'sa-3', 'status': 'failed'},
        {'id': 'delegate-tool:call:0', 'status': 'running'},
      ],
    });
    expect(changes.last, isFalse);
    const running = {
      'subagents': [
        {'id': 'sa-4', 'status': 'running'},
      ],
    };
    await patch(3, running);
    expect(changes.last, isTrue);

    for (final state in ['disconnected', 'connected']) {
      runtime.emit({
        'type': 'bridge',
        'event': 'connection.state',
        'data': {'state': state, 'epoch': 'epoch-1'},
      });
      await Future<void>.delayed(Duration.zero);
      expect(changes.last, isFalse);
    }
    await patch(4, {'title': '重连'});
    expect(controller.hasActiveSubagents, isFalse);
    await patch(5, running);
    expect(controller.hasActiveSubagents, isTrue);
    await controller.runNewConversation();
    expect(controller.hasActiveSubagents, isFalse);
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
        'messageTail': [_textMessage('m3', 'assistant', 'C'), _textMessage('user-queued-runtime-1', 'user', '排队')],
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
    final titleCall = runtime.requests('session.title').single.params;
    final inner = (titleCall['params'] as Map).cast<String, Object?>();
    expect(inner, {'session_id': 'runtime-1', 'title': '再次改名'});
    expect(runtime.requests('session.mutate'), isEmpty);
  });

  test('缓存重建后的完整帧可以跳版，迟到或重复的完整帧不覆盖新消息', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') return _snapshot(version: 2);
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    runtime.calls.clear();

    void emit(int base, int version, String text) {
      runtime.emit({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 'runtime-1',
          'stored_session_id': 'stored-1',
          'baseVersion': base,
          'version': version,
          'patch': {'busy': false, 'title': text},
          'messageStart': 0,
          'messageTail': [_textMessage('m', 'assistant', text)],
        },
      });
    }

    emit(0, 5, '重建');
    emit(0, 1, '迟到');
    emit(0, 5, '重复');
    await Future<void>.delayed(Duration.zero);
    expect(controller.messages.single.text, '重建');
    emit(5, 6, '续写');
    await Future<void>.delayed(Duration.zero);
    expect(controller.messages.single.text, '续写');
    expect(runtime.calls.where((c) => c.method == 'desktop.state'), isEmpty);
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
    expect(historyDetach.params['params'], {'session_id': 'runtime-2'});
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

  test('official message parts render text/tool cards, reasoning-only assistant and skip hidden rows', () async {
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
            {
              'id': 'a3',
              'role': 'assistant',
              'interrupted': true,
              'error': 'provider failed',
              'parts': [
                {'type': 'text', 'text': '部分回答'},
              ],
            },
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
      HermesChatRole.assistant,
      HermesChatRole.notice,
      HermesChatRole.assistant,
      HermesChatRole.error,
    ]);
    expect(controller.messages[0].text, '看图');
    expect(controller.messages[0].imageCount, 1);
    expect(controller.messages[0].imageRefs, ['a.png']);
    expect(controller.messages[1].text, '回答');
    expect(controller.messages[1].reasoning, '内部思考');
    final completedTool = controller.messages[2];
    expect(completedTool.toolName, 'terminal');
    expect(completedTool.toolPreview, 'ls');
    expect(completedTool.toolId, 'tc-1');
    expect(completedTool.running, isFalse);
    expect(completedTool.detail, 'ok');
    final pendingTool = controller.messages[3];
    expect(pendingTool.toolName, 'slow_tool');
    expect(pendingTool.running, isTrue);
    expect(pendingTool.detail, '等待结果');
    expect(controller.messages[4].text, isEmpty);
    expect(controller.messages[4].reasoning, '只有思考');
    expect(controller.messages[5].text, '系统提示');
    expect(controller.messages[6].text, '部分回答');
    expect(controller.messages[6].interrupted, isTrue);
    expect(controller.messages[7].text, 'provider failed');
    expect(controller.messages.any((m) => m.text.contains('隐藏消息') || m.reasoning.contains('隐藏消息')), isFalse);
    expect(controller.messages.any((m) => m.text.contains('内部思考')), isFalse);
  });

  test('send passes display in the desktop.request envelope and renders only Node state', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.create') {
        return _snapshot(sessionId: 'runtime-1', storedSessionId: 'stored-1', version: 1, messages: const []);
      }
      if (method == 'prompt.submit') {
        return {'status': 'started', 'admission_id': 'adm-1'};
      }
      return _defaultRequest(method, params);
    };

    await controller.send('raw text', display: 'shown text');

    final submit = runtime.requests('prompt.submit').single;
    final inner = (submit.params['params'] as Map).cast<String, Object?>();
    expect(inner['session_id'], 'runtime-1');
    expect(inner['text'], 'raw text');
    expect(inner.containsKey('submission_id'), isFalse);
    expect(inner.containsKey('input_id'), isFalse);
    expect(submit.params['display'], 'shown text');
    expect(controller.messages, isEmpty);
    expect(controller.turnRunning, isFalse);
    expect(controller.submittingPrompt, isFalse);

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
          'busy': true,
          'model': 'm0',
          'provider': 'auto',
          'revision': 2,
          'executionGeneration': 1,
          'title': '',
          'prompts': <Object?>[],
          'queue': <Object?>[],
        },
        'messageStart': 0,
        'messageTail': [_textMessage('user-1', 'user', 'shown text')],
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));
    expect(controller.turnRunning, isTrue);
    expect(controller.messages.single.role, HermesChatRole.user);
    expect(controller.messages.single.text, 'shown text');
  });

  test('stale profile and epoch frames are ignored while same-profile missed frames recover via snapshot', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(profile: 'work', title: '当前', messages: [_textMessage('m1', 'assistant', '初始')]);
      }
      return _defaultRequest(method, params);
    };
    runtime.onState = (params) async {
      expect(params, {'session_id': 'runtime-1', 'profile': 'work'});
      return _desktopSnapshot(
        profile: 'work',
        version: 7,
        title: '恢复标题',
        messages: [_textMessage('m2', 'assistant', '恢复输出')],
      );
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    runtime.calls.clear();

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'old-epoch',
        'profile': 'work',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 1,
        'version': 2,
        'patch': {'title': '迟到旧纪元'},
      },
    });
    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'other',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 1,
        'version': 2,
        'patch': {'title': '其他 Profile'},
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 10));
    expect(controller.sessionTitle, '当前');
    expect(runtime.calls.where((c) => c.method == 'desktop.state'), isEmpty);

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'work',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 4,
        'version': 5,
        'patch': {'title': '漏帧标题'},
      },
    });
    for (var i = 0; i < 40 && controller.sessionTitle != '恢复标题'; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 5));
    }
    expect(runtime.calls.where((c) => c.method == 'desktop.state'), hasLength(1));
    expect(controller.sessionTitle, '恢复标题');
    expect(controller.messages.single.text, '恢复输出');
  });

  test('historyTail possiblyTruncated loads older history through desktop.history without local merging', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          profile: 'work',
          messages: [_textMessage('new', 'assistant', '新消息')],
          historyTail: {'possiblyTruncated': true},
        );
      }
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.hasOlderMessages, isTrue);
    runtime.calls.clear();

    expect(await controller.loadOlderMessages(), isTrue);
    final history = runtime.calls.single;
    expect(history.method, 'desktop.history');
    expect(history.params, {'session_id': 'runtime-1', 'older': true, 'profile': 'work', 'epoch': 'epoch-1'});
    expect(controller.messages.single.text, '新消息');

    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'work',
        'session_id': 'runtime-1',
        'stored_session_id': 'stored-1',
        'baseVersion': 1,
        'version': 2,
        'patch': {
          'historyTail': {'possiblyTruncated': false},
        },
        'messageStart': 0,
        'messageTail': [_textMessage('old', 'assistant', '更早消息'), _textMessage('new', 'assistant', '新消息')],
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));
    expect(controller.hasOlderMessages, isFalse);
    expect(controller.messages.map((m) => m.text), ['更早消息', '新消息']);
  });

  test('default profile is omitted from desktop.history request', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(messages: [_textMessage('m1', 'assistant', '消息')]);
      }
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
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
          'historyTail': {'possiblyTruncated': true},
        },
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));
    runtime.calls.clear();
    expect(await controller.loadOlderMessages(), isTrue);
    expect(runtime.calls.single.params, {'session_id': 'runtime-1', 'older': true, 'epoch': 'epoch-1'});
  });

  test('compress uses session.compress focus_topic and model uses session.model with confirm', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(messages: const []);
      }
      if (method == 'session.compress') {
        return {
          'session_id': 'runtime-1',
          'status': 'ok',
          'host_ack': {'output': 'compressed'},
        };
      }
      if (method == 'session.model') {
        if (params['confirm'] == 'tok') {
          return {'session_id': 'runtime-1', 'status': 'ok', 'model': 'm1', 'provider': 'p1'};
        }
        return {
          'session_id': 'runtime-1',
          'status': 'confirmation_required',
          'confirm': 'tok',
          'confirm_message': '确认切换？',
        };
      }
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);

    await controller.runCompress(focus: '重点');
    final compress = runtime.requests('session.compress').single.params;
    expect((compress['params'] as Map).cast<String, Object?>(), {'session_id': 'runtime-1', 'focus_topic': '重点'});
    expect(runtime.requests('session.mutate'), isEmpty);

    expect(await controller.selectModel('m1', 'p1', makeDefault: false), isFalse);
    expect(controller.modelConfirmation?.confirmToken, 'tok');
    expect(await controller.confirmModelSwitch(), isTrue);
    final modelCalls = runtime.requests('session.model');
    expect(modelCalls, hasLength(2));
    expect((modelCalls.first.params['params'] as Map).cast<String, Object?>(), {
      'session_id': 'runtime-1',
      'payload': {'model': 'm1', 'provider': 'p1'},
    });
    expect((modelCalls.last.params['params'] as Map).cast<String, Object?>(), {
      'session_id': 'runtime-1',
      'payload': {'model': 'm1', 'provider': 'p1'},
      'confirm': 'tok',
    });
    expect(runtime.requests('session.mutate'), isEmpty);
  });

  test('new conversation and session switch do not cancel queued work or interrupt a running task', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
            title: '运行中',
            messages: const [],
            prompts: const [],
            queue: const [
              {'id': 'adm-1', 'text': '排队', 'serverStatus': 'queued'},
            ],
          )
          ..['desktopState'] = {
            ...(_snapshot(title: '运行中', messages: const [], prompts: const [])['desktopState']!
                as Map<String, Object?>),
            'state': {
              'messages': <Object?>[],
              'busy': true,
              'model': 'old-model',
              'provider': 'old-provider',
              'revision': 7,
              'executionGeneration': 3,
              'title': '运行中',
              'prompts': <Object?>[],
              'queue': [
                {'id': 'adm-1', 'text': '排队', 'serverStatus': 'queued'},
              ],
            },
          };
      }
      return _defaultRequest(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.turnRunning, isTrue);
    expect(controller.queuedPrompts, hasLength(1));
    runtime.calls.clear();

    await controller.runNewConversation();
    await Future<void>.delayed(const Duration(milliseconds: 5));
    expect(runtime.requests('prompt.cancel'), isEmpty);
    expect(runtime.requests('session.interrupt'), isEmpty);
    expect(runtime.requests('session.detach'), hasLength(1));
    expect(runtime.requests('session.detach').single.params['consumer'], 'flutter');
  });

  test('new prompt projection fields and desktop.answer epoch/profile are preserved', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          prompts: [
            {
              'kind': 'clarify',
              'prompt_id': 'q-1',
              'requestId': null,
              'session_id': 'runtime-1',
              'execution_generation': 3,
              'needsReview': true,
              'freeForm': false,
              'multiSelect': true,
              'questions': [
                {
                  'qid': 'q1',
                  'question': '选择项',
                  'choices': ['a', 'b'],
                  'freeForm': false,
                  'multiSelect': true,
                },
              ],
            },
          ],
          messages: const [],
        );
      }
      return _defaultRequest(method, params);
    };
    runtime.onAnswer = (params) async {
      expect(params['epoch'], 'epoch-1');
      expect(params['profile'], 'default');
      expect(params['answers'], {'q1': 'a'});
      return true;
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    final prompt = controller.pendingPrompts.single;
    expect(prompt.needsReview, isTrue);
    expect(prompt.freeForm, isFalse);
    expect(prompt.multiSelect, isTrue);
    expect(prompt.questions.single['qid'], 'q1');
    await controller.respondToPrompt(prompt, 'a', answers: {'q1': 'a'});
  });
  test('preparingChat tracks init/install/start/connect/session while ignoring rename/export/pagination', () async {
    await setUpController(initialize: false);
    expect(controller.preparingChat, isTrue, reason: 'initialize 尚未完成');

    await controller.initialize();
    expect(controller.preparingChat, isFalse);

    for (final status in const [
      HermesRuntimeStatus(phase: HermesRuntimePhase.installing, installProgress: 10),
      HermesRuntimeStatus(phase: HermesRuntimePhase.starting),
      HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connecting'),
      HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'reconnecting'),
    ]) {
      runtime.statusValue = status;
      await controller.refreshStatus();
      expect(controller.preparingChat, isTrue, reason: '$status');
    }
    runtime.statusValue = const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected');
    await controller.refreshStatus();
    expect(controller.preparingChat, isFalse);

    controller.starting = true;
    expect(controller.preparingChat, isTrue);
    controller.starting = false;
    expect(controller.preparingChat, isFalse);

    // 会话创建期间保持 spin。
    final create = Completer<Map<Object?, Object?>>();
    runtime.onRequest = (method, params) async {
      if (method == 'session.create') return create.future;
      return _defaultRequest(method, params);
    };
    final ensureFuture = controller.ensureSession();
    await Future<void>.delayed(Duration.zero);
    expect(controller.preparingChat, isTrue);
    create.complete(_snapshot());
    expect(await ensureFuture, 'runtime-1');
    expect(controller.preparingChat, isFalse);

    // 恢复会话期间保持 spin。
    final resume = Completer<Map<Object?, Object?>>();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') return resume.future;
      return _defaultRequest(method, params);
    };
    final resumeFuture = controller.resumeSession('stored-1');
    await Future<void>.delayed(Duration.zero);
    expect(controller.preparingChat, isTrue);
    resume.complete(_snapshot());
    expect(await resumeFuture, isTrue);
    expect(controller.preparingChat, isFalse);

    // 重命名、导出、历史翻页虽然会设置 busy 状态，但不应误判为初始化。
    final title = Completer<Map<Object?, Object?>>();
    runtime.onRequest = (method, params) async {
      if (method == 'session.title') return title.future;
      return _defaultRequest(method, params);
    };
    final renameFuture = controller.renameSession('stored-1', '新标题');
    await Future<void>.delayed(Duration.zero);
    expect(controller.sessionBusy, isTrue);
    expect(controller.preparingChat, isFalse);
    title.complete({'title': '新标题'});
    expect(await renameFuture, isTrue);
    expect(controller.preparingChat, isFalse);

    final export = Completer<Map<Object?, Object?>>();
    runtime.onRequest = (method, params) async {
      if (method == 'session.export') return export.future;
      return _defaultRequest(method, params);
    };
    final exportFuture = controller.exportSession('stored-1');
    await Future<void>.delayed(Duration.zero);
    expect(controller.sessionBusy, isTrue);
    expect(controller.preparingChat, isFalse);
    export.complete({'content': '# 导出', 'format': 'md', 'filename': 'chat.md'});
    expect(await exportFuture, isNotNull);
    expect(controller.preparingChat, isFalse);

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
          'historyTail': {'possiblyTruncated': true},
        },
      },
    });
    await Future<void>.delayed(const Duration(milliseconds: 5));
    expect(controller.hasOlderMessages, isTrue);
    final history = Completer<Object?>();
    runtime.onHistory = (params) {
      expect(params['older'], isTrue);
      return history.future;
    };
    final historyFuture = controller.loadOlderMessages();
    await Future<void>.delayed(Duration.zero);
    expect(controller.loadingOlderMessages, isTrue);
    expect(controller.preparingChat, isFalse);
    history.complete(null);
    expect(await historyFuture, isTrue);
    expect(controller.preparingChat, isFalse);
  });

  test('stopTurn marks the generation immediately so a fast finish is not celebrated', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method != 'session.resume') return _defaultRequest(method, params);
      return _snapshot(busy: true, messages: [_textMessage('u1', 'user', '停止我')]);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.turnRunning, isTrue);
    expect(controller.stopRequested, isFalse);

    final interrupt = Completer<Map<Object?, Object?>>();
    runtime.onRequest = (method, params) async {
      if (method == 'session.interrupt') return interrupt.future;
      return _defaultRequest(method, params);
    };
    final stopFuture = controller.stopTurn();
    expect(controller.stopRequested, isTrue, reason: '点击停止后立刻阻止本回合庆祝');
    interrupt.complete({'status': 'resolved'});
    await stopFuture;
    expect(controller.stopRequested, isTrue);
  });
}
