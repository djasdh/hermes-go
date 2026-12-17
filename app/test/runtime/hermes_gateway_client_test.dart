import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_gateway_client.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_FakeCall>[];
  Future<Object?> Function(String method, Map<String, Object?> params)? onBridge;

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_FakeCall(method, safe));
    final handler = onBridge;
    if (handler != null) return handler(method, safe);
    return null;
  }

  void emit(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

void main() {
  group('HermesGatewayClient', () {
    late _FakeRuntimeClient runtime;
    late HermesGatewayClient gateway;

    setUp(() {
      runtime = _FakeRuntimeClient();
      gateway = HermesGatewayClient(client: runtime);
    });

    tearDown(() async {
      gateway.dispose();
      await runtime.close();
    });

    test('call forwards method/params and normalizes map, scalar and empty results', () async {
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request') {
          if (params['method'] == 'session.list') return {'sessions': <Object?>[]};
          if (params['method'] == 'ping') return {'pong': true};
          if (params['method'] == 'scalar') return 42;
          if (params['method'] == 'nothing') return null;
        }
        return null;
      };

      expect(await gateway.call('session.list', {'limit': 5}), {'sessions': <Object?>[]});
      expect(await gateway.call('ping'), {'pong': true});
      expect(await gateway.call('scalar'), {'value': 42});
      expect(await gateway.call('nothing'), isEmpty);

      final getCall = runtime.calls.first;
      expect(getCall.method, 'gateway.request');
      expect(getCall.params, {
        'method': 'session.list',
        'params': {'limit': 5},
      });
      final pingCall = runtime.calls[1];
      expect(pingCall.params['params'], const <String, Object?>{});
    });

    test('callRaw passes timeout and rejects empty method names', () async {
      runtime.onBridge = (method, params) async => {'ok': true};
      final raw = await gateway.callRaw('session.list', const {'scope': 'live'}, const Duration(seconds: 7));
      expect(raw, {'ok': true});
      expect(runtime.calls.single.params['timeoutMs'], 7000);

      await expectLater(
        gateway.callRaw('   '),
        throwsA(isA<HermesRuntimeException>().having((e) => e.code, 'code', 'INVALID_PARAMS')),
      );
      expect(runtime.calls, hasLength(1));
    });

    test('respond and respondError map onto gateway.respond', () async {
      await gateway.respond('srq-1', {'choice': 'once'});
      await gateway.respondError('srq-2', 'boom', code: -32001);

      expect(runtime.calls[0].params, {
        'requestId': 'srq-1',
        'result': {'choice': 'once'},
      });
      expect(runtime.calls[1].params, {
        'requestId': 'srq-2',
        'error': {'code': -32001, 'message': 'boom'},
      });
    });

    test('notifications stream parses gateway.event envelopes', () async {
      final received = <HermesGatewayNotification>[];
      final sub = gateway.notifications.listen(received.add);
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {
          'type': 'message.delta',
          'session_id': 'runtime-1',
          'execution_generation': 3,
          'payload': {'text': 'hello'},
        },
      });
      runtime.emit({'type': 'bridge', 'event': 'connection.state', 'data': {'state': 'connected'}});
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'custom.unknown', 'payload': <String, Object?>{}},
      });
      await Future<void>.delayed(Duration.zero);
      await sub.cancel();

      expect(received, hasLength(2));
      final delta = received.first;
      expect(delta.type, 'message.delta');
      expect(delta.payload['text'], 'hello');
      expect(delta.sessionId, 'runtime-1');
      expect(delta.executionGeneration, 3);
      expect(delta.isKnown, isTrue);
      expect(delta.contract?.payloadFields, contains('text'));
      expect(received.last.type, 'custom.unknown');
      expect(received.last.isKnown, isFalse);
    });

    test('serverRequests stream parses gateway.server_request envelopes', () async {
      final received = <HermesGatewayServerRequest>[];
      final sub = gateway.serverRequests.listen(received.add);
      runtime.emit({'type': 'bridge', 'event': 'gateway.event', 'data': {'type': 'message.start'}});
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.server_request',
        'data': {
          'requestId': 'srq-9',
          'method': 'approval',
          'execution_generation': 2,
          'params': {'command': 'rm -rf /tmp/x'},
        },
      });
      await Future<void>.delayed(Duration.zero);
      await sub.cancel();

      expect(received, hasLength(1));
      expect(received.single.requestId, 'srq-9');
      expect(received.single.method, 'approval');
      expect(received.single.params['command'], 'rm -rf /tmp/x');
      expect(received.single.executionGeneration, 2);
      expect(received.single.isKnown, isTrue);
    });

    test('describe caches capabilities, refreshes and tolerates legacy gateways', () async {
      var calls = 0;
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          calls++;
          return {
            'instance_id': 'i-1',
            'profile_id': 'p-1',
            'authority_epoch': 1,
            'capabilities': ['session.export', 'plugin-rpc-v1'],
            'session_create': <String, Object?>{},
          };
        }
        return null;
      };

      final described = await gateway.describe();
      expect(described?['instance_id'], 'i-1');
      expect(await gateway.capabilities(), ['session.export', 'plugin-rpc-v1']);
      expect(await gateway.supports('plugin-rpc-v1'), isTrue);
      expect(await gateway.supports('missing'), isFalse);
      expect(calls, 1);

      await gateway.describe(refresh: true);
      expect(calls, 2);
      gateway.resetCapabilities();
      await gateway.capabilities();
      expect(calls, 3);

      runtime.onBridge = (method, params) async {
        throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'unknown method: runtime.describe', {
          'rpcCode': -32601,
        });
      };
      gateway.resetCapabilities();
      expect(await gateway.describe(), isNull);
      expect(await gateway.capabilities(), isEmpty);
      expect(await gateway.supports('plugin-rpc-v1'), isFalse);
    });

    test('legacy gateway negative describe result is cached until reset', () async {
      var calls = 0;
      runtime.onBridge = (method, params) async {
        calls++;
        throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'unknown method: runtime.describe', {
          'rpcCode': -32601,
        });
      };

      expect(await gateway.describe(), isNull);
      expect(await gateway.capabilities(), isEmpty);
      expect(await gateway.supports('plugin-rpc-v1'), isFalse);
      expect(calls, 1, reason: 'a legacy gateway should not be probed on every capability check');

      gateway.resetCapabilities();
      expect(await gateway.describe(), isNull);
      expect(calls, 2);
    });

    test('reset during an in-flight describe cannot let the stale result repopulate the cache', () async {
      final pending = <Completer<Object?>>[];
      runtime.onBridge = (method, params) {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          final completer = Completer<Object?>();
          pending.add(completer);
          return completer.future;
        }
        return Future<Object?>.value(null);
      };

      final stale = gateway.describe();
      expect(pending, hasLength(1));
      gateway.resetCapabilities();
      final fresh = gateway.describe();
      expect(pending, hasLength(2));

      pending[1].complete({'capabilities': ['fresh-cap']});
      expect((await fresh)?['capabilities'], ['fresh-cap']);
      pending[0].complete({'capabilities': ['stale-cap']});
      expect((await stale)?['capabilities'], ['stale-cap']);

      expect(await gateway.capabilities(), ['fresh-cap']);
      expect(pending, hasLength(2), reason: 'the fresh result should still be cached');
    });

    test('newer refresh wins over an older out-of-order refresh response', () async {
      final pending = <Completer<Object?>>[];
      runtime.onBridge = (method, params) {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          final completer = Completer<Object?>();
          pending.add(completer);
          return completer.future;
        }
        return Future<Object?>.value(null);
      };

      final first = gateway.describe();
      pending[0].complete({'capabilities': ['v1']});
      await first;

      final olderRefresh = gateway.describe(refresh: true);
      final newerRefresh = gateway.describe(refresh: true);
      expect(pending, hasLength(3));

      pending[2].complete({'capabilities': ['v3']});
      expect((await newerRefresh)?['capabilities'], ['v3']);
      pending[1].complete({'capabilities': ['v2']});
      await olderRefresh;

      expect(await gateway.capabilities(), ['v3']);
      expect(pending, hasLength(3));
    });

    test('reconnect and connection switch invalidate cached capabilities automatically', () async {
      var calls = 0;
      var capabilities = <String>['v1'];
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          calls++;
          return {'capabilities': List<Object?>.from(capabilities)};
        }
        return null;
      };

      expect(await gateway.capabilities(), ['v1']);
      expect(calls, 1);

      // Connection identity arrives (initial status/reconnect): cache resets.
      runtime.emit({
        'type': 'status',
        'status': {
          'connection': 'connected',
          'profileId': 'p1',
          'instanceId': 'i1',
          'canonical': true,
        },
      });
      await Future<void>.delayed(Duration.zero);
      capabilities = <String>['v2'];
      expect(await gateway.capabilities(), ['v2']);
      expect(calls, 2);

      // Repeated status with the same connection target must not thrash cache.
      runtime.emit({
        'type': 'status',
        'status': {
          'connection': 'connected',
          'profileId': 'p1',
          'instanceId': 'i1',
          'canonical': true,
        },
      });
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'message.delta', 'payload': {'text': 'hi'}},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v2']);
      expect(calls, 2);

      // Profile/instance switch while staying connected invalidates via target change.
      capabilities = <String>['v3'];
      runtime.emit({
        'type': 'bridge',
        'event': 'connection.state',
        'data': {
          'state': 'connected',
          'profileId': 'p2',
          'instanceId': 'i2',
          'canonical': true,
        },
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v3']);
      expect(calls, 3);

      // Transport reconnect: reconnecting and ready each drop the old cache.
      capabilities = <String>['v4'];
      runtime.emit({
        'type': 'bridge',
        'event': 'connection.state',
        'data': {'state': 'reconnecting'},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v4']);
      expect(calls, 4);

      capabilities = <String>['v5'];
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'gateway.ready', 'payload': const <String, Object?>{}},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v5']);
      expect(calls, 5);
    });

    test('plain describe failures are treated as unsupported but never cached', () async {
      var calls = 0;
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          calls++;
          if (calls == 1) throw StateError('transport hiccup');
          return {'capabilities': ['plugin-rpc-v1']};
        }
        return null;
      };

      expect(await gateway.describe(), isNull);
      expect(calls, 1);
      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 2);
      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 2, reason: 'the successful retry should be cached');
    });

    test('first connection identity with an unchanged state still invalidates capabilities', () async {
      var calls = 0;
      var capabilities = <String>['v1'];
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          calls++;
          return {'capabilities': List<Object?>.from(capabilities)};
        }
        return null;
      };

      runtime.emit({
        'type': 'bridge',
        'event': 'connection.state',
        'data': {'state': 'connected'},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v1']);
      expect(calls, 1);

      capabilities = <String>['v2'];
      runtime.emit({
        'type': 'bridge',
        'event': 'connection.state',
        'data': {
          'state': 'connected',
          'profileId': 'p1',
          'instanceId': 'i1',
          'canonical': true,
        },
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['v2']);
      expect(calls, 2);
    });

    test('gateway lifecycle events invalidate capabilities and dispose stops listening', () async {
      var calls = 0;
      runtime.onBridge = (method, params) async {
        if (method == 'gateway.request' && params['method'] == 'runtime.describe') {
          calls++;
          return {'capabilities': ['plugin-rpc-v1']};
        }
        return null;
      };

      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 1);

      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'gateway.reconnecting', 'payload': const <String, Object?>{}},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 2);

      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'gateway.start_timeout', 'payload': const <String, Object?>{}},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 3);

      gateway.dispose();
      runtime.emit({
        'type': 'bridge',
        'event': 'gateway.event',
        'data': {'type': 'gateway.ready', 'payload': const <String, Object?>{}},
      });
      await Future<void>.delayed(Duration.zero);
      expect(await gateway.capabilities(), ['plugin-rpc-v1']);
      expect(calls, 3, reason: 'a disposed client should stop auto-invalidating');
    });

    test('RPC error helpers extract code, reason and data', () {
      const failure = HermesRuntimeException('GATEWAY_RPC_ERROR', 'not found', {
        'rpcCode': 4001,
        'rpcData': {'reason': 'not_found', 'detail': 'session gone'},
      });
      expect(hermesRpcCode(failure), 4001);
      expect(hermesRpcReason(failure), 'not_found');
      expect(hermesRpcData(failure)['detail'], 'session gone');
      expect(hermesRpcReason('plain'), isNull);
    });
  });
}
