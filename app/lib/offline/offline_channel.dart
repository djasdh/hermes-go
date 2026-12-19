// 离线能力 MethodChannel 适配：统一 Map 返回结构并规整平台异常。

import 'package:flutter/services.dart';

const offlineChannelName = 'io.github.djasdh.hermes_go/offline';

/// 与 Android 宿主共用的离线通道。
const MethodChannel offlineMethodChannel = MethodChannel(offlineChannelName);

class OfflineException implements Exception {
  const OfflineException(this.code, this.message, {this.details});

  final String code;
  final String message;
  final Object? details;

  String get displayMessage {
    final trimmed = message.trim();
    if (trimmed.isNotEmpty) return trimmed;
    return switch (code) {
      'UNAVAILABLE' => '当前平台不支持离线功能',
      'BAD_RESPONSE' => '离线服务返回了无效数据',
      _ => '离线操作失败（$code）',
    };
  }

  @override
  String toString() => 'OfflineException($code): $message';
}

// ── 参数解析 ─────────────────────────────────────────────────────────────────

Map<String, Object?> _map(Object? value) {
  if (value is! Map) return const <String, Object?>{};
  return <String, Object?>{for (final entry in value.entries) '${entry.key}': entry.value};
}

List<Map<String, Object?>> _maps(Object? value) {
  if (value is! List) return const <Map<String, Object?>>[];
  return <Map<String, Object?>>[
    for (final entry in value)
      if (entry is Map) _map(entry),
  ];
}

String _string(Object? value, [String fallback = '']) => value is String ? value : fallback;

bool _bool(Object? value, [bool fallback = false]) => value is bool ? value : fallback;

bool? _maybeBool(Object? value) => value is bool ? value : null;

int _int(Object? value, [int fallback = 0]) => value is num ? value.toInt() : fallback;

int? _maybeInt(Object? value) => value is num ? value.toInt() : null;

double _double(Object? value, [double fallback = 0]) => value is num ? value.toDouble() : fallback;

double? _maybeDouble(Object? value) => value is num ? value.toDouble() : null;

String? _nonEmpty(Object? value) {
  if (value is! String) return null;
  final trimmed = value.trim();
  return trimmed.isEmpty ? null : trimmed;
}

// ── 模型 ─────────────────────────────────────────────────────────────────────

class OfflineModel {
  const OfflineModel({
    required this.id,
    required this.name,
    required this.version,
    required this.status,
    required this.installed,
    required this.loaded,
    required this.sizeBytes,
    required this.downloadedBytes,
    required this.speedBytesPerSecond,
    required this.progress,
    required this.backend,
    this.errorMessage,
  });

  factory OfflineModel.parse(Object? value) {
    final map = _map(value);
    final id = _string(map['id']);
    final rawStatus = _string(map['status']);
    final sizeBytes = _int(map['sizeBytes']);
    final downloadedBytes = _int(map['downloadedBytes']);
    final installed = _bool(map['installed'], rawStatus == 'ready');
    final status = rawStatus.isEmpty ? (installed ? 'ready' : 'not_installed') : rawStatus;
    var progress = _maybeDouble(map['progress']);
    progress ??= sizeBytes > 0 ? downloadedBytes / sizeBytes : (status == 'ready' ? 1.0 : 0.0);
    return OfflineModel(
      id: id,
      name: _string(map['name'], id),
      version: _string(map['version']),
      status: status,
      installed: installed,
      loaded: _bool(map['loaded']),
      sizeBytes: sizeBytes < 0 ? 0 : sizeBytes,
      downloadedBytes: downloadedBytes < 0 ? 0 : downloadedBytes,
      speedBytesPerSecond: _double(map['speedBytesPerSecond']).clamp(0, double.infinity).toDouble(),
      progress: progress.clamp(0.0, 1.0).toDouble(),
      backend: _string(map['backend']),
      errorMessage: _nonEmpty(map['error']) ?? _nonEmpty(map['errorMessage']) ?? _nonEmpty(map['message']),
    );
  }

  final String id;
  final String name;
  final String version;
  final String status;
  final bool installed;
  final bool loaded;
  final int sizeBytes;
  final int downloadedBytes;
  final double speedBytesPerSecond;
  final double progress;
  final String backend;
  final String? errorMessage;

  bool get downloading => status == 'downloading';
  bool get paused => status == 'paused';
  bool get ready => status == 'ready' || (installed && status != 'downloading' && status != 'paused');
}

class OfflineModelTestResult {
  const OfflineModelTestResult({
    required this.id,
    required this.ok,
    required this.elapsedMs,
    required this.throughputPerSecond,
    required this.backend,
    this.message,
  });

  factory OfflineModelTestResult.parse(Object? value) {
    final map = _map(value);
    return OfflineModelTestResult(
      id: _string(map['id']),
      ok: _bool(map['ok']),
      elapsedMs: _maybeInt(map['elapsedMs']),
      throughputPerSecond: _maybeDouble(map['throughputPerSecond']),
      backend: _string(map['backend']),
      message: _nonEmpty(map['message']) ?? _nonEmpty(map['error']),
    );
  }

  final String id;
  final bool ok;
  final int? elapsedMs;
  final double? throughputPerSecond;
  final String backend;
  final String? message;
}

// ── 权限 ─────────────────────────────────────────────────────────────────────

class OfflinePermission {
  const OfflinePermission({required this.id, required this.name, required this.status, required this.requestable});

  factory OfflinePermission.parse(Object? value) {
    final map = _map(value);
    final id = _string(map['id']);
    final rawStatus = _string(map['status']);
    final state = _string(map['state']);
    final status = rawStatus.isNotEmpty
        ? rawStatus
        : state.isNotEmpty
        ? state
        : (_maybeBool(map['granted']) == true ? 'granted' : 'denied');
    return OfflinePermission(
      id: id,
      name: _string(map['name'], id),
      status: status,
      requestable: _bool(map['requestable']),
    );
  }

  final String id;
  final String name;
  final String status;
  final bool requestable;

  bool get granted => status == 'granted';
}

class OfflinePermissionsResult {
  const OfflinePermissionsResult({required this.items, required this.extras});

  final List<OfflinePermission> items;
  final List<OfflinePermission> extras;
}

// ── 索引 ─────────────────────────────────────────────────────────────────────

class OfflineIndexPolicy {
  const OfflineIndexPolicy({
    required this.chargingOnly,
    required this.lowBatteryPause,
    required this.thermalPause,
    required this.autoSync,
  });

  /// 宿主未提供策略字段时采用的默认值。
  static const defaults = OfflineIndexPolicy(
    chargingOnly: false,
    lowBatteryPause: true,
    thermalPause: true,
    autoSync: true,
  );

  final bool chargingOnly;
  final bool lowBatteryPause;
  final bool thermalPause;
  final bool autoSync;

  OfflineIndexPolicy copyWith({bool? chargingOnly, bool? lowBatteryPause, bool? thermalPause, bool? autoSync}) {
    return OfflineIndexPolicy(
      chargingOnly: chargingOnly ?? this.chargingOnly,
      lowBatteryPause: lowBatteryPause ?? this.lowBatteryPause,
      thermalPause: thermalPause ?? this.thermalPause,
      autoSync: autoSync ?? this.autoSync,
    );
  }
}

class OfflineIndexSource {
  const OfflineIndexSource({
    required this.id,
    required this.name,
    required this.enabled,
    required this.state,
    required this.completed,
    required this.total,
    required this.failed,
    required this.progress,
  });

  factory OfflineIndexSource.parse(Object? value) {
    final map = _map(value);
    final id = _string(map['id']);
    final completed = _int(map['completed']);
    final total = _int(map['total']);
    var progress = _maybeDouble(map['progress']);
    progress ??= total > 0 ? completed / total : 0.0;
    return OfflineIndexSource(
      id: id,
      name: _string(map['name'], id),
      enabled: _bool(map['enabled'], true),
      state: _string(map['state'], 'idle'),
      completed: completed < 0 ? 0 : completed,
      total: total < 0 ? 0 : total,
      failed: _int(map['failed']).clamp(0, 1 << 30).toInt(),
      progress: progress.clamp(0.0, 1.0).toDouble(),
    );
  }

  final String id;
  final String name;
  final bool enabled;
  final String state;
  final int completed;
  final int total;
  final int failed;
  final double progress;
}

class OfflineIndexStatus {
  const OfflineIndexStatus({
    required this.state,
    required this.running,
    required this.paused,
    required this.completed,
    required this.total,
    required this.progress,
    required this.failedCount,
    required this.sources,
    this.active = false,
    this.waitReason,
    this.chargingOnly,
    this.lowBatteryPause,
    this.thermalPause,
    this.autoSync,
  });

  factory OfflineIndexStatus.parse(Object? value) {
    final map = _map(value);
    final paused = _bool(map['paused']);
    final running = _bool(map['running']);
    final rawState = _string(map['state']);
    final state = rawState.isEmpty ? (paused ? 'paused' : (running ? 'running' : 'idle')) : rawState;
    final completed = _int(map['completed']);
    final total = _int(map['total']);
    var progress = _maybeDouble(map['progress']);
    progress ??= total > 0 ? completed / total : 0.0;
    return OfflineIndexStatus(
      state: state,
      running: running,
      paused: paused,
      completed: completed < 0 ? 0 : completed,
      total: total < 0 ? 0 : total,
      progress: progress.clamp(0.0, 1.0).toDouble(),
      failedCount: _int(map['failedCount']).clamp(0, 1 << 30).toInt(),
      sources: [for (final source in _maps(map['sources'])) OfflineIndexSource.parse(source)],
      active: _maybeBool(map['active']) ?? running,
      waitReason: _nonEmpty(map['waitReason']) ?? _nonEmpty(map['wait_reason']),
      chargingOnly: _maybeBool(map['chargingOnly']),
      lowBatteryPause: _maybeBool(map['lowBatteryPause']),
      thermalPause: _maybeBool(map['thermalPause']),
      autoSync: _maybeBool(map['autoSync']),
    );
  }

  final String state;
  final bool running;
  final bool paused;
  final int completed;
  final int total;
  final double progress;
  final int failedCount;
  final List<OfflineIndexSource> sources;
  final bool active;
  final String? waitReason;
  final bool? chargingOnly;
  final bool? lowBatteryPause;
  final bool? thermalPause;
  final bool? autoSync;

  List<String> get enabledSourceIds => [
    for (final source in sources)
      if (source.enabled) source.id,
  ];
}

class OfflineIndexFailure {
  const OfflineIndexFailure({
    required this.id,
    required this.source,
    required this.sourceId,
    required this.reason,
    required this.message,
    required this.retryable,
    required this.occurredAt,
  });

  factory OfflineIndexFailure.parse(Object? value) {
    final map = _map(value);
    return OfflineIndexFailure(
      id: _string(map['id']),
      source: _string(map['source']),
      sourceId: _string(map['sourceId']),
      reason: _string(map['reason']),
      message: _string(map['message']),
      retryable: _bool(map['retryable']),
      occurredAt: _maybeInt(map['occurredAt']),
    );
  }

  final String id;
  final String source;
  final String sourceId;
  final String reason;
  final String message;
  final bool retryable;
  final int? occurredAt;
}

// ── 存储 ─────────────────────────────────────────────────────────────────────

class OfflineStorageItem {
  const OfflineStorageItem({required this.id, required this.name, required this.bytes, required this.clearable});

  factory OfflineStorageItem.parse(Object? value) {
    final map = _map(value);
    final id = _string(map['id']);
    return OfflineStorageItem(
      id: id,
      name: _string(map['name'], id),
      bytes: _int(map['bytes']).clamp(0, 1 << 62).toInt(),
      clearable: _bool(map['clearable']),
    );
  }

  final String id;
  final String name;
  final int bytes;
  final bool clearable;
}

class OfflineStorageSnapshot {
  const OfflineStorageSnapshot({required this.items, required this.totalBytes});

  factory OfflineStorageSnapshot.parse(Object? value) {
    final map = _map(value);
    final items = [for (final item in _maps(map['items'])) OfflineStorageItem.parse(item)];
    final reported = _maybeInt(map['totalBytes']);
    return OfflineStorageSnapshot(
      items: items,
      totalBytes: (reported ?? items.fold<int>(0, (sum, item) => sum + item.bytes)).clamp(0, 1 << 62).toInt(),
    );
  }

  final List<OfflineStorageItem> items;
  final int totalBytes;
}

// ── 通道适配 ─────────────────────────────────────────────────────────────────

class OfflineChannel {
  OfflineChannel({MethodChannel? channel}) : _channel = channel ?? offlineMethodChannel;

  final MethodChannel _channel;

  Future<Map<String, Object?>> _invoke(String method, [Map<String, Object?>? arguments]) async {
    try {
      final raw = await _channel.invokeMethod<Object?>(method, arguments);
      if (raw is Map) return _map(raw);
      throw OfflineException('BAD_RESPONSE', '$method 返回了无效数据');
    } on MissingPluginException {
      throw const OfflineException('UNAVAILABLE', '当前平台不支持离线功能');
    } on PlatformException catch (failure) {
      throw OfflineException(failure.code, failure.message ?? failure.code, details: failure.details);
    }
  }

  Map<String, Object?> _modelArgs(String id) => <String, Object?>{'id': id};

  Future<List<OfflineModel>> listModels() async {
    final response = await _invoke('models.list');
    return [for (final item in _maps(response['items'])) OfflineModel.parse(item)];
  }

  Future<OfflineModel> modelInfo(String id) async {
    final response = await _invoke('models.info', _modelArgs(id));
    return OfflineModel.parse(response['item']);
  }

  Future<OfflineModel> downloadModel(String id, {String? url}) async {
    final trimmed = url?.trim();
    final response = await _invoke('models.download', <String, Object?>{
      'id': id,
      if (trimmed != null && trimmed.isNotEmpty) 'url': trimmed,
    });
    return OfflineModel.parse(response['item']);
  }

  Future<OfflineModel> pauseModel(String id) async => _modelAction('models.pause', id);

  Future<OfflineModel> resumeModel(String id) async => _modelAction('models.resume', id);

  Future<OfflineModel> cancelModel(String id) async => _modelAction('models.cancel', id);

  Future<OfflineModel> importModel(String id) async => _modelAction('models.import', id);

  Future<OfflineModel> verifyModel(String id) async => _modelAction('models.verify', id);

  Future<OfflineModel> unloadModel(String id) async => _modelAction('models.unload', id);

  Future<OfflineModel> deleteModel(String id) async => _modelAction('models.delete', id);

  Future<OfflineModel> _modelAction(String method, String id) async {
    final response = await _invoke(method, _modelArgs(id));
    return OfflineModel.parse(response['item']);
  }

  Future<OfflineModelTestResult> testModel(String id) async {
    final response = await _invoke('models.test', _modelArgs(id));
    return OfflineModelTestResult.parse(response);
  }

  Future<OfflinePermissionsResult> listPermissions() async {
    final response = await _invoke('permissions.list');
    return OfflinePermissionsResult(
      items: [for (final item in _maps(response['items'])) OfflinePermission.parse(item)],
      extras: [for (final item in _maps(response['extras'])) OfflinePermission.parse(item)],
    );
  }

  Future<OfflinePermission> requestPermission(String id) async {
    final response = await _invoke('permissions.request', _modelArgs(id));
    return OfflinePermission.parse(response['item']);
  }

  Future<bool> openPermissionSettings(String id) async {
    final response = await _invoke('permissions.settings', _modelArgs(id));
    return _bool(response['opened']);
  }

  Future<OfflineIndexStatus> indexStatus() async => OfflineIndexStatus.parse(await _invoke('index.status'));

  Future<OfflineIndexStatus> indexSync() async => OfflineIndexStatus.parse(await _invoke('index.sync'));

  Future<OfflineIndexStatus> indexPause() async => OfflineIndexStatus.parse(await _invoke('index.pause'));

  Future<OfflineIndexStatus> indexResume() async => OfflineIndexStatus.parse(await _invoke('index.resume'));

  Future<OfflineIndexStatus> indexRebuild() async => OfflineIndexStatus.parse(await _invoke('index.rebuild'));

  Future<OfflineIndexStatus> indexClear() async => OfflineIndexStatus.parse(await _invoke('index.clear'));

  Future<OfflineIndexStatus> indexConfigure(
    List<String> enabledSources, {
    bool? chargingOnly,
    bool? lowBatteryPause,
    bool? thermalPause,
    bool? autoSync,
  }) async {
    final response = await _invoke('index.configure', <String, Object?>{
      'enabledSources': enabledSources,
      'chargingOnly': ?chargingOnly,
      'lowBatteryPause': ?lowBatteryPause,
      'thermalPause': ?thermalPause,
      'autoSync': ?autoSync,
    });
    return OfflineIndexStatus.parse(response);
  }

  Future<List<OfflineIndexFailure>> indexFailures() async {
    final response = await _invoke('index.failures');
    return [for (final item in _maps(response['items'])) OfflineIndexFailure.parse(item)];
  }

  Future<OfflineStorageSnapshot> storageStats() async => OfflineStorageSnapshot.parse(await _invoke('storage.stats'));

  Future<OfflineStorageSnapshot> storageClear(String category) async {
    final response = await _invoke('storage.clear', <String, Object?>{'category': category});
    return OfflineStorageSnapshot.parse(response);
  }
}
