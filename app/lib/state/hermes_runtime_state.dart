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

/// Installed runtime version manifests returned by `listRuntimes`.
final hermesRuntimeVersionsProvider = FutureProvider<List<Map<Object?, Object?>>>((ref) {
  return ref.watch(hermesRuntimeClientProvider).runtimes();
});

const Map<String, String> _runtimeErrorMessages = {
  'RUNTIME_SWITCH_RUNNING': '请先停止运行时再切换版本',
  'RUNTIME_SWITCH_BUSY': '运行时正在安装或启动，暂时无法切换版本',
  'RUNTIME_SWITCH_FAILED': '切换运行时版本失败',
  'RUNTIME_VERSION_INVALID': '版本名称无效',
  'RUNTIME_VERSION_NOT_INSTALLED': '该版本尚未安装',
  'RUNTIME_MANIFEST_MISSING': '该版本缺少 manifest.json',
  'RUNTIME_MANIFEST_INVALID': '该版本 manifest.json 无法解析',
  'RUNTIME_MANIFEST_MISMATCH': '版本清单与目录名称不一致',
  'RUNTIME_MANIFEST_INCOMPATIBLE': '该版本与当前运行时类型不兼容',
  'RUNTIME_ABI_MISMATCH': '该版本与设备 ABI 不兼容',
  'RUNTIME_HOST_INCOMPATIBLE': '该版本宿主元数据不兼容',
  'RUNTIME_ROOTFS_INCOMPLETE': '该版本 rootfs 不完整',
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
  'INVALID_RUNTIME': '运行时版本参数无效',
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

/// Drives the local runtime version manager: status events, installed version
/// list and lifecycle actions (install / start / stop / select version).
class HermesRuntimeController extends ChangeNotifier {
  HermesRuntimeController(this._client);

  final HermesRuntimeClient _client;

  HermesRuntimeStatus? status;
  List<Map<Object?, Object?>> versions = const [];
  bool loading = true;
  bool versionsLoading = true;

  /// Currently running UI action: `install`, `start`, `stop` or `select`.
  String? action;
  String? error;
  String? versionsError;

  StreamSubscription<Map<Object?, Object?>>? _events;
  bool _started = false;
  bool _disposed = false;

  bool get busy => action != null;

  /// Starts listening for native status events and loads status + versions.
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
    await _readVersions();
    if (_disposed) return;
    loading = false;
    _notify();
  }

  Future<bool> install() => _runAction('install', () => _client.install());

  Future<bool> start() => _runAction('start', () => _client.start());

  Future<bool> stop() => _runAction('stop', () => _client.stop());

  Future<bool> selectVersion(String version) async {
    final id = version.trim();
    if (id.isEmpty) return false;
    final ok = await _runAction('select', () async {
      final result = await _client.selectRuntime(id);
      final rawVersions = result['versions'];
      if (!_disposed && rawVersions is List) {
        versions = [
          for (final item in rawVersions)
            if (item is Map) item.cast<Object?, Object?>(),
        ];
        versionsError = null;
      }
    });
    if (!_disposed && ok) {
      await _readVersions();
    }
    return ok;
  }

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

  Future<void> _readVersions() async {
    if (_disposed) return;
    versionsLoading = true;
    _notify();
    try {
      final next = await _client.runtimes();
      if (_disposed) return;
      versions = next;
      versionsError = null;
    } catch (failure) {
      if (_disposed) return;
      versionsError = formatHermesRuntimeError(failure);
    }
    versionsLoading = false;
    _notify();
  }

  void _onEvent(Map<Object?, Object?> event) {
    if (_disposed || event['type'] != 'status') return;
    final raw = event['status'];
    if (raw is! Map) return;
    final previous = status;
    final next = HermesRuntimeStatus.fromMap(raw.cast<Object?, Object?>());
    status = next;
    _notify();
    final phase = next.phase;
    final settled =
        phase == HermesRuntimePhase.stopped ||
        phase == HermesRuntimePhase.running ||
        phase == HermesRuntimePhase.error ||
        phase == HermesRuntimePhase.notInstalled;
    final leftInstalling =
        previous?.phase == HermesRuntimePhase.installing &&
        phase != HermesRuntimePhase.installing;
    if (leftInstalling || (previous?.phase != phase && settled) || previous?.runtimeVersion != next.runtimeVersion) {
      unawaited(_readVersions());
    }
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
