import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../runtime/live_media_host.dart';
import 'assistant_live_state.dart';

/// 首页和系统助理共用一条媒体通道。这里只保存 Node 发来的快照与当前操作的目标。
class LiveBinding extends ChangeNotifier with WidgetsBindingObserver {
  LiveBinding(this.chat, {HermesRuntimeClient? client, LiveMediaHost Function()? mediaHostFactory})
    : _client = client ?? HermesRuntimeClient(),
      _createHost = mediaHostFactory ?? LiveMediaHost.new;

  final HermesChatController chat;
  final HermesRuntimeClient _client;
  final LiveMediaHost Function() _createHost;
  StreamSubscription<Map<Object?, Object?>>? _events;
  LiveMediaHost? _host;
  Map<String, Object?>? _target;
  int _views = 0;
  AssistantLiveState state = const AssistantLiveState();
  String? error;
  bool busy = false;

  void attach() {
    if (++_views != 1) return;
    WidgetsBinding.instance.addObserver(this);
    _host = _createHost();
    _events = _client.events.listen(
      _onEvent,
      onError: (Object failure) {
        _release();
        error = _describe(failure);
        notifyListeners();
      },
    );
  }

  void detach() {
    if (--_views != 0) return;
    _close();
  }

  void _close() {
    WidgetsBinding.instance.removeObserver(this);
    unawaited(_events?.cancel());
    _events = null;
    _release();
  }

  @override
  void dispose() {
    _close();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.hidden || state == AppLifecycleState.paused || state == AppLifecycleState.detached) {
      _release();
      notifyListeners();
    }
  }

  void _release() {
    final target = _target;
    _target = null;
    if (target != null) unawaited(_hangUp(target));
    _host?.dispose();
    _host = null;
    state = const AssistantLiveState();
    busy = false;
    error = null;
  }

  Future<void> _hangUp(Map<String, Object?> target) async {
    try {
      await _client.bridgeCall('desktop.live.end', target);
    } on Object {
      // 运行时可能已经退出，本地音轨由 _release 立即释放。
    }
  }

  void _onEvent(Map<Object?, Object?> event) {
    if (event['type'] == 'status') {
      final status = event['status'];
      if (_target != null && status is Map && status['bridgeReady'] == false) {
        _release();
        error = 'Hermes 运行时已断开';
        notifyListeners();
      }
      return;
    }
    final data = event['data'];
    if (event['type'] != 'bridge' || data is! Map) return;
    final target = _target;
    if (event['event'] == 'desktop.live.media') {
      if (data['op'] == 'close' || (target != null && data['callId'] == target['callId'])) {
        unawaited(_host?.handle(data.cast<Object?, Object?>()));
      }
      return;
    }
    if (event['event'] != 'desktop.live.changed' || target == null) return;
    for (final key in ['callId', 'session_id', 'profile']) {
      if (target[key] != null && data[key] != null && target[key] != data[key]) return;
    }
    state = AssistantLiveState.fromMap(data.cast<Object?, Object?>());
    target['callId'] = state.callId;
    if (!state.active) _target = null;
    error = state.error;
    notifyListeners();
  }

  String _describe(Object failure) {
    if (failure is HermesRuntimeException) return failure.message ?? failure.code;
    if (failure is PlatformException) return failure.message ?? failure.code;
    if (failure is MissingPluginException) return '当前平台不支持 Live 语音';
    return failure.toString();
  }

  static const _settingKeys = ['provider', 'baseUrl', 'model', 'voice'];

  Map<String, dynamic> _parseSettings(Object? raw) {
    if (raw is! Map) throw StateError('Live 设置响应无效');
    final map = <String, dynamic>{
      'provider': 'gateway',
      'baseUrl': 'https://api.openai.com/v1',
      'model': 'gpt-realtime',
      'voice': 'marin',
    };
    for (final key in _settingKeys) {
      final value = raw[key];
      if (value is String) map[key] = value;
    }
    map['hasApiKey'] = raw['hasApiKey'] == true;
    return map;
  }

  Future<Map<String, dynamic>> loadSettings() async {
    try {
      return _parseSettings(await _client.bridgeCall('desktop.live.settings.get', const {}));
    } on Object catch (failure) {
      throw _LiveSettingsException(_describe(failure));
    }
  }

  /// 仅传递用户实际编辑的字段；空白 apiKey 不发送，避免覆盖已保存密钥。
  Future<Map<String, dynamic>> saveSettings(Map<String, dynamic> settings) async {
    final params = <String, Object?>{};
    for (final key in _settingKeys) {
      final value = settings[key];
      if (value is String) params[key] = value;
    }
    final apiKey = settings['apiKey'];
    if (apiKey is String) {
      // 页面仅在填写新密钥或明确清除时携带该字段；空串表示清除。
      params['apiKey'] = apiKey.trim();
    } else if (settings['clearApiKey'] == true) {
      params['apiKey'] = '';
    }
    try {
      return _parseSettings(await _client.bridgeCall('desktop.live.settings.set', params));
    } on Object catch (failure) {
      throw _LiveSettingsException(_describe(failure));
    }
  }

  Future<void> start() => _run('desktop.live.start');
  Future<void> toggleMute() => _run('desktop.live.mute');
  Future<void> stopTurn() => _run('desktop.live.stopTurn');
  Future<void> end() => _run('desktop.live.end');

  Future<void> _run(String method) async {
    final starting = method == 'desktop.live.start';
    if (busy || _views == 0 || starting != (_target == null)) return;
    final host = _host ??= _createHost();
    busy = true;
    error = null;
    notifyListeners();
    try {
      if (starting) {
        final session = await chat.ensureSession();
        if (host != _host) return;
        if (session == null || session.isEmpty) throw StateError(chat.error ?? '没有可用会话');
        _target = {'session_id': session, 'profile': chat.currentProfile};
      }
      final target = _target!;
      final result = await _client.bridgeCall(method, {...target});
      if (starting && result is Map && result['callId'] is String) target['callId'] = result['callId'];
    } catch (failure) {
      if (host != _host) return;
      if (starting) _target = null;
      error = _describe(failure);
    } finally {
      if (host == _host) {
        busy = false;
        notifyListeners();
      }
    }
  }
}

class _LiveSettingsException implements Exception {
  const _LiveSettingsException(this.message);

  final String message;

  @override
  String toString() => message;
}
