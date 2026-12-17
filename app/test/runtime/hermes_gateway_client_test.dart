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
        if (method == 'desktop.request') {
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
      expect(getCall.method, 'desktop.request');
      expect(getCall.params, {
        'method': 'session.list',
        'params': {'limit': 5},
        'consumer': 'flutter',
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

    test('callWithConsumer forwards explicit consumers and desktop.state passes profile', () async {
      runtime.onBridge = (method, params) async {
        if (method == 'desktop.request') return {'ok': true};
        if (method == 'desktop.state') return {'session_id': params['session_id'], 'version': 2, 'state': {}};
        return null;
      };

      expect(await gateway.callWithConsumer('session.resume', {'session_id': 'stored-1'}, consumer: 'flutter-temp-1'), {
        'ok': true,
      });
      expect(runtime.calls.last.method, 'desktop.request');
      expect(runtime.calls.last.params, {
        'method': 'session.resume',
        'params': {'session_id': 'stored-1'},
        'consumer': 'flutter-temp-1',
      });

      final snapshot = await gateway.state('runtime-1', profile: 'default');
      expect(runtime.calls.last.method, 'desktop.state');
      expect(runtime.calls.last.params, {'session_id': 'runtime-1', 'profile': 'default'});
      expect(snapshot?['version'], 2);
    });

    test('state reads full snapshots and answer returns desktop.answer boolean', () async {
      runtime.onBridge = (method, params) async {
        if (method == 'desktop.state') {
          return {
            'epoch': 'e1',
            'profile': 'default',
            'session_id': params['session_id'],
            'stored_session_id': 'stored-1',
            'version': 4,
            'state': {'title': '会话', 'messages': <Object?>[]},
          };
        }
        if (method == 'desktop.answer') return false;
        return null;
      };

      final snapshot = await gateway.state('runtime-1');
      expect(runtime.calls.first.method, 'desktop.state');
      expect(runtime.calls.first.params, {'session_id': 'runtime-1'});
      expect(snapshot?['version'], 4);
      expect(snapshot?['state'], isA<Map>());

      expect(await gateway.answer({'session_id': 'runtime-1', 'prompt_id': 'p1'}), isFalse);
      expect(runtime.calls.last.method, 'desktop.answer');
      expect(runtime.calls.last.params, {'session_id': 'runtime-1', 'prompt_id': 'p1'});
    });

    test('describe caches capabilities, refreshes and tolerates legacy gateways', () async {
      var calls = 0;
      runtime.onBridge = (method, params) async {
        if (method == 'desktop.request' && params['method'] == 'runtime.describe') {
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
