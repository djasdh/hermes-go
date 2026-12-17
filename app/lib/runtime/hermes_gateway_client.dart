// Thin adapter over the Hermes Gateway wire protocol.
//
// Native Android (HermesRuntimePlugin) and the Node Bridge already forward any
// `gateway.request` / `gateway.respond` and every gateway event. This class adds
// the small amount of Dart-side plumbing: typed notification / server-request
// streams, capability discovery, timeout passthrough and RPC error helpers. It
// deliberately contains no feature business logic.

import 'dart:async';

import 'hermes_gateway_contract.g.dart';
import 'hermes_runtime_client.dart';

/// One `gateway.event` notification forwarded by the Bridge.
class HermesGatewayNotification {
  const HermesGatewayNotification({
    required this.type,
    required this.payload,
    required this.raw,
    this.sessionId,
    this.executionGeneration,
  });

  final String type;
  final Map<String, Object?> payload;
  final Map<String, Object?> raw;
  final String? sessionId;
  final int? executionGeneration;

  HermesContractNotification? get contract => HermesGatewayContract.lookupNotification(type);
  bool get isKnown => contract != null;
}

/// One server -> client request (approval, clarify, secret, sudo, ...).
class HermesGatewayServerRequest {
  const HermesGatewayServerRequest({
    required this.requestId,
    required this.method,
    required this.params,
    required this.raw,
    this.executionGeneration,
  });

  final String requestId;
  final String method;
  final Map<String, Object?> params;
  final Map<String, Object?> raw;
  final int? executionGeneration;

  HermesContractServerRequest? get contract => HermesGatewayContract.lookupServerRequest(method);
  bool get isKnown => contract != null;
}

/// Transport-level call to the Hermes Gateway through the Node Bridge.
class HermesGatewayClient {
  HermesGatewayClient({HermesRuntimeClient? client}) : runtime = client ?? HermesRuntimeClient();

  final HermesRuntimeClient runtime;

  Map<String, Object?>? _describeCache;
  Future<Map<String, Object?>?>? _describeInFlight;

  // ------------------------------------------------------------- runtime / lifecycle

  Stream<Map<Object?, Object?>> get rawEvents => runtime.events;

  Future<HermesRuntimeStatus> status() => runtime.status();

  Future<void> start() => runtime.start();

  Future<void> install() => runtime.install();

  Future<void> stop() => runtime.stop();

  Future<List<String>> logs({int limit = 100}) => runtime.logs(limit: limit);

  Future<Map<Object?, Object?>> connectionConfig() => runtime.connectionConfig();

  Future<void> saveConnectionConfig(Map<String, Object?> config) =>
      runtime.saveConnectionConfig(config);

  // ------------------------------------------------------------- RPC

  /// Calls any Gateway method (including `plugin.<id>.<name>` namespaces) and
  /// returns the raw JSON result. Prefer [call] when the result is an object.
  Future<Object?> callRaw(
    String method, [
    Map<String, Object?>? params,
    Duration? timeout,
  ]) async {
    if (method.trim().isEmpty) {
      throw const HermesRuntimeException('INVALID_PARAMS', 'Gateway 方法名不能为空');
    }
    return runtime.bridgeCall('gateway.request', {
      'method': method,
      'params': params ?? const <String, Object?>{},
      if (timeout != null) 'timeoutMs': timeout.inMilliseconds,
    });
  }

  /// Calls [method] and normalizes the result into a JSON object.
  Future<Map<String, Object?>> call(
    String method, [
    Map<String, Object?>? params,
    Duration? timeout,
  ]) async {
    final result = await callRaw(method, params, timeout);
    if (result is Map) {
      return <String, Object?>{
        for (final entry in result.entries) '${entry.key}': entry.value,
      };
    }
    if (result == null) return const <String, Object?>{};
    return <String, Object?>{'value': result};
  }

  /// Convenience wrapper for methods whose contract has no required params.
  Future<Map<String, Object?>> callEmpty(String method, {Duration? timeout}) =>
      call(method, const <String, Object?>{}, timeout);

  /// Answers a Bridge-forwarded server request (`gateway.respond`).
  Future<void> respond(String requestId, Object? result) async {
    await runtime.bridgeCall('gateway.respond', {
      'requestId': requestId,
      'result': result ?? const <String, Object?>{},
    });
  }

  /// Rejects a Bridge-forwarded server request with an error frame.
  Future<void> respondError(
    String requestId,
    String message, {
    int code = -32000,
  }) async {
    await runtime.bridgeCall('gateway.respond', {
      'requestId': requestId,
      'error': {'code': code, 'message': message},
    });
  }

  // ------------------------------------------------------------- streams

  /// Gateway notifications (`message.delta`, `tool.start`, `session.updated`, ...).
  Stream<HermesGatewayNotification> get notifications => rawEvents
      .where((event) => event['type'] == 'bridge' && event['event'] == 'gateway.event')
      .map((event) => _parseNotification(_asMap(event['data'])))
      .where((notification) => notification != null)
      .cast<HermesGatewayNotification>();

  /// Server -> client requests forwarded by the Bridge.
  Stream<HermesGatewayServerRequest> get serverRequests => rawEvents
      .where((event) => event['type'] == 'bridge' && event['event'] == 'gateway.server_request')
      .map((event) => _parseServerRequest(_asMap(event['data'])))
      .where((request) => request != null)
      .cast<HermesGatewayServerRequest>();

  // ------------------------------------------------------------- capabilities

  /// Cached `runtime.describe` result. Returns null when the connected backend
  /// does not support the method (legacy gateway).
  Future<Map<String, Object?>?> describe({bool refresh = false}) async {
    if (!refresh) {
      final cached = _describeCache;
      if (cached != null) return cached;
      final pending = _describeInFlight;
      if (pending != null) return pending;
    }
    final future = _loadDescribe();
    _describeInFlight = future;
    try {
      return await future;
    } finally {
      if (identical(_describeInFlight, future)) _describeInFlight = null;
    }
  }

  Future<Map<String, Object?>?> _loadDescribe() async {
    try {
      final result = await callEmpty('runtime.describe');
      _describeCache = result;
      return result;
    } on HermesRuntimeException catch (failure) {
      if (_isMethodMissing(failure)) return null;
      rethrow;
    } catch (_) {
      // Tests and legacy Bridge doubles may report unknown methods as plain
      // errors; treat those as "not supported" instead of failing discovery.
      return null;
    }
  }

  /// Capability names advertised by `runtime.describe`.
  Future<List<String>> capabilities({bool refresh = false}) async {
    final described = await describe(refresh: refresh);
    final raw = described?['capabilities'];
    if (raw is! List) return const <String>[];
    return [
      for (final item in raw)
        if (item is String && item.isNotEmpty) item,
    ];
  }

  Future<bool> supports(String capability, {bool refresh = false}) async {
    if (capability.isEmpty) return false;
    final values = await capabilities(refresh: refresh);
    return values.contains(capability);
  }

  /// Drops cached `runtime.describe` state (connection switched or reconnected).
  void resetCapabilities() {
    _describeCache = null;
    _describeInFlight = null;
  }

  // ------------------------------------------------------------- parsing helpers

  HermesGatewayNotification? _parseNotification(Map<String, Object?> data) {
    final type = _text(data['type']);
    if (type == null) return null;
    final payload = _asMap(data['payload']);
    return HermesGatewayNotification(
      type: type,
      payload: payload,
      raw: data,
      sessionId: _text(data['session_id']) ?? _text(payload['session_id']),
      executionGeneration: _int(data['execution_generation']) ?? _int(payload['execution_generation']),
    );
  }

  HermesGatewayServerRequest? _parseServerRequest(Map<String, Object?> data) {
    final method = _text(data['method']);
    final requestId = _text(data['requestId']);
    if (method == null || requestId == null) return null;
    return HermesGatewayServerRequest(
      requestId: requestId,
      method: method,
      params: _asMap(data['params']),
      raw: data,
      executionGeneration: _int(data['execution_generation']),
    );
  }

  static bool _isMethodMissing(HermesRuntimeException failure) {
    final code = hermesRpcCode(failure);
    final message = (failure.message ?? '').toLowerCase();
    return code == -32601 ||
        failure.code == 'UNKNOWN_METHOD' ||
        failure.code == 'METHOD_NOT_FOUND' ||
        message.contains('unknown method') ||
        message.contains('method not found');
  }
}

// ----------------------------------------------------------------- small JSON helpers

Map<String, Object?> _asMap(Object? value) {
  if (value is Map) {
    return <String, Object?>{
      for (final entry in value.entries) '${entry.key}': entry.value,
    };
  }
  return const <String, Object?>{};
}

String? _text(Object? value) => value is String && value.trim().isNotEmpty ? value : null;

int? _int(Object? value) => value is num ? value.toInt() : null;

/// RPC data payload embedded in a [HermesRuntimeException] by the Bridge.
Map<String, Object?> hermesRpcData(Object failure) {
  if (failure is HermesRuntimeException) {
    final details = _asMap(failure.details);
    final data = details['rpcData'];
    if (data is Map) return _asMap(data);
    if (details.containsKey('reason')) return details;
  }
  return const <String, Object?>{};
}

/// JSON-RPC error code (for example 4001 `invalid_params`) when present.
int? hermesRpcCode(Object failure) {
  if (failure is HermesRuntimeException) {
    final details = _asMap(failure.details);
    final direct = _int(details['rpcCode']);
    if (direct != null) return direct;
  }
  return null;
}

/// Domain reason such as `revision_conflict`, `not_found` or `invalid_params`.
String? hermesRpcReason(Object failure) {
  final data = hermesRpcData(failure);
  final reason = _text(data['reason']);
  if (reason != null) return reason;
  if (failure is HermesRuntimeException) return _text(failure.message) ?? failure.code;
  return null;
}
