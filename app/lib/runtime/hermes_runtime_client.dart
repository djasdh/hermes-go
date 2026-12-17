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
    this.error,
    this.installProgress,
  });

  final HermesRuntimePhase phase;
  final bool bridgeReady;

  /// Node Bridge `connection.state`: idle/connecting/connected/reconnecting/disconnected/error.
  final String? connection;
  final bool? canonical;
  final String? profileId;
  final String? instanceId;
  final String? error;
  final int? installProgress;

  bool get installed => phase != HermesRuntimePhase.notInstalled && phase != HermesRuntimePhase.installing;

  bool get running => phase == HermesRuntimePhase.running;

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
      error: text(map['error']),
      installProgress: number(map['installProgress']),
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

  Future<bool> respondInteraction(Map<String, Object?> response) async =>
      await _methods.invokeMethod<bool>('respondInteraction', response) ?? false;

  /// Answers a Desktop interaction through the Node Bridge; accepts the same
  /// arguments as [respondInteraction] and returns whether it was delivered.
  Future<bool> desktopAnswer(Map<String, Object?> args) async {
    final value = await bridgeCall('desktop.answer', args);
    return value == true;
  }

  Future<Map<Object?, Object?>> pendingInteraction(String sessionId) async =>
      await _methods.invokeMapMethod<Object?, Object?>('pendingInteraction', sessionId) ?? const {};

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

  /// Calls a Node Bridge method (`connect`, `desktop.request`, `desktop.respond`, `desktop.state`, `desktop.answer`, …).
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    try {
      return await _methods.invokeMethod<Object?>('bridgeCall', {'method': method, 'params': ?params});
    } on PlatformException catch (error) {
      throw HermesRuntimeException(error.code, error.message, error.details);
    }
  }

  Future<List<String>> logs({int limit = 100}) async {
    final value = await _methods.invokeMethod<Object?>('getLogs', {'limit': limit});
    return value is List
        ? [
            for (final line in value)
              if (line is String) line,
          ]
        : const [];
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

  Stream<Map<Object?, Object?>> get events => _events
      .receiveBroadcastStream()
      .where((event) => event is Map)
      .map((event) => (event as Map).cast<Object?, Object?>());
}
