// Dart side of the local Hermes runtime channels:
//   MethodChannel `hermes/runtime`
//   EventChannel  `hermes/runtime/events`
//
// The native side (HermesRuntimePlugin.kt) owns PRoot and the Node Bridge; this
// wrapper only parses status/events and forwards bridge calls.

import 'dart:async';
import 'package:flutter/services.dart';

enum HermesRuntimePhase {
  notInstalled,
  installing,
  starting,
  running,
  stopping,
  stopped,
  error;

  static HermesRuntimePhase parse(Object? wire) => switch (wire) {
    'installing' => installing,
    'starting' => starting,
    'running' => running,
    'stopping' => stopping,
    'stopped' => stopped,
    'error' => error,
    _ => notInstalled,
  };
}

class HermesRuntimeStatus {
  const HermesRuntimeStatus({
    this.phase = HermesRuntimePhase.notInstalled,
    this.bridgeReady = false,
    this.connection,
    this.canonical,
    this.profileId,
    this.instanceId,
    this.epoch,
    this.error,
    this.errorCode,
    this.installProgress,
    this.runtimeVersion,
    this.runtimeHostVersion,
    this.runtimeCapabilities = const [],
  });

  final HermesRuntimePhase phase;
  final bool bridgeReady;

  /// Node Bridge `connection.state`: idle/connecting/connected/reconnecting/disconnected/error.
  final String? connection;
  final bool? canonical;
  final String? profileId;
  final String? instanceId;

  /// Bridge connection epoch; late frames from another epoch are ignored.
  final String? epoch;
  final String? error;

  /// Stable machine-readable failure code such as `RUNTIME_INSTALL_FAILED`.
  final String? errorCode;
  final int? installProgress;
  final String? runtimeVersion;
  final String? runtimeHostVersion;
  final List<String> runtimeCapabilities;

  bool get installed => phase != HermesRuntimePhase.notInstalled && phase != HermesRuntimePhase.installing;

  bool get running => phase == HermesRuntimePhase.running;

  bool get transitioning =>
      phase == HermesRuntimePhase.installing ||
      phase == HermesRuntimePhase.starting ||
      phase == HermesRuntimePhase.stopping;

  factory HermesRuntimeStatus.fromMap(Map<Object?, Object?> map) {
    String? text(Object? value) => value is String && value.trim().isNotEmpty ? value : null;
    bool? flag(Object? value) => value is bool ? value : null;
    int? number(Object? value) => value is num ? value.toInt() : null;
    return HermesRuntimeStatus(
      phase: HermesRuntimePhase.parse(map['phase']),
      bridgeReady: map['bridgeReady'] == true,
      connection: text(map['connection']),
      canonical: flag(map['canonical']),
      profileId: text(map['profileId']),
      instanceId: text(map['instanceId']),
      epoch: text(map['epoch']),
      error: text(map['error']),
      errorCode: text(map['errorCode']),
      installProgress: number(map['installProgress']),
      runtimeVersion: text(map['runtimeVersion']),
      runtimeHostVersion: text(map['runtimeHostVersion']),
      runtimeCapabilities: map['runtimeCapabilities'] is List
          ? [
              for (final item in map['runtimeCapabilities'] as List)
                if (item is String) item,
            ]
          : const [],
    );
  }
}

class HermesRuntimeException implements Exception {
  const HermesRuntimeException(this.code, this.message, [this.details]);

  final String code;
  final String? message;
  final Object? details;

  @override
  String toString() => 'HermesRuntimeException($code): ${message ?? code}';
}

class HermesRuntimeClient {
  static const MethodChannel _methods = MethodChannel('hermes/runtime');
  static const EventChannel _events = EventChannel('hermes/runtime/events');

  /// Answers a Desktop interaction through the Node Bridge and returns whether
  /// it was delivered.
  Future<bool> desktopAnswer(Map<String, Object?> args) async {
    final value = await bridgeCall('desktop.answer', args);
    return value == true;
  }

  Future<HermesRuntimeStatus> status() async {
    try {
      final value = await _methods.invokeMethod<Object?>('getStatus');
      return HermesRuntimeStatus.fromMap(value is Map ? value.cast<Object?, Object?>() : const {});
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<void> start() async {
    try {
      await _methods.invokeMethod<Object?>('start');
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<void> install() async {
    try {
      await _methods.invokeMethod<Object?>('install');
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<void> stop() async {
    try {
      await _methods.invokeMethod<Object?>('stop');
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<Map<Object?, Object?>> runtime() async {
    try {
      final value = await _methods.invokeMethod<Object?>('getRuntime');
      return value is Map ? value.cast<Object?, Object?>() : const {};
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<List<Map<Object?, Object?>>> runtimes() async {
    try {
      final value = await _methods.invokeMethod<Object?>('listRuntimes');
      return value is List
          ? [
              for (final item in value)
                if (item is Map) item.cast<Object?, Object?>(),
            ]
          : const [];
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<Map<Object?, Object?>> selectRuntime(String version) async {
    try {
      final value = await _methods.invokeMethod<Object?>('selectRuntime', {'version': version});
      return value is Map ? value.cast<Object?, Object?>() : const {};
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  /// Calls a Node Bridge method (`connect`, `desktop.request`, `desktop.respond`, `desktop.state`, `desktop.answer`, …).
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    try {
      return await _methods.invokeMethod<Object?>('bridgeCall', {'method': method, 'params': ?params});
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<List<String>> logs({int limit = 100}) async {
    try {
      final value = await _methods.invokeMethod<Object?>('getLogs', {'limit': limit});
      return value is List
          ? [
              for (final line in value)
                if (line is String) line,
            ]
          : const [];
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<Map<Object?, Object?>> connectionConfig() async {
    try {
      final value = await _methods.invokeMethod<Object?>('getConnectionConfig');
      return value is Map ? value.cast<Object?, Object?>() : const {};
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<void> saveConnectionConfig(Map<String, Object?> config) async {
    try {
      await _methods.invokeMethod<Object?>('setConnectionConfig', config);
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  // 同名 EventChannel 只有一个原生消息处理器，聊天页和运行时面板必须共享广播流。
  static final Stream<Map<Object?, Object?>> _broadcast = _events
      .receiveBroadcastStream()
      .where((event) => event is Map)
      .map((event) => (event as Map).cast<Object?, Object?>());

  Stream<Map<Object?, Object?>> get events => _broadcast;
}
