import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_connection_config.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

Map<String, Object?> _innerParams(_FakeCall call) {
  final raw = call.params['params'];
  return raw is Map ? raw.cast<String, Object?>() : const <String, Object?>{};
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_FakeCall>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onGateway;

  HermesRuntimeStatus statusValue = const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connected',
    canonical: true,
  );

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => statusValue;

  @override
  Future<Map<Object?, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_FakeCall(method, safe));
    if (method == 'desktop.request') {
      final gatewayMethod = safe['method'] as String? ?? '';
      final rawParams = safe['params'];
      final gatewayParams = rawParams is Map ? rawParams.cast<String, Object?>() : const <String, Object?>{};
      final handler = onGateway;
      if (handler != null) return handler(gatewayMethod, gatewayParams);
      return _defaultGateway(gatewayMethod, gatewayParams);
    }
    if (method == 'desktop.answer') return true;
    return null;
  }

  List<Map<String, Object?>> gatewayParamsFor(String gatewayMethod) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == gatewayMethod) _innerParams(call),
  ];

  void emitEvent(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

Future<Map<Object?, Object?>> _defaultGateway(String method, Map<String, Object?> params) async {
  switch (method) {
    case 'model.options':
      return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
    case 'commands.catalog':
      return {'pairs': <Object?>[], 'categories': <Object?>[]};
    case 'config.get':
      if (params['key'] == 'approvals.mode') return {'value': 'smart'};
      if (params['key'] == 'yolo') return {'value': '0'};
      return {'value': '0'};
    case 'config.set':
      if (params['key'] == 'yolo') {
        return {'key': 'yolo', 'value': params['value'] == 'on' ? '1' : '0', 'scope': 'session'};
      }
      return {'key': params['key'], 'value': params['value']};
    case 'approval.pending':
      return {'approvals': <Object?>[]};
    case 'session.list':
      return {'sessions': <Object?>[], 'scope': 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    case 'session.create':
      return {
        'session_id': 's1',
        'revision': 0,
        'execution_generation': 0,
        'info': {'model': 'deepseek/deepseek-chat', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
      };
    case 'session.resume':
    case 'session.detach':
      return <Object?, Object?>{};
    case 'session.mutate':
      return {
        'session_id': 's1',
        'revision': 1,
        'execution_generation': 1,
        'operation': params['operation'],
        'model': 'deepseek-flash',
        'provider': 'deepseek',
      };
    case 'approval.respond':
    case 'session.interrupt':
      return {'status': 'resolved'};
    default:
      return <Object?, Object?>{};
  }
}

Map<String, Object?> _row(
  String id, {
  String? title,
  String? preview,
  String source = 'cli',
  String model = 'deepseek-chat',
  String cwd = '/root/workspace',
  String gitBranch = 'main',
  int startedAt = 1700000000,
  int messageCount = 12,
  bool running = false,
  bool pinned = false,
  int lastActiveAt = 1700000100,
  String? resolvedId,
}) => {
  'id': id,
  'session_id': id,
  'resolved_id': resolvedId ?? 'runtime-$id',
  'root_title': title ?? id,
  'title': title ?? '会话 $id',
  'preview': preview ?? '预览 $id',
  'source': source,
  'model': model,
  'cwd': cwd,
  'git_branch': gitBranch,
  'started_at': startedAt,
  'message_count': messageCount,
  'running': running,
  'pinned': pinned,
  'last_active_at': lastActiveAt,
};

Map<String, Object?> _snapshot({
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  int revision = 7,
  int executionGeneration = 3,
  bool running = false,
  String title = '历史会话 A',
  String model = 'deepseek-chat',
  String provider = 'deepseek',
  String approvalMode = 'smart',
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  List<Object?> queue = const [],
  String? subscriptionId,
  String epoch = 'epoch-1',
  String profile = 'default',
  int version = 1,
}) => {
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'revision': revision,
  'execution_generation': executionGeneration,
  'subscription_id': ?subscriptionId,
  'running': running,
  'info': {'model': model, 'provider': provider, 'approval_mode': approvalMode, 'title': title},
  'desktopState': {
    'epoch': epoch,
    'profile': profile,
    'session_id': sessionId,
    'stored_session_id': storedSessionId,
    'version': version,
    'state': {
      'messages': messages,
      'busy': running,
      'model': model,
      'provider': provider,
      'revision': revision,
      'executionGeneration': executionGeneration,
      'title': title,
      'prompts': prompts,
      'queue': queue,
    },
  },
};

Future<void> _waitFor(bool Function() condition, {int attempts = 40}) async {
  for (var i = 0; i < attempts; i++) {
    if (condition()) return;
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
}

void main() {
  group('HermesChatController session history', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController({bool connected = true, bool? canonical = true}) async {
      client = _FakeRuntimeClient();
      client.statusValue = HermesRuntimeStatus(
        phase: HermesRuntimePhase.running,
        connection: connected ? 'connected' : 'disconnected',
        canonical: canonical,
      );
      controller = HermesChatController(client: client);
      await controller.initialize();
      // Let initialize's background settings/catalog/model loads settle.
      await Future<void>.delayed(const Duration(milliseconds: 20));
      client.calls.clear();
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    test('loadSessions uses canonical stored picker protocol and parses rows', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [
              _row(
                'stored-1',
                title: '历史会话 A',
                preview: '预览文本',
                source: 'cli',
                model: 'deepseek-chat',
                cwd: '/root/workspace',
                gitBranch: 'main',
                startedAt: 1700000000,
                messageCount: 12,
                running: false,
                pinned: true,
                lastActiveAt: 1700000100,
              ),
              _row('stored-2', title: '历史会话 B', preview: '另一条预览'),
            ],
            'scope': 'stored',
            'next_cursor': 'cursor-2',
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();

      final requests = client.gatewayParamsFor('session.list');
      expect(requests, hasLength(2));
      final liveRequest = requests.firstWhere((params) => params['scope'] == 'live');
      expect(liveRequest, equals({'scope': 'live', 'limit': 40, 'picker': true}));
      final storedRequest = requests.firstWhere((params) => params['scope'] == 'stored');
      expect(storedRequest, equals({'scope': 'stored', 'limit': 40, 'picker': true}));
      expect(controller.sessions, hasLength(2));
      final first = controller.sessions.first;
      expect(first.id, 'stored-1');
      expect(first.sessionId, 'stored-1');
      expect(first.resolvedId, 'runtime-stored-1');
      expect(first.title, '历史会话 A');
      expect(first.preview, '预览文本');
      expect(first.source, 'cli');
      expect(first.model, 'deepseek-chat');
      expect(first.cwd, '/root/workspace');
      expect(first.gitBranch, 'main');
      expect(first.messageCount, 12);
      expect(first.running, isFalse);
      expect(first.pinned, isTrue);
      expect(first.lastActiveDateTime, isNotNull);
      expect(controller.sessionsLoaded, isTrue);
      expect(controller.sessionsError, isNull);
      expect(controller.sessionsNextCursor, 'cursor-2');
      expect(controller.sessionsQuery, '');
    });

    test('loadSessions sends query and cursor pagination and dedupes load more', () async {
      await setUpController();
      final storedRequests = <Map<String, Object?>>[];
      final liveRequests = <Map<String, Object?>>[];
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            liveRequests.add(Map<String, Object?>.from(params));
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          storedRequests.add(Map<String, Object?>.from(params));
          if (storedRequests.length == 1) {
            return {
              'sessions': [_row('a', title: 'A'), _row('b', title: 'B')],
              'scope': 'stored',
              'next_cursor': 'c1',
            };
          }
          return {
            'sessions': [_row('b', title: 'B updated'), _row('c', title: 'C')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions(query: 'abc');
      expect(liveRequests, hasLength(1));
      expect(liveRequests.single, equals({'scope': 'live', 'limit': 40, 'picker': true}));
      expect(storedRequests, hasLength(1));
      expect(storedRequests.first['scope'], 'stored');
      expect(storedRequests.first['limit'], 40);
      expect(storedRequests.first['picker'], isTrue);
      expect(storedRequests.first['query'], 'abc');
      expect(storedRequests.first.containsKey('cursor'), isFalse);
      expect(controller.sessions.map((session) => session.id).toList(), ['a', 'b']);
      expect(controller.sessionsNextCursor, 'c1');
      expect(controller.sessionsQuery, 'abc');

      await controller.loadSessions(loadMore: true);
      expect(liveRequests, hasLength(1));
      expect(storedRequests, hasLength(2));
      expect(storedRequests[1]['scope'], 'stored');
      expect(storedRequests[1]['limit'], 40);
      expect(storedRequests[1]['picker'], isTrue);
      expect(storedRequests[1]['query'], 'abc');
      expect(storedRequests[1]['cursor'], 'c1');
      expect(controller.sessions.map((session) => session.id).toList(), ['a', 'b', 'c']);
      expect(controller.sessionsNextCursor, isNull);
    });

    test('loadSessions merges live sessions ahead of stored history and dedupes ids', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list' && params['scope'] == 'live') {
          return {
            'sessions': [_row('live-1', title: '正在运行', running: true, resolvedId: 'live-1')],
            'scope': 'live',
          };
        }
        if (method == 'session.list') {
          return {
            'sessions': [_row('live-1', title: '正在运行', resolvedId: 'live-1'), _row('stored-2', title: '较早会话')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();

      expect(controller.sessions.map((session) => session.id).toList(), ['live-1', 'stored-2']);
      expect(controller.sessions.first.running, isTrue);
      expect(controller.sessions.first.title, '正在运行');
    });

    test('loadSessions falls back to local filtering on legacy gateway', () async {
      await setUpController(canonical: false);
      Map<String, Object?>? request;
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          request = Map<String, Object?>.from(params);
          return {
            'sessions': [
              _row('match', title: 'keyword session', preview: '包含 keyword 的预览'),
              _row('other', title: '无关会话', preview: '普通输出'),
            ],
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions(query: 'keyword');

      expect(request, isNotNull);
      expect(request, equals({'limit': 40}));
      expect(request!.containsKey('scope'), isFalse);
      expect(request!.containsKey('picker'), isFalse);
      expect(request!.containsKey('cursor'), isFalse);
      expect(request!.containsKey('query'), isFalse);
      expect(controller.sessions.map((session) => session.id).toList(), ['match']);
      expect(controller.sessionsNextCursor, isNull);
      expect(controller.sessionsLoaded, isTrue);
      expect(controller.sessionsError, isNull);
      expect(controller.sessionsQuery, 'keyword');
    });

    test('resumeSession applies canonical snapshot transcript and pending prompts', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-1');
          return _snapshot(
            messages: [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '你好'},
                ],
              },
              {
                'id': 'a1',
                'role': 'assistant',
                'parts': [
                  {'type': 'text', 'text': '你好！'},
                  {'type': 'reasoning', 'text': '思考'},
                ],
              },
              {
                'id': 'a2',
                'role': 'assistant',
                'parts': [
                  {
                    'type': 'tool-call',
                    'toolName': 'terminal',
                    'toolCallId': 't1',
                    'args': {'command': 'ls'},
                    'result': {'output': r'$ ls\noutput'},
                    'completedAt': 10,
                  },
                ],
              },
              {
                'id': 's1',
                'role': 'system',
                'parts': [
                  {'type': 'text', 'text': '系统提示'},
                ],
              },
              {
                'id': 'h1',
                'role': 'assistant',
                'hidden': true,
                'parts': [
                  {'type': 'text', 'text': '隐藏行'},
                ],
              },
            ],
            prompts: [
              {
                'kind': 'approval',
                'prompt_id': 'p1',
                'session_id': 'runtime-1',
                'command': 'rm -rf /tmp/x',
                'description': '删除临时文件',
                'choices': ['once', 'deny'],
                'execution_generation': 3,
              },
            ],
          );
        }
        return _defaultGateway(method, params);
      };

      final ok = await controller.resumeSession('stored-1');

      expect(ok, isTrue);
      expect(controller.sessionId, 'runtime-1');
      expect(controller.storedSessionId, 'stored-1');
      expect(controller.sessionTitle, '历史会话 A');
      expect(controller.messages.map((message) => message.role).toList(), [
        HermesChatRole.user,
        HermesChatRole.assistant,
        HermesChatRole.assistant,
        HermesChatRole.tool,
        HermesChatRole.notice,
      ]);
      expect(controller.messages[0].text, '你好');
      expect(controller.messages[1].text, '你好！');
      expect(controller.messages[2].reasoning, '思考');
      final tool = controller.messages[3];
      expect(tool.toolName, 'terminal');
      expect(tool.detail, isNotNull);
      expect(tool.detail, contains('output'));
      expect(controller.messages[4].text, '系统提示');
      expect(controller.messages.any((message) => message.text.contains('隐藏行')), isFalse);

      expect(controller.pendingPrompts, hasLength(1));
      final prompt = controller.pendingPrompts.single;
      expect(prompt.kind, HermesPromptKind.approval);
      expect(prompt.promptId, 'p1');
      expect(prompt.command, contains('rm -rf'));
      expect(prompt.description, '删除临时文件');
      expect(prompt.choices, ['once', 'deny']);
      expect(prompt.executionGeneration, 3);
      expect(controller.currentModel, 'deepseek-chat');
      expect(controller.currentProvider, 'deepseek');
      expect(controller.approvalMode, 'smart');
    });

    test('does not auto restore the most recent session on first connect', () async {
      await setUpController(connected: false);
      expect(controller.sessionId, isNull);
      client.calls.clear();

      client.statusValue = const HermesRuntimeStatus(
        phase: HermesRuntimePhase.running,
        connection: 'connected',
        canonical: true,
      );
      var mostRecentCalls = 0;
      client.onGateway = (method, params) async {
        if (method == 'session.most_recent') {
          mostRecentCalls++;
          return {'session_id': 'stored-recent'};
        }
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-recent');
          return _snapshot(
            sessionId: 'runtime-r',
            storedSessionId: 'stored-recent',
            revision: 2,
            executionGeneration: 1,
            title: '最近会话',
            messages: [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '恢复的问题'},
                ],
              },
              {
                'id': 'a1',
                'role': 'assistant',
                'parts': [
                  {'type': 'text', 'text': '恢复的回答'},
                ],
              },
            ],
          );
        }
        return _defaultGateway(method, params);
      };

      await controller.refreshStatus();
      await _waitFor(() => controller.sessionsLoaded);

      expect(mostRecentCalls, 0);
      expect(client.gatewayParamsFor('session.resume'), isEmpty);
      expect(controller.sessionId, isNull);
      expect(controller.storedSessionId, isNull);
      expect(controller.messages, isEmpty);

      // 历史会话仍可由用户显式选择恢复。
      await controller.resumeSession('stored-recent');
      expect(controller.sessionId, 'runtime-r');
      expect(controller.storedSessionId, 'stored-recent');
      expect(controller.sessionTitle, '最近会话');
      expect(controller.messages.map((message) => message.text), containsAll(['恢复的问题', '恢复的回答']));
      expect(client.gatewayParamsFor('session.resume').single['session_id'], 'stored-recent');
    });

    test('new conversation stays empty on unchanged configure reload', () async {
      await setUpController();
      await controller.send('hello');
      expect(controller.sessionId, 's1');
      await controller.runNewConversation();
      expect(controller.sessionId, isNull);
      client.calls.clear();

      client.onGateway = (method, params) async {
        return _defaultGateway(method, params);
      };

      await controller.configure(const HermesConnectionConfig());
      await _waitFor(() => client.gatewayParamsFor('model.options').isNotEmpty);
      await Future<void>.delayed(const Duration(milliseconds: 20));

      expect(controller.sessionId, isNull);
      expect(controller.storedSessionId, isNull);
    });

    test('resumeSession detaches previous viewer with tui_close and ignores its events', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          if (params['session_id'] == 'stored-old') {
            return _snapshot(
              sessionId: 'runtime-old',
              storedSessionId: 'stored-old',
              revision: 1,
              executionGeneration: 1,
              title: '旧会话',
              subscriptionId: 'sub-old',
              messages: [
                {
                  'id': 'u1',
                  'role': 'user',
                  'parts': [
                    {'type': 'text', 'text': '旧问题'},
                  ],
                },
              ],
            );
          }
          expect(params['session_id'], 'stored-new');
          return _snapshot(
            sessionId: 'runtime-new',
            storedSessionId: 'stored-new',
            revision: 2,
            executionGeneration: 1,
            title: '新会话',
            subscriptionId: 'sub-new',
            messages: [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '新问题'},
                ],
              },
            ],
          );
        }
        if (method == 'session.detach') return {'detached': true};
        return _defaultGateway(method, params);
      };

      expect(await controller.resumeSession('stored-old'), isTrue);
      expect(controller.sessionId, 'runtime-old');
      client.calls.clear();

      expect(await controller.resumeSession('stored-new'), isTrue);
      expect(controller.sessionId, 'runtime-new');
      expect(controller.storedSessionId, 'stored-new');
      expect(controller.sessionTitle, '新会话');
      expect(controller.messages.map((message) => message.text), ['新问题']);

      final detach = client.gatewayParamsFor('session.detach').single;
      expect(detach['session_id'], 'runtime-old');
      expect(detach['end_reason'], 'tui_close');
      expect(detach.containsKey('subscription_id'), isFalse);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 'runtime-old',
          'stored_session_id': 'stored-old',
          'baseVersion': 1,
          'version': 2,
          'patch': <String, Object?>{},
          'messageStart': 1,
          'messageTail': [
            {
              'id': 'a-old',
              'role': 'assistant',
              'parts': [
                {'type': 'text', 'text': '过期输出'},
              ],
            },
          ],
        },
      });
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 'runtime-new',
          'stored_session_id': 'stored-new',
          'baseVersion': 1,
          'version': 2,
          'patch': <String, Object?>{},
          'messageStart': 1,
          'messageTail': [
            {
              'id': 'a-new',
              'role': 'assistant',
              'parts': [
                {'type': 'text', 'text': '新输出'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(controller.messages.any((message) => message.text.contains('过期输出')), isFalse);
      expect(controller.messages.any((message) => message.text.contains('新输出')), isTrue);
    });

    test('renameSession uses session.title RPC for the current session', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1', title: '历史会话 A', preview: '预览文本')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-1');
          return _snapshot(messages: const [], prompts: const []);
        }
        if (method == 'session.title') {
          expect(params['session_id'], 'runtime-1');
          expect(params['title'], '新标题');
          return {'title': '新标题', 'session_key': 'stored-1'};
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(controller.sessions.single.title, '历史会话 A');
      final resumed = await controller.resumeSession('stored-1');
      expect(resumed, isTrue);
      client.calls.clear();

      final renamed = await controller.renameSession('stored-1', '新标题');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 'runtime-1',
          'stored_session_id': 'stored-1',
          'baseVersion': 1,
          'version': 2,
          'patch': {'title': '新标题'},
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      expect(renamed, isTrue);
      final requests = client.gatewayParamsFor('session.title');
      expect(requests, hasLength(1));
      expect(requests.single, equals({'session_id': 'runtime-1', 'title': '新标题'}));
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessionTitle, '新标题');
      expect(controller.sessions.single.title, '新标题');
    });

    test('renameSession surfaces session.title failure without a session.mutate fallback', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1', title: '历史会话 A', preview: '预览文本')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          return _snapshot(messages: const [], prompts: const []);
        }
        if (method == 'session.title') {
          throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'method not found', {
            'rpcCode': -32601,
            'rpcData': {'reason': 'method_not_found'},
          });
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      expect(await controller.renameSession('stored-1', '新标题'), isFalse);
      expect(client.gatewayParamsFor('session.title'), hasLength(1));
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessionActionError, isNotNull);
    });

    test('renameSession attaches with a temporary consumer, uses session.title and detaches', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-2', title: '旧标题', preview: '旧预览')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-2');
          return _snapshot(
            sessionId: 'runtime-2',
            storedSessionId: 'stored-2',
            revision: 2,
            executionGeneration: 1,
            title: '旧标题',
            subscriptionId: 'sub-2',
            messages: const [],
            prompts: const [],
          );
        }
        if (method == 'session.title') {
          expect(params['session_id'], 'runtime-2');
          expect(params['title'], '新标题');
          return {'session_id': 'runtime-2', 'title': '新标题'};
        }
        if (method == 'session.detach') return {'ok': true};
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      client.calls.clear();

      final renamed = await controller.renameSession('stored-2', '新标题');

      expect(renamed, isTrue);
      final historyMethods = client.calls
          .where((call) => call.method == 'desktop.request')
          .map((call) => call.params['method'])
          .where((method) => method == 'session.resume' || method == 'session.title' || method == 'session.detach')
          .toList();
      expect(historyMethods, ['session.resume', 'session.title', 'session.detach']);
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);

      final title = client.gatewayParamsFor('session.title').single;
      expect(title['session_id'], 'runtime-2');
      expect(title['title'], '新标题');

      final detach = client.gatewayParamsFor('session.detach').single;
      expect(detach['session_id'], 'runtime-2');
      expect(detach.containsKey('subscription_id'), isFalse);

      expect(controller.sessions.single.title, '新标题');
      expect(controller.sessionId, isNull);
      expect(controller.storedSessionId, isNull);
    });

    test('deleteSession uses session.delete on the resumed runtime id and removes row', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-keep', title: '保留会话'), _row('stored-3', title: '待删除会话')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-3');
          return _snapshot(
            sessionId: 'runtime-3',
            storedSessionId: 'stored-3',
            revision: 5,
            executionGeneration: 2,
            title: '待删除会话',
            subscriptionId: 'sub-3',
            messages: const [],
            prompts: const [],
          );
        }
        if (method == 'session.delete') {
          expect(params['session_id'], 'runtime-3');
          return {'session_id': 'runtime-3', 'deleted': true};
        }
        if (method == 'session.detach') return {'ok': true};
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-keep', 'stored-3']);
      client.calls.clear();

      final deleted = await controller.deleteSession('stored-3');

      expect(deleted, isTrue);
      final params = client.gatewayParamsFor('session.delete').single;
      expect(params, {'session_id': 'runtime-3'});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-keep']);
      expect(controller.sessionActionError, isNull);
      expect(controller.sessionBusy, isFalse);
    });

    test('resumeSession hydrates state prompts and answers batch clarify via desktop.answer', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          return _snapshot(
            revision: 3,
            executionGeneration: 3,
            messages: const [],
            prompts: [
              {
                'kind': 'approval',
                'prompt_id': 'appr-1',
                'requestId': 'srq-approval',
                'session_id': 'runtime-1',
                'command': 'rm -rf /tmp/x',
                'description': '删除临时文件',
                'choices': ['once', 'deny'],
                'execution_generation': 3,
              },
              {
                'kind': 'clarify',
                'prompt_id': 'srq-clarify',
                'requestId': 'srq-clarify',
                'session_id': 'runtime-1',
                'execution_generation': 3,
                'questions': [
                  {
                    'qid': 'q1',
                    'question': '选择分支',
                    'choices': ['main', 'dev'],
                  },
                  {'qid': 'q2', 'question': '是否继续'},
                ],
              },
            ],
          );
        }
        return _defaultGateway(method, params);
      };

      expect(await controller.resumeSession('stored-1'), isTrue);
      expect(controller.pendingPrompts, hasLength(2));

      final approval = controller.pendingPrompts.firstWhere((prompt) => prompt.kind == HermesPromptKind.approval);
      expect(approval.bridgeRequestId, 'srq-approval');
      expect(approval.promptId, 'appr-1');
      expect(approval.command, contains('rm -rf'));
      expect(approval.choices, ['once', 'deny']);

      final clarify = controller.pendingPrompts.firstWhere((prompt) => prompt.kind == HermesPromptKind.clarify);
      expect(clarify.bridgeRequestId, 'srq-clarify');
      expect(clarify.promptId, 'srq-clarify');
      expect(clarify.clarifyQids, ['q1', 'q2']);
      expect(clarify.question, contains('选择分支'));
      expect(clarify.question, contains('是否继续'));

      await controller.respondToPrompt(clarify, 'main', answers: {'q1': 'main', 'q2': 'main'});
      await controller.respondToPrompt(approval, 'once');
      final answers = client.calls.where((call) => call.method == 'desktop.answer').toList();
      expect(answers, hasLength(2));
      final clarifyArgs = answers.firstWhere((call) => call.params['requestId'] == 'srq-clarify').params;
      expect(clarifyArgs['answers'], {'q1': 'main', 'q2': 'main'});
      expect(clarifyArgs['kind'], 'clarify');
      final approvalArgs = answers.firstWhere((call) => call.params['requestId'] == 'srq-approval').params;
      expect(approvalArgs['answer'], 'once');
      expect(approvalArgs['kind'], 'approval');
    });

    test('loadSessions surfaces fielded invalid_params and validates query length', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'invalid params', {
            'rpcCode': 4001,
            'rpcData': {'reason': 'invalid_params', 'field': 'query'},
          });
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions(query: 'abc');
      expect(controller.sessionsError, isNotNull);
      expect(client.gatewayParamsFor('session.list').where((params) => params['scope'] == null), isEmpty);

      client.calls.clear();
      await controller.loadSessions(query: 'a' * 201);
      expect(controller.sessionsError, contains('200'));
      expect(client.gatewayParamsFor('session.list'), isEmpty);
    });

    test('switching sessions while a turn is running does not cancel or interrupt it', () async {
      await setUpController();
      await controller.send('hello');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 1,
            'title': '',
            'prompts': <Object?>[],
            'queue': [
              {'id': 'adm-1', 'text': '排队', 'serverStatus': 'queued'},
            ],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.turnRunning, isTrue);
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          return _snapshot(
            sessionId: 'runtime-2',
            storedSessionId: 'stored-2',
            revision: 2,
            executionGeneration: 1,
            title: '另一个会话',
            messages: [
              {
                'id': 'u2',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '另一个'},
                ],
              },
            ],
          );
        }
        return _defaultGateway(method, params);
      };
      client.calls.clear();

      final ok = await controller.resumeSession('stored-2');
      expect(ok, isTrue);
      expect(client.gatewayParamsFor('session.resume').single['session_id'], 'stored-2');
      expect(client.gatewayParamsFor('prompt.cancel'), isEmpty);
      expect(client.gatewayParamsFor('session.interrupt'), isEmpty);
    });

    test('stale resume response releases its viewer attachment', () async {
      await setUpController();
      final started = Completer<void>();
      final gate = Completer<void>();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          if (!started.isCompleted) started.complete();
          await gate.future;
          return _snapshot(
            sessionId: 'runtime-stale',
            storedSessionId: 'stored-stale',
            subscriptionId: 'sub-stale',
            messages: [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': 'stale'},
                ],
              },
            ],
          );
        }
        if (method == 'session.detach') return {'detached': true};
        return _defaultGateway(method, params);
      };

      final pending = controller.resumeSession('stored-stale');
      await started.future;
      await controller.configure(
        const HermesConnectionConfig(mode: HermesConnectionMode.remote, url: 'http://example.test:9120', username: 'user'),
        cookie: 'hermes_session_at=test',
      );
      gate.complete();
      expect(await pending, isFalse);
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final detach = client.gatewayParamsFor('session.detach');
      expect(detach, hasLength(1));
      expect(detach.single['session_id'], 'runtime-stale');
      expect(detach.single.containsKey('subscription_id'), isFalse);
      expect(controller.sessionId, isNull);
      expect(controller.messages.any((message) => message.text == 'stale'), isFalse);
    });

    test('reconnect relies on Node recovery and renders the initializing desktop.changed snapshot', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          return _snapshot(
            sessionId: 'runtime-1',
            storedSessionId: 'stored-1',
            revision: 1,
            executionGeneration: 1,
            subscriptionId: 'sub-1',
            title: '当前会话',
            messages: [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '断线前'},
                ],
              },
            ],
          );
        }
        return _defaultGateway(method, params);
      };
      expect(await controller.resumeSession('stored-1'), isTrue);
      expect(controller.sessionId, 'runtime-1');

      client.emitEvent({
        'type': 'status',
        'status': {'phase': 'running', 'connection': 'disconnected', 'canonical': true},
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(controller.status.connection, 'disconnected');
      client.calls.clear();

      client.emitEvent({
        'type': 'status',
        'status': {'phase': 'running', 'connection': 'connected', 'canonical': true},
      });
      await Future<void>.delayed(const Duration(milliseconds: 30));
      expect(client.gatewayParamsFor('session.resume'), isEmpty);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-2',
          'profile': 'default',
          'session_id': 'runtime-1',
          'stored_session_id': 'stored-1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': false,
            'model': 'deepseek-chat',
            'provider': 'deepseek',
            'revision': 2,
            'executionGeneration': 1,
            'title': '当前会话',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': '断线前'},
              ],
            },
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'text', 'text': '重连后恢复'},
              ],
            },
          ],
        },
      });
      await _waitFor(() => controller.messages.any((message) => message.text == '重连后恢复'));

      expect(controller.storedSessionId, 'stored-1');
      expect(controller.messages.map((message) => message.text), containsAll(['断线前', '重连后恢复']));
    });

    test('deleteSession failure detaches attachment and keeps rows; current delete resets conversation', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-fail', title: '失败会话'), _row('stored-current', title: '当前会话')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          if (params['session_id'] == 'stored-fail') {
            return _snapshot(
              sessionId: 'runtime-fail',
              storedSessionId: 'stored-fail',
              revision: 5,
              executionGeneration: 2,
              title: '失败会话',
              subscriptionId: 'sub-fail',
              messages: const [],
              prompts: const [],
            );
          }
          if (params['session_id'] == 'stored-current') {
            return _snapshot(
              sessionId: 'runtime-cur',
              storedSessionId: 'stored-current',
              revision: 4,
              executionGeneration: 1,
              title: '当前会话',
              subscriptionId: 'sub-cur',
              messages: [
                {
                  'id': 'u1',
                  'role': 'user',
                  'parts': [
                    {'type': 'text', 'text': '将被清除'},
                  ],
                },
                {
                  'id': 'a1',
                  'role': 'assistant',
                  'parts': [
                    {'type': 'text', 'text': '将被清除的回答'},
                  ],
                },
              ],
              prompts: const [],
            );
          }
          return _defaultGateway(method, params);
        }
        if (method == 'session.delete') {
          if (params['session_id'] == 'runtime-fail') {
            throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'session busy', {
              'rpcCode': 4009,
              'rpcData': {'reason': 'session_busy'},
            });
          }
          return {'session_id': params['session_id'], 'deleted': true};
        }
        if (method == 'session.detach') return {'ok': true};
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      client.calls.clear();

      final failed = await controller.deleteSession('stored-fail');
      expect(failed, isFalse);
      expect(controller.sessionActionError, isNotNull);
      expect(controller.sessionBusy, isFalse);
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-fail', 'stored-current']);
      final detach = client.gatewayParamsFor('session.detach').single;
      expect(detach['session_id'], 'runtime-fail');
      expect(controller.sessionId, isNull);

      final resumed = await controller.resumeSession('stored-current');
      expect(resumed, isTrue);
      expect(controller.sessionId, 'runtime-cur');
      expect(controller.storedSessionId, 'stored-current');
      expect(controller.messages.any((message) => message.text == '将被清除'), isTrue);
      client.calls.clear();

      final deleted = await controller.deleteSession('stored-current');
      expect(deleted, isTrue);
      final params = client.gatewayParamsFor('session.delete').single;
      expect(params, {'session_id': 'runtime-cur'});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessionId, isNull);
      expect(controller.storedSessionId, isNull);
      expect(controller.messages.any((message) => message.text == '将被清除'), isFalse);
      expect(controller.messages.any((message) => message.text == '将被清除的回答'), isFalse);
      expect(controller.messages, hasLength(1));
      expect(controller.messages.single.role, HermesChatRole.notice);
      expect(controller.messages.single.text, contains('会话已删除'));
      expect(controller.sessions.any((session) => session.id == 'stored-current'), isFalse);
      expect(controller.sessions.any((session) => session.id == 'stored-fail'), isTrue);
    });
  });
}
