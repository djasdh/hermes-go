import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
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
      final gatewayParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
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

  List<String> gatewayMethods() => [
    for (final call in calls)
      if (call.method == 'desktop.request') call.params['method'] as String? ?? '',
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
      return {'value': '0'};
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
        'desktopState': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'version': 1,
          'state': {
            'messages': <Object?>[],
            'busy': false,
            'model': 'deepseek/deepseek-chat',
            'provider': 'auto',
            'revision': 0,
            'executionGeneration': 0,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
        },
      };
    case 'session.resume':
    case 'session.detach':
      return <Object?, Object?>{};
    case 'prompt.submit':
      return {'status': 'streaming', 'revision': 1, 'execution_generation': 1};
    case 'prompt.cancel':
      return {'status': 'cancelled'};
    case 'prompt.receipt':
      return {'status': 'terminal', 'outcome': 'completed'};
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

Map<Object?, Object?> _textMessage(String id, String role, String text) => {
  'id': id,
  'role': role,
  'parts': [
    {'type': 'text', 'text': text},
  ],
};

Future<void> _waitFor(bool Function() condition, {int attempts = 60}) async {
  for (var i = 0; i < attempts; i++) {
    if (condition()) return;
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
}

final _tinyPng = base64Decode(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
);

Map<Object?, Object?> _sessionUpdatedEvent({required String sessionId, required Map<String, Object?> payload}) => {
  'type': 'bridge',
  'event': 'gateway.event',
  'data': {
    'type': 'session.updated',
    'session_id': sessionId,
    'payload': {'session_id': sessionId, ...payload},
  },
};

void main() {
  group('HermesChatController advanced history', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController() async {
      client = _FakeRuntimeClient();
      controller = HermesChatController(client: client);
      await controller.initialize();
      // Let initialize's background settings/catalog/model/session loads settle.
      await Future<void>.delayed(const Duration(milliseconds: 20));
      client.calls.clear();
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    test('canonical loadSessions filters live rows with picker query while stored params carry query', () async {
      await setUpController();
      final storedRequests = <Map<String, Object?>>[];
      final liveWithId = _row('live-needle', title: '普通标题二', resolvedId: 'res-c');
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {
              'sessions': [
                _row(
                  'live-hidden',
                  title: '普通标题',
                  preview: 'needle in preview',
                  source: 'needle-source',
                  model: 'needle-model',
                  cwd: '/needle/path',
                  gitBranch: 'needle-branch',
                  resolvedId: 'res-a',
                ),
                _row('live-title', title: 'Needle Tips', resolvedId: 'res-b'),
                liveWithId,
              ],
              'scope': 'live',
            };
          }
          storedRequests.add(Map<String, Object?>.from(params));
          return {
            'sessions': [_row('stored-1', title: 'Stored Needle', resolvedId: 'runtime-stored-1')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions(query: 'needle');

      expect(storedRequests, hasLength(1));
      expect(storedRequests.single['scope'], 'stored');
      expect(storedRequests.single['limit'], 40);
      expect(storedRequests.single['picker'], isTrue);
      expect(storedRequests.single['query'], 'needle');
      expect(controller.sessions.map((session) => session.id).toList(), ['live-title', 'live-needle', 'stored-1']);
      expect(controller.sessions.any((session) => session.id == 'live-hidden'), isFalse);
      expect(controller.sessionsQuery, 'needle');
      expect(controller.sessionsError, isNull);
    });

    test('loadSessions recovers from a stale cursor by reloading the first page', () async {
      await setUpController();
      final storedRequests = <Map<String, Object?>>[];
      var freshStoredCalls = 0;
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          storedRequests.add(Map<String, Object?>.from(params));
          if (params.containsKey('cursor')) {
            expect(params['cursor'], 'cur-2');
            throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'invalid_params', {
              'rpcCode': 4001,
              'rpcData': {'reason': 'invalid_params', 'field': 'cursor'},
            });
          }
          freshStoredCalls++;
          if (freshStoredCalls == 1) {
            return {
              'sessions': [_row('stored-1', title: '第一页')],
              'scope': 'stored',
              'next_cursor': 'cur-2',
            };
          }
          return {
            'sessions': [_row('stored-new', title: '刷新后的第一页')],
            'scope': 'stored',
            'next_cursor': 'cur-9',
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-1']);
      expect(controller.sessionsNextCursor, 'cur-2');
      storedRequests.clear();

      await controller.loadSessions(loadMore: true);

      expect(storedRequests, hasLength(2));
      expect(storedRequests[0]['cursor'], 'cur-2');
      expect(storedRequests[1].containsKey('cursor'), isFalse);
      expect(storedRequests[1]['scope'], 'stored');
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-new']);
      expect(controller.sessionsNextCursor, 'cur-9');
      expect(controller.sessionsError, isNull);
      expect(controller.sessionsLoading, isFalse);
      expect(controller.sessionsLoaded, isTrue);
    });

    test('pinned stored rows sort first after load', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [
              _row('stored-normal', title: '普通会话', resolvedId: 'runtime-stored-normal'),
              _row('stored-pinned', title: '置顶会话', pinned: true, resolvedId: 'runtime-stored-pinned'),
            ],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();

      expect(controller.sessions.map((session) => session.id).toList(), ['stored-pinned', 'stored-normal']);
      expect(controller.sessions.first.pinned, isTrue);
    });

    test('setSessionPinned on the current session uses session.sidebar without CAS fences', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [
              _row('stored-2', title: '会话二', resolvedId: 'runtime-stored-2'),
              _row('stored-1', title: '会话一', resolvedId: 'runtime-1'),
            ],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-1');
          return _snapshot(
            sessionId: 'runtime-1',
            storedSessionId: 'stored-1',
            revision: 7,
            executionGeneration: 3,
            title: '会话一',
            subscriptionId: 'sub-1',
            messages: const [],
            prompts: const [],
          );
        }
        if (method == 'session.sidebar') {
          return {'session_id': 'runtime-1', 'pinned': params['pinned'] == true};
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(controller.sessions.map((session) => session.id).toList(), ['stored-2', 'stored-1']);
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      final pinned = await controller.setSessionPinned('stored-1', true);

      expect(pinned, isTrue);
      final sidebar = client.gatewayParamsFor('session.sidebar').single;
      expect(sidebar, {'session_id': 'runtime-1', 'pinned': true});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessions.first.id, 'stored-1');
      expect(controller.sessions.first.pinned, isTrue);

      client.calls.clear();
      final unpinned = await controller.setSessionPinned('stored-1', false);

      expect(unpinned, isTrue);
      final unpinSidebar = client.gatewayParamsFor('session.sidebar').single;
      expect(unpinSidebar, {'session_id': 'runtime-1', 'pinned': false});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      final row = controller.sessions.firstWhere((session) => session.id == 'stored-1');
      expect(row.pinned, isFalse);
    });

    test('setSessionPinned on a non-current stored row resumes, uses session.sidebar and detaches', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [_row('stored-2', title: '旧标题', resolvedId: 'runtime-2')],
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
        if (method == 'session.sidebar') {
          return {'session_id': 'runtime-2', 'pinned': params['pinned'] == true};
        }
        if (method == 'session.detach') return {'ok': true};
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      client.calls.clear();

      final pinned = await controller.setSessionPinned('stored-2', true);

      expect(pinned, isTrue);
      expect(
        client
            .gatewayMethods()
            .where((method) => method == 'session.resume' || method == 'session.sidebar' || method == 'session.detach')
            .toList(),
        ['session.resume', 'session.sidebar', 'session.detach'],
      );
      final sidebar = client.gatewayParamsFor('session.sidebar').single;
      expect(sidebar, {'session_id': 'runtime-2', 'pinned': true});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      final detach = client.gatewayParamsFor('session.detach').single;
      expect(detach, {'session_id': 'runtime-2'});
      expect(controller.sessions.single.pinned, isTrue);
      expect(controller.sessionId, isNull);
    });

    test('gateway.event session.updated is ignored while desktop.changed updates the active session', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [
              _row('stored-1', title: '会话一', resolvedId: 'runtime-1'),
              _row('stored-2', title: '旧标题', resolvedId: 'runtime-2'),
            ],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          return _snapshot(
            sessionId: 'runtime-1',
            storedSessionId: 'stored-1',
            revision: 7,
            executionGeneration: 3,
            title: '当前标题',
            subscriptionId: 'sub-1',
            messages: const [
              {
                'id': 'u1',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '当前消息'},
                ],
              },
            ],
            prompts: const [],
          );
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(await controller.resumeSession('stored-1'), isTrue);

      client.emitEvent(
        _sessionUpdatedEvent(
          sessionId: 'runtime-2',
          payload: {'operation': 'sidebar', 'revision': 5, 'title': '远处改名', 'pinned': true},
        ),
      );
      client.emitEvent(
        _sessionUpdatedEvent(
          sessionId: 'runtime-1',
          payload: {'operation': 'sidebar', 'revision': 8, 'title': '旧事件标题', 'pinned': true},
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 20));

      expect(controller.sessions.firstWhere((row) => row.id == 'stored-2').title, '旧标题');
      expect(controller.sessionTitle, '当前标题');
      expect(controller.sessionId, 'runtime-1');
      expect(controller.messages.single.text, '当前消息');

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
          'patch': {'title': '新标题', 'revision': 8},
        },
      });
      await _waitFor(() => controller.sessionTitle == '新标题');
      expect(controller.sessionTitle, '新标题');
      expect(controller.sessions.firstWhere((row) => row.id == 'stored-1').title, '新标题');
      expect(controller.messages.single.text, '当前消息');
    });

    test('desktop.changed versions are monotonic and update the mutation fence', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [_row('stored-1', title: '原标题', resolvedId: 'runtime-1')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          return _snapshot(
            sessionId: 'runtime-1',
            storedSessionId: 'stored-1',
            revision: 7,
            executionGeneration: 3,
            title: '原标题',
            subscriptionId: 'sub-1',
            messages: const [],
            prompts: const [],
          );
        }
        if (method == 'session.sidebar') {
          return {'session_id': 'runtime-1', 'pinned': params['pinned'] == true};
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(await controller.resumeSession('stored-1'), isTrue);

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
          'patch': {'title': '新标题', 'revision': 8},
        },
      });
      await _waitFor(() => controller.sessionTitle == '新标题');
      expect(controller.sessionTitle, '新标题');
      final updatedRow = controller.sessions.firstWhere((session) => session.id == 'stored-1');
      expect(updatedRow.title, '新标题');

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
          'patch': {'title': 'old', 'revision': 6},
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(controller.sessionTitle, '新标题');
      final rowAfter = controller.sessions.firstWhere((session) => session.id == 'stored-1');
      expect(rowAfter.title, '新标题');

      client.calls.clear();
      final pinned = await controller.setSessionPinned('stored-1', false);
      expect(pinned, isTrue);
      final sidebar = client.gatewayParamsFor('session.sidebar').single;
      expect(sidebar, {'session_id': 'runtime-1', 'pinned': false});
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
    });

    test('renameProvisionalSession creates the session and uses session.title', () async {
      await setUpController();
      await controller.runNewConversation();
      expect(controller.hasProvisionalSession, isTrue);
      expect(controller.provisionalTitle, '新会话');

      client.onGateway = (method, params) async {
        if (method == 'session.create') {
          return {
            'session_id': 'runtime-draft',
            'stored_session_id': 'stored-draft',
            'revision': 0,
            'execution_generation': 0,
            'info': {'model': 'deepseek/deepseek-chat', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
          };
        }
        if (method == 'session.title') {
          expect(params['session_id'], 'runtime-draft');
          expect(params['title'], '草稿标题');
          return {'session_id': 'runtime-draft', 'title': '草稿标题', 'revision': 1};
        }
        if (method == 'session.mutate') {
          return {
            'session_id': 'runtime-draft',
            'revision': 1,
            'execution_generation': 0,
            'operation': params['operation'],
            'title': '草稿标题',
          };
        }
        return _defaultGateway(method, params);
      };

      final renamed = await controller.renameProvisionalSession('草稿标题');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-draft',
          'profile': 'default',
          'session_id': 'runtime-draft',
          'stored_session_id': 'stored-draft',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': false,
            'model': 'deepseek/deepseek-chat',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 0,
            'title': '草稿标题',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      expect(renamed, isTrue);
      expect(
        client.gatewayMethods().where((method) => method == 'session.create' || method == 'session.title').toList(),
        ['session.create', 'session.title'],
      );
      final titleCall = client.gatewayParamsFor('session.title').single;
      expect(titleCall['session_id'], 'runtime-draft');
      expect(titleCall['title'], '草稿标题');
      expect(client.gatewayParamsFor('session.mutate').where((params) => params['operation'] == 'rename'), isEmpty);
      expect(controller.hasProvisionalSession, isFalse);
      expect(controller.sessionId, 'runtime-draft');
      expect(controller.storedSessionId, 'stored-draft');
      expect(controller.sessionTitle, '草稿标题');
      expect(controller.sessions.any((row) => row.title == '草稿标题' && controller.isCurrentSession(row)), isTrue);
    });

    test('renameProvisionalSession surfaces session.title failure without session.mutate fallback', () async {
      await setUpController();
      await controller.runNewConversation();
      expect(controller.hasProvisionalSession, isTrue);

      client.onGateway = (method, params) async {
        if (method == 'session.create') {
          return {
            'session_id': 'runtime-fb',
            'stored_session_id': 'stored-fb',
            'revision': 0,
            'execution_generation': 0,
            'info': {'model': 'deepseek/deepseek-chat', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
          };
        }
        if (method == 'session.title') {
          throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'method not found', {
            'rpcCode': -32601,
            'rpcData': {'reason': 'method_not_found'},
          });
        }
        return _defaultGateway(method, params);
      };

      final renamed = await controller.renameProvisionalSession('回退标题');

      expect(renamed, isFalse);
      expect(client.gatewayParamsFor('session.title'), hasLength(1));
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessionActionError, isNotNull);
      expect(controller.hasProvisionalSession, isFalse);
      expect(controller.sessionId, 'runtime-fb');
    });

    test('renameSession for an active persisted session prefers session.title', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          if (params['scope'] == 'live') {
            return {'sessions': <Object?>[], 'scope': 'live'};
          }
          return {
            'sessions': [_row('stored-1', title: '旧标题', resolvedId: 'runtime-1')],
            'scope': 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          return _snapshot(
            sessionId: 'runtime-1',
            storedSessionId: 'stored-1',
            revision: 7,
            executionGeneration: 3,
            title: '旧标题',
            subscriptionId: 'sub-1',
            messages: const [],
            prompts: const [],
          );
        }
        if (method == 'session.title') {
          return {'session_id': 'runtime-1', 'title': params['title'], 'revision': 8};
        }
        if (method == 'session.mutate') {
          return {
            'session_id': 'runtime-1',
            'revision': 8,
            'execution_generation': 3,
            'operation': params['operation'],
            'title': '新名字',
          };
        }
        return _defaultGateway(method, params);
      };

      await controller.loadSessions();
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      final renamed = await controller.renameSession('stored-1', '新名字');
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
          'patch': {'title': '新名字'},
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      expect(renamed, isTrue);
      final titleCall = client.gatewayParamsFor('session.title').single;
      expect(titleCall['session_id'], 'runtime-1');
      expect(titleCall['title'], '新名字');
      expect(client.gatewayParamsFor('session.mutate').where((params) => params['operation'] == 'rename'), isEmpty);
      expect(controller.sessionTitle, '新名字');
      expect(controller.sessions.single.title, '新名字');
    });

    test('queueMessage sends prompt.submit and renders queue only from desktop.changed state', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'prompt.submit') {
          if (params['queued'] == true) {
            return {'status': 'queued', 'admission_id': 'adm-1'};
          }
          return {'status': 'streaming', 'revision': 1, 'execution_generation': 1};
        }
        return _defaultGateway(method, params);
      };

      await controller.send('first');
      expect(controller.sessionId, 's1');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 1,
          'version': 2,
          'patch': {'busy': true, 'revision': 1, 'executionGeneration': 1},
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u-first',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': 'first'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.turnRunning, isTrue);

      await controller.queueMessage('second');

      final submit = client.gatewayParamsFor('prompt.submit').last;
      expect(submit['session_id'], 's1');
      expect(submit['text'], 'second');
      expect(submit['queued'], isTrue);
      expect(submit.containsKey('submission_id'), isFalse);
      expect(submit.containsKey('input_id'), isFalse);
      expect(controller.queuedPrompts, isEmpty);
      expect(controller.messages.where((m) => m.text == 'second'), isEmpty);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 2,
          'version': 3,
          'patch': {
            'revision': 2,
            'executionGeneration': 1,
            'queue': [
              {'id': 'adm-1', 'text': 'second', 'serverStatus': 'queued'},
            ],
          },
          'messageStart': 1,
          'messageTail': [_textMessage('user-queued-s1', 'user', 'second')],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.queuedPrompts.map((item) => item.admissionId).toList(), ['adm-1']);
      final prompt = controller.queuedPrompts.single;
      expect(prompt.text, 'second');
      expect(prompt.status, 'queued');
      var bubbles = controller.messages.where(
        (message) => message.role == HermesChatRole.user && message.text == 'second',
      );
      expect(bubbles, hasLength(1));
      expect(bubbles.single.queued, isTrue);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 3,
          'version': 4,
          'patch': {'revision': 3, 'executionGeneration': 1, 'queue': <Object?>[]},
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u-first',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': 'first'},
              ],
            },
            {
              'id': 'u-second',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': 'second'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      expect(controller.queuedPrompts, isEmpty);
      bubbles = controller.messages.where((message) => message.role == HermesChatRole.user && message.text == 'second');
      expect(bubbles, hasLength(1));
      expect(bubbles.single.queued, isFalse);
      expect(client.gatewayParamsFor('prompt.receipt'), isEmpty);
    });

    test('cancelQueuedPrompt sends prompt.cancel and waits for desktop.changed to remove the row', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'prompt.submit') {
          if (params['queued'] == true) {
            return {'status': 'queued', 'admission_id': 'adm-cancel'};
          }
          return {'status': 'streaming', 'revision': 1, 'execution_generation': 1};
        }
        if (method == 'prompt.cancel') {
          return {'cancelled': true};
        }
        return _defaultGateway(method, params);
      };

      await controller.send('first');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 1,
          'version': 2,
          'patch': {'busy': true, 'revision': 1, 'executionGeneration': 1},
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u-first',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': 'first'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      await controller.queueMessage('second');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 2,
          'version': 3,
          'patch': {
            'queue': [
              {'id': 'adm-cancel', 'text': 'second', 'serverStatus': 'queued'},
            ],
          },
          'messageStart': 1,
          'messageTail': [_textMessage('user-queued-s1', 'user', 'second')],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.queuedPrompts, hasLength(1));
      expect(controller.messages.any((message) => message.text == 'second'), isTrue);

      final cancelled = await controller.cancelQueuedPrompt(controller.queuedPrompts.single);

      expect(cancelled, isTrue);
      final cancel = client.gatewayParamsFor('prompt.cancel').single;
      expect(cancel['session_id'], 's1');
      expect(cancel['admission_id'], 'adm-cancel');
      // Dart never edits the Desktop queue locally; Node publishes the removal.
      expect(controller.queuedPrompts, hasLength(1));
      expect(controller.messages.any((message) => message.text == 'second'), isTrue);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 3,
          'version': 4,
          'patch': {'queue': <Object?>[]},
          'messageStart': 0,
          'messageTail': [_textMessage('u-first', 'user', 'first')],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.queuedPrompts, isEmpty);
      expect(controller.messages.any((message) => message.text == 'second'), isFalse);
      expect(controller.messages.any((message) => message.text == 'first'), isTrue);
      expect(controller.isCancellingQueued('adm-cancel'), isFalse);
    });

    test('resume snapshot queue restores queued prompts and bubbles', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'session.resume') {
          expect(params['session_id'], 'stored-pending');
          return _snapshot(
            sessionId: 'runtime-p',
            storedSessionId: 'stored-pending',
            revision: 3,
            executionGeneration: 1,
            title: '恢复会话',
            subscriptionId: 'sub-p',
            messages: const [
              {
                'id': 'user-queued-runtime-p',
                'role': 'user',
                'parts': [
                  {'type': 'text', 'text': '恢复的排队'},
                ],
              },
            ],
            prompts: const [],
            queue: const [
              {'id': 'adm-2', 'text': '恢复的排队', 'serverStatus': 'queued'},
            ],
          );
        }
        return _defaultGateway(method, params);
      };

      final resumed = await controller.resumeSession('stored-pending');

      expect(resumed, isTrue);
      expect(controller.queuedPrompts, hasLength(1));
      final prompt = controller.queuedPrompts.single;
      expect(prompt.admissionId, 'adm-2');
      expect(prompt.text, '恢复的排队');
      expect(prompt.status, 'queued');
      final bubble = controller.messages.single;
      expect(bubble.role, HermesChatRole.user);
      expect(bubble.text, '恢复的排队');
      expect(bubble.queued, isTrue);
    });

    test('queueMessage with a pending image uploads bytes and includes attachments', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'image.attach_bytes') {
          return {
            'attached': true,
            'path': '/root/.hermes/cache/images/q_1.png',
            'mime': 'image/png',
            'name': 'q_1.png',
            'count': 1,
          };
        }
        if (method == 'prompt.submit') {
          if (params['queued'] == true) {
            return {'status': 'queued', 'admission_id': 'adm-img'};
          }
          return {'status': 'streaming', 'revision': 1, 'execution_generation': 1};
        }
        return _defaultGateway(method, params);
      };

      await controller.send('first');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 1,
          'version': 2,
          'patch': {'busy': true, 'revision': 1, 'executionGeneration': 1},
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.turnRunning, isTrue);
      expect(controller.addPendingImage(name: 'photo.heic', bytes: Uint8List.fromList(_tinyPng)), isNull);
      expect(controller.pendingImages, hasLength(1));

      await controller.queueMessage('看图', display: '展示文本');

      final attach = client.gatewayParamsFor('image.attach_bytes').single;
      expect(attach['session_id'], 's1');
      expect(attach['filename'], 'photo.png');
      expect(base64Decode(attach['content_base64'] as String), _tinyPng);
      final submit = client.gatewayParamsFor('prompt.submit').lastWhere((params) => params['queued'] == true);
      expect(submit['session_id'], 's1');
      expect(submit['text'], '看图');
      expect(submit['attachments'], [
        {'path': '/root/.hermes/cache/images/q_1.png', 'mime': 'image/png'},
      ]);
      expect(submit.containsKey('submission_id'), isFalse);
      expect(client.calls.last.params['display'], '展示文本');
      expect(controller.pendingImages, isEmpty);
      expect(controller.sendingImages, isFalse);
      expect(controller.queuedPrompts, isEmpty);

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-create',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 2,
          'version': 3,
          'patch': {
            'queue': [
              {'id': 'adm-img', 'text': '看图', 'displayText': '展示文本', 'serverStatus': 'queued'},
            ],
          },
          'messageStart': 0,
          'messageTail': [_textMessage('user-queued-s1', 'user', '展示文本')],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.queuedPrompts.single.admissionId, 'adm-img');
      expect(controller.queuedPrompts.single.displayText, '展示文本');
      final bubble = controller.messages.lastWhere(
        (message) => message.role == HermesChatRole.user && message.text == '展示文本',
      );
      expect(bubble.queued, isTrue);
    });
  });
}
