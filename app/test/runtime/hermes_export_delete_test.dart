import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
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
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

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
    return null;
  }

  List<Map<String, Object?>> gatewayParamsFor(String gatewayMethod) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == gatewayMethod)
        (call.params['params'] as Map).cast<String, Object?>(),
  ];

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
      return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    default:
      return <Object?, Object?>{};
  }
}

Map<String, Object?> _row(String id, {String? title, bool running = false, bool pinned = false}) => {
  'id': id,
  'session_id': id,
  'resolved_id': 'runtime-$id',
  'title': title ?? '会话 $id',
  'source': 'gui',
  'started_at': 1700000000,
  'last_active_at': 1700000100,
  'message_count': 2,
  'running': running,
  'pinned': pinned,
};

Map<String, Object?> _snapshot({
  String storedId = 'stored-1',
  String runtimeId = 'runtime-1',
  String? subscriptionId,
}) => {
  'session_id': runtimeId,
  'stored_session_id': storedId,
  'revision': 3,
  'execution_generation': 1,
  'subscription_id': ?subscriptionId,
  'running': false,
  'info': {'title': '会话 $storedId', 'model': 'deepseek-chat', 'provider': 'deepseek', 'approval_mode': 'smart'},
  'desktopState': {
    'epoch': 'epoch-1',
    'profile': 'default',
    'session_id': runtimeId,
    'stored_session_id': storedId,
    'version': 1,
    'state': {
      'messages': <Object?>[],
      'busy': false,
      'model': 'deepseek-chat',
      'provider': 'deepseek',
      'revision': 3,
      'executionGeneration': 1,
      'title': '会话 $storedId',
      'prompts': <Object?>[],
      'queue': <Object?>[],
    },
  },
};

void main() {
  group('session export and idempotent delete', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController({List<Map<String, Object?>>? rows, bool canonical = true}) async {
      client = _FakeRuntimeClient();
      if (!canonical) {
        client.statusValue = const HermesRuntimeStatus(
          phase: HermesRuntimePhase.running,
          connection: 'connected',
          canonical: false,
        );
      }
      controller = HermesChatController(client: client);
      await controller.initialize();
      await Future<void>.delayed(const Duration(milliseconds: 5));
      client.calls.clear();
      if (rows != null) {
        client.onGateway = (method, params) async {
          if (method == 'session.list') {
            return {'sessions': rows, 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
          }
          return _defaultGateway(method, params);
        };
        await controller.loadSessions();
        client.calls.clear();
      }
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    test('exports the current session through session.export', () async {
      await setUpController(rows: [_row('stored-1', title: '当前会话')]);
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1', title: '当前会话')],
            'scope': params['scope'] == 'live' ? 'live' : 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') return _snapshot();
        if (method == 'session.export') {
          return {'format': 'md', 'filename': 'hermes_session_stored-1.md', 'content': '# 会话导出\n\n你好'};
        }
        return _defaultGateway(method, params);
      };
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      final exported = await controller.exportSession('stored-1');

      expect(exported, isNotNull);
      expect(exported!.format, 'md');
      expect(exported.filename, 'hermes_session_stored-1.md');
      expect(exported.content, contains('会话导出'));
      expect(client.gatewayParamsFor('session.export'), [
        {'session_id': 'runtime-1', 'format': 'md', 'redact': false},
      ]);
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessionActionError, isNull);
    });

    test('exports a non-current stored session by attaching and detaching around the RPC', () async {
      await setUpController(
        rows: [
          _row('stored-1'),
          _row('stored-2', title: '旧会话'),
        ],
      );
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1'), _row('stored-2', title: '旧会话')],
            'scope': params['scope'] == 'live' ? 'live' : 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          if (params['session_id'] == 'stored-2') {
            return _snapshot(storedId: 'stored-2', runtimeId: 'runtime-2', subscriptionId: 'sub-2');
          }
          return _snapshot();
        }
        if (method == 'session.export') {
          return {'format': 'md', 'filename': 'hermes_session_stored-2.md', 'content': '导出的内容'};
        }
        if (method == 'session.detach') return {'ok': true};
        return _defaultGateway(method, params);
      };
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      final exported = await controller.exportSession('stored-2', format: 'md', redact: true);

      expect(exported, isNotNull);
      expect(exported!.content, '导出的内容');
      final historyMethods = [
        for (final call in client.calls)
          if (call.method == 'desktop.request' &&
              const {'session.resume', 'session.export', 'session.detach'}.contains(call.params['method']))
            call.params['method'],
      ];
      expect(historyMethods, ['session.resume', 'session.export', 'session.detach']);
      expect(client.gatewayParamsFor('session.export').single, {
        'session_id': 'runtime-2',
        'format': 'md',
        'redact': true,
      });
      expect(client.gatewayParamsFor('session.detach').single, {'session_id': 'runtime-2'});
    });

    test('export failure and draft/legacy cases surface an error and return null', () async {
      await setUpController();
      expect(controller.hasProvisionalSession, isTrue);
      expect(await controller.exportSession(''), isNull);
      expect(controller.sessionActionError, contains('当前还没有会话'));
      expect(client.gatewayParamsFor('session.export'), isEmpty);
    });

    test('delete treats not_found as already deleted for a current session', () async {
      await setUpController(rows: [_row('stored-1', title: '即将消失')]);
      var deleting = false;
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1', title: '即将消失')],
            'scope': params['scope'] == 'live' ? 'live' : 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          return _snapshot();
        }
        if (method == 'session.delete') {
          if (deleting) {
            throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'not found', {
              'rpcCode': 4001,
              'rpcData': {'reason': 'not_found'},
            });
          }
          return {'deleted': true};
        }
        return _defaultGateway(method, params);
      };
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();
      deleting = true;

      final deleted = await controller.deleteSession('stored-1');

      expect(deleted, isTrue);
      expect(controller.sessionActionError, isNull);
      expect(controller.sessions, isEmpty);
      expect(controller.hasProvisionalSession, isTrue);
      expect(controller.messages.single.text, '会话已删除');
    });

    test('delete treats not_found as already deleted for a non-current row', () async {
      await setUpController(
        rows: [
          _row('stored-1'),
          _row('stored-2', title: '幽灵会话'),
        ],
      );
      client.onGateway = (method, params) async {
        if (method == 'session.list') {
          return {
            'sessions': [_row('stored-1'), _row('stored-2', title: '幽灵会话')],
            'scope': params['scope'] == 'live' ? 'live' : 'stored',
            'next_cursor': null,
          };
        }
        if (method == 'session.resume') {
          if (params['session_id'] == 'stored-2') {
            throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'session not found', {
              'rpcCode': 4007,
              'rpcData': {'reason': 'not_found'},
            });
          }
          return _snapshot();
        }
        return _defaultGateway(method, params);
      };
      expect(await controller.resumeSession('stored-1'), isTrue);
      client.calls.clear();

      expect(await controller.deleteSession('stored-2'), isTrue);
      expect(controller.sessionActionError, isNull);
      expect(controller.sessions.map((row) => row.id), ['stored-1']);
      expect(controller.sessionId, 'runtime-1');
    });

    test('delete refuses a non-current running row before touching the gateway', () async {
      await setUpController(
        rows: [
          _row('stored-1'),
          _row('stored-2', title: '运行中', running: true),
        ],
      );

      final deleted = await controller.deleteSession('stored-2');

      expect(deleted, isFalse);
      expect(controller.sessionActionError, contains('会话正在运行'));
      expect(client.gatewayParamsFor('session.resume'), isEmpty);
      expect(client.gatewayParamsFor('session.mutate'), isEmpty);
      expect(controller.sessions.map((row) => row.id), contains('stored-2'));
    });

    test('export rejects legacy gateways', () async {
      await setUpController(canonical: false);

      final exported = await controller.exportSession('stored-1');

      expect(exported, isNull);
      expect(controller.sessionActionError, contains('不支持导出会话'));
      expect(client.gatewayParamsFor('session.export'), isEmpty);
    });
  });
}
