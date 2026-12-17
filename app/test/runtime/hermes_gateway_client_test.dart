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
