// Thin adapter over the Node Bridge Desktop protocol.
//
// All feature RPCs go through `desktop.request {method, params, timeoutMs?,
// consumer?}` and `desktop.respond`; the default consumer is `flutter`.
// Conversation state is read from `desktop.state` / `desktop.changed` and is
// rendered by the controller as an authoritative snapshot. This class only
// keeps Dart-side plumbing: capability discovery, timeout passthrough, snapshot
// helpers and RPC error helpers.

import 'dart:async';

import 'hermes_runtime_client.dart';

/// Desktop protocol client over the Node Bridge runtime channels.
class HermesGatewayClient {
  HermesGatewayClient({HermesRuntimeClient? client}) : runtime = client ?? HermesRuntimeClient();

  final HermesRuntimeClient runtime;

  static const String defaultConsumer = 'flutter';

  StreamSubscription<Map<Object?, Object?>>? _eventSubscription;
  Map<String, Object?>? _describeCache;
  bool _describeCached = false;
  Future<Map<String, Object?>?>? _describeInFlight;
  int _capabilityGeneration = 0;
  String? _lastConnectionState;
  String? _lastConnectionTarget;
  bool _disposed = false;

  // ------------------------------------------------------------- runtime / lifecycle

  Stream<Map<Object?, Object?>> get rawEvents => runtime.events;

  Future<HermesRuntimeStatus> status() => runtime.status();

  Future<void> start() => runtime.start();

  Future<void> install() => runtime.install();

  Future<void> stop() => runtime.stop();

  Future<List<String>> logs({int limit = 100}) => runtime.logs(limit: limit);

  Future<Map<Object?, Object?>> connectionConfig() => runtime.connectionConfig();

  Future<void> saveConnectionConfig(Map<String, Object?> config) => runtime.saveConnectionConfig(config);

  // ------------------------------------------------------------- RPC

  /// Calls any Desktop method (including `plugin.<id>.<name>` namespaces) and
  /// returns the raw JSON result. Prefer [call] when the result is an object.
  Future<Object?> callRaw(String method, [Map<String, Object?>? params, Duration? timeout]) =>
      desktopRequest(method, params, timeout: timeout);

  /// Calls a Desktop method through `desktop.request`, optionally binding the
  /// consumer. Foreground chat requests use [defaultConsumer] (`flutter`);
  /// temporary history metadata calls pass a distinct consumer.
  Future<Object?> desktopRequest(
    String method,
    Map<String, Object?>? params, {
    Duration? timeout,
    String? consumer,
    String? display,
  }) async {
    if (method.trim().isEmpty) {
      throw const HermesRuntimeException('INVALID_PARAMS', 'Gateway 方法名不能为空');
    }
    return runtime.bridgeCall('desktop.request', {
      'method': method,
      'params': params ?? const <String, Object?>{},
      if (timeout != null) 'timeoutMs': timeout.inMilliseconds,
      'consumer': consumer ?? defaultConsumer,
      'display': ?display,
    });
  }

  /// Calls [method] and normalizes the result into a JSON object.
  Future<Map<String, Object?>> call(String method, [Map<String, Object?>? params, Duration? timeout]) async =>
      _asObject(await callRaw(method, params, timeout));

  /// Calls [method] on [consumer] and normalizes the result into a JSON object.
  Future<Map<String, Object?>> callWithConsumer(
    String method,
    Map<String, Object?>? params, {
    Duration? timeout,
    String? consumer,
    String? display,
  }) async => _asObject(await desktopRequest(method, params, timeout: timeout, consumer: consumer, display: display));

  static Map<String, Object?> _asObject(Object? result) {
    if (result is Map) {
      return <String, Object?>{for (final entry in result.entries) '${entry.key}': entry.value};
    }
    if (result == null) return const <String, Object?>{};
    return <String, Object?>{'value': result};
  }

  /// Convenience wrapper for methods whose contract has no required params.
  Future<Map<String, Object?>> callEmpty(String method, {Duration? timeout}) =>
      call(method, const <String, Object?>{}, timeout);

  /// Answers a Bridge-forwarded server request (`desktop.respond`).
  Future<void> respond(String requestId, Object? result) async {
    await runtime.bridgeCall('desktop.respond', {
      'requestId': requestId,
      'result': result ?? const <String, Object?>{},
    });
  }

  /// Rejects a Bridge-forwarded server request with an error frame.
  Future<void> respondError(String requestId, String message, {int code = -32000}) async {
    await runtime.bridgeCall('desktop.respond', {
      'requestId': requestId,
      'error': {'code': code, 'message': message},
    });
  }

  /// Reads the full Desktop session snapshot `{epoch, profile, session_id,
  /// stored_session_id, version, state}` directly from the Bridge.
  Future<Map<String, Object?>?> state(String sessionId, {String? profile}) async {
    final result = await runtime.bridgeCall('desktop.state', {
      'session_id': sessionId,
      if (profile != null && profile.isNotEmpty) 'profile': profile,
    });
    return result is Map ? _asObject(result) : null;
  }

  /// Delivers an interaction answer through the Node-owned interaction queue.
  Future<bool> answer(Map<String, Object?> args) => runtime.desktopAnswer(args);

  // ------------------------------------------------------------- capabilities

  /// Cached `runtime.describe` result. Returns null when the connected backend
  /// does not support the method (legacy gateway); that negative result is
  /// cached too until the connection changes or [resetCapabilities] is called.
  Future<Map<String, Object?>?> describe({bool refresh = false}) async {
    if (!_disposed) {
      _eventSubscription ??= runtime.events.listen(_handleRuntimeEvent, onError: (Object _) => resetCapabilities());
    }
    if (!refresh && _describeCached) return _describeCache;
    if (!refresh) {
      final pending = _describeInFlight;
      if (pending != null) return pending;
    }
    final generation = ++_capabilityGeneration;
    final future = _loadDescribe(generation);
    _describeInFlight = future;
    try {
      return await future;
    } finally {
      if (identical(_describeInFlight, future)) _describeInFlight = null;
    }
  }

  Future<Map<String, Object?>?> _loadDescribe(int generation) async {
    Map<String, Object?>? result;
    var cacheable = true;
    try {
      result = await callEmpty('runtime.describe');
    } on HermesRuntimeException catch (failure) {
      if (!_isMethodMissing(failure)) rethrow;
      result = null;
    } catch (_) {
      // Tests and legacy Bridge doubles may report unknown methods as plain
      // errors; treat those as "not supported" instead of failing discovery.
      // Do not cache these: a plain error may be a transient transport failure.
      result = null;
      cacheable = false;
    }
    // A reset/connection switch or a newer refresh supersedes this in-flight
    // discovery: still answer this caller, but never poison the new cache.
    if (cacheable && generation == _capabilityGeneration) {
      _describeCache = result;
      _describeCached = true;
    }
    return result;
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
    _capabilityGeneration++;
    _describeCache = null;
    _describeCached = false;
    _describeInFlight = null;
  }

  /// Stops listening for Bridge lifecycle events. The client remains usable
  /// for direct calls, but will no longer auto-invalidate cached capabilities.
  void dispose() {
    _disposed = true;
    final subscription = _eventSubscription;
    _eventSubscription = null;
    if (subscription != null) unawaited(subscription.cancel());
  }

  void _handleRuntimeEvent(Map<Object?, Object?> event) {
    if (_disposed) return;
    if (event['type'] == 'bridge' && event['event'] == 'connection.state') {
      _handleConnectionState(_asMap(event['data']));
    } else if (event['type'] == 'status') {
      _handleConnectionState(_asMap(event['status']));
    }
  }

  void _handleConnectionState(Map<String, Object?> data) {
    final state = _text(data['state']) ?? _text(data['connection']);
    if (state == null) return;
    final profileId = _text(data['profileId']);
    final instanceId = _text(data['instanceId']);
    final epoch = _text(data['epoch']);
    final canonical = data['canonical'];
    final hasTarget = epoch != null || profileId != null || instanceId != null || canonical is bool;
    final target = [
      epoch ?? '',
      profileId ?? '',
      instanceId ?? '',
      canonical is bool ? '$canonical' : '',
    ].join('\u0000');
    final stateChanged = state != _lastConnectionState;
    final targetChanged = hasTarget && target != _lastConnectionTarget;
    if (stateChanged || targetChanged) {
      resetCapabilities();
    }
    _lastConnectionState = state;
    if (hasTarget) _lastConnectionTarget = target;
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
    return <String, Object?>{for (final entry in value.entries) '${entry.key}': entry.value};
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
  if (failure is HermesRuntimeException) {
    return _text(failure.message) ?? failure.code;
  }
  return null;
}
