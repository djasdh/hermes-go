import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../runtime/hermes_runtime_client.dart';

final hermesRuntimeClientProvider = Provider<HermesRuntimeClient>(
  (ref) => HermesRuntimeClient(),
);

/// Starts from a one-shot status read, then follows `connection.state` /
/// process status events from the native EventChannel.
final hermesRuntimeStatusProvider = StreamProvider<HermesRuntimeStatus>((ref) async* {
  final client = ref.watch(hermesRuntimeClientProvider);
  yield await client.status();
  await for (final event in client.events) {
    if (event['type'] != 'status') continue;
    final status = event['status'];
    if (status is Map) {
      yield HermesRuntimeStatus.fromMap(status.cast<Object?, Object?>());
    }
  }
});

const Map<String, String> _runtimeErrorMessages = {
  'RUNTIME_INSTALL_BUSY': '运行时正在运行，请先停止再安装',
  'RUNTIME_INSTALL_FAILED': '运行时安装失败',
  'RUNTIME_ASSET_MISSING': '安装包缺少内置运行时资源',
  'RUNTIME_ARCHIVE_SIZE_MISMATCH': '运行时压缩包大小校验失败',
  'RUNTIME_ARCHIVE_DIGEST_MISMATCH': '运行时压缩包摘要校验失败',
  'RUNTIME_ARCHIVE_UNSAFE': '运行时压缩包包含不安全路径',
  'RUNTIME_EXTRACT_INCOMPLETE': '运行时解压不完整',
  'RUNTIME_COMMIT_FAILED': '保存运行时版本失败，已保留原版本',
  'RUNTIME_ACTIVATION_FAILED': '激活运行时版本失败',
  'RUNTIME_START_FAILED': '启动运行时失败',
  'RUNTIME_NOT_INSTALLED': '运行时尚未安装',
  'RUNTIME_NOT_RUNNING': '运行时尚未启动',
  'BRIDGE_EXITED': '运行时进程意外退出',
};

String _withCode(String message, String? code) {
  if (code == null || code.isEmpty) return message;
  return '$message ($code)';
}

String _formatRuntimeFailure({required String code, String? message}) {
  final cleanCode = code.trim();
  final friendly = cleanCode.isEmpty ? null : _runtimeErrorMessages[cleanCode];
  if (friendly != null) return _withCode(friendly, cleanCode);
  final detail = message?.trim();
  if (detail != null && detail.isNotEmpty) {
    return _withCode(detail, cleanCode.isEmpty ? null : cleanCode);
  }
  if (cleanCode.isNotEmpty) return cleanCode;
  return '运行时操作失败';
}

/// Formats a runtime channel/action failure for display in the UI.
String formatHermesRuntimeError(Object failure) {
  if (failure is HermesRuntimeException) {
    return _formatRuntimeFailure(code: failure.code, message: failure.message);
  }
  if (failure is MissingPluginException) return '当前平台不支持本机运行时管理';
  if (failure is PlatformException) {
    return _formatRuntimeFailure(code: failure.code, message: failure.message);
  }
  final text = failure.toString().trim();
  return text.isEmpty ? '运行时操作失败' : text;
}

/// Formats `status.error` / `status.errorCode` from the native status map.
String? runtimeStatusErrorText(HermesRuntimeStatus status) {
  final message = status.error?.trim();
  final code = status.errorCode?.trim();
  final hasMessage = message != null && message.isNotEmpty;
  final hasCode = code != null && code.isNotEmpty;
  if (!hasMessage && !hasCode) return null;
  return _formatRuntimeFailure(code: hasCode ? code : '', message: hasMessage ? message : null);
}

/// Drives the bundled local runtime: status events and lifecycle actions
/// (install / update / start / stop).
class HermesRuntimeController extends ChangeNotifier {
  HermesRuntimeController(this._client);

  final HermesRuntimeClient _client;

  HermesRuntimeStatus? status;
  bool loading = true;

  /// Currently running UI action: `install`, `start` or `stop`.
  String? action;
  String? error;

  StreamSubscription<Map<Object?, Object?>>? _events;
  bool _started = false;
  bool _disposed = false;

  bool get busy => action != null;

  /// Starts listening for native status events and loads status.
  Future<void> startListening() async {
    if (_started || _disposed) return;
    _started = true;
    try {
      _events = _client.events.listen(
        _onEvent,
        onError: (Object failure) {
          if (_disposed) return;
          error ??= formatHermesRuntimeError(failure);
          _notify();
        },
      );
    } catch (failure) {
      error = formatHermesRuntimeError(failure);
      _notify();
    }
    await refresh();
  }

  Future<void> refresh() async {
    if (_disposed || busy) return;
    loading = true;
    error = null;
    _notify();
    await _readStatus();
    if (_disposed) return;
    loading = false;
    _notify();
  }

  Future<bool> install() => _runAction('install', () => _client.install());

  Future<bool> start() => _runAction('start', () => _client.start());

  Future<bool> stop() => _runAction('stop', () => _client.stop());

  Future<bool> _runAction(String name, Future<void> Function() operation) async {
    if (_disposed || busy) return false;
    action = name;
    error = null;
    _notify();
    var ok = true;
    try {
      await operation();
    } catch (failure) {
      ok = false;
      if (!_disposed) error = formatHermesRuntimeError(failure);
    }
    if (ok && !_disposed) {
      await _readStatusQuietly();
    }
    if (!_disposed) {
      action = null;
      _notify();
    }
    return ok;
  }

  Future<void> _readStatus() async {
    try {
      final next = await _client.status();
      if (_disposed) return;
      status = next;
    } catch (failure) {
      if (_disposed) return;
      error ??= formatHermesRuntimeError(failure);
    }
  }

  Future<void> _readStatusQuietly() async {
    try {
      final next = await _client.status();
      if (_disposed) return;
      status = next;
      _notify();
    } catch (_) {
      // Actions report their own failure; status events keep the UI updated.
    }
  }

  void _onEvent(Map<Object?, Object?> event) {
    if (_disposed || event['type'] != 'status') return;
    final raw = event['status'];
    if (raw is! Map) return;
    status = HermesRuntimeStatus.fromMap(raw.cast<Object?, Object?>());
    _notify();
  }

  void _notify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    unawaited(_events?.cancel());
    super.dispose();
  }
}
