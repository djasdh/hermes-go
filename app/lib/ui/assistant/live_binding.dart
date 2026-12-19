import 'dart:async';
import 'dart:io' show Platform;

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../runtime/live_media_host.dart';
import 'assistant_live_state.dart';

/// 首页和系统助理共用一条媒体通道。这里只保存 Node 发来的快照与当前操作的目标。
///
/// 通话生命周期只跟随页面引用计数与真实挂断，不跟随 App 前后台生命周期：
/// 从 Live 页面按 Home 或切到其他应用时保持同一通话、双向语音与手机操控，
/// 返回前台不重连；应用内返回/挂断最后一个页面时只发送一次 `desktop.live.end`。
class LiveBinding extends ChangeNotifier {
  LiveBinding(this.chat, {HermesRuntimeClient? client, LiveMediaHost Function()? mediaHostFactory})
    : _client = client ?? HermesRuntimeClient(),
      _createHost = mediaHostFactory ?? LiveMediaHost.new;

  final HermesChatController chat;
  final HermesRuntimeClient _client;
  final LiveMediaHost Function() _createHost;
  static const _liveAudio = MethodChannel('hermes/live');

  StreamSubscription<Map<Object?, Object?>>? _events;
  LiveMediaHost? _host;
  Map<String, Object?>? _target;
  int _views = 0;
  int _startToken = 0;
  bool _startInFlight = false;
  bool _audioStarted = false;
  Future<void> _audioQueue = Future<void>.value();
  AssistantLiveState state = const AssistantLiveState();
  String? error;
  bool busy = false;

  void attach() {
    if (++_views != 1) return;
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
    if (--_views > 0) return;
    _views = 0;
    _close();
  }

  void _close() {
    _startToken++;
    unawaited(_events?.cancel());
    _events = null;
    _release();
  }

  @override
  void dispose() {
    _close();
    super.dispose();
  }

  void _release() {
    final target = _target;
    final starting = _startInFlight;
    _target = null;
    _startInFlight = false;
    _startToken++;
    _host?.dispose();
    _host = null;
    state = const AssistantLiveState();
    busy = false;
    error = null;
    unawaited(_stopAudio());
    if (starting) _cancelAudioStart();
    // 启动请求还在途时由 _run 在拿到 callId 后补挂断，保证只挂断一次且不遗漏。
    if (target != null && !starting) unawaited(_hangUp(target));
  }

  Future<void> _hangUp(Map<String, Object?> target) async {
    try {
      await _client.bridgeCall('desktop.live.end', {...target});
    } on Object {
      // 运行时可能已经退出，本地音轨由 _release 立即释放。
    }
  }

  Future<T> _audioOp<T>(Future<T> Function() action) {
    final completer = Completer<T>();
    _audioQueue = _audioQueue.then((_) async {
      try {
        completer.complete(await action());
      } catch (failure, stack) {
        completer.completeError(failure, stack);
      }
    });
    return completer.future;
  }

  Map<String, Object?> _audioTarget(Map<String, Object?> target) => {
    if (target['session_id'] != null) 'session_id': target['session_id'],
    if (target['profile'] != null) 'profile': target['profile'],
    if (target['callId'] != null) 'callId': target['callId'],
  };

  /// 测试宿主没有原生实现时直接按“无插件”退化，避免未 mock 的通道永不回复；
  /// 真实设备不设超时，系统权限对话框和冷启动可以一直等待用户/服务完成。
  bool get _skipUnmockedTestChannel {
    if (!Platform.environment.containsKey('FLUTTER_TEST')) return false;
    try {
      final dynamic messenger = ServicesBinding.instance.defaultBinaryMessenger;
      return messenger.checkMockMessageHandler(_liveAudio.name, null) == true;
    } on Object {
      return false;
    }
  }

  Future<Object?> _invokeAudio(String method, [Map<String, Object?>? arguments]) async {
    if (_skipUnmockedTestChannel) return null;
    return _liveAudio.invokeMethod<Object?>(method, arguments);
  }

  void _cancelAudioStart() {
    if (_skipUnmockedTestChannel) return;
    unawaited(_liveAudio.invokeMethod<Object?>('cancel').then<void>((_) {}, onError: (Object _) {}));
  }

  Future<void> _startAudio(Map<String, Object?> target) async {
    try {
      final result = await _invokeAudio('start', _audioTarget(target));
      if (result == null) return;
      if (result == false || (result is Map && result['ok'] == false)) {
        final detail = result is Map ? result['error'] ?? result['reason'] : null;
        throw _LiveAudioException(detail is String && detail.trim().isNotEmpty ? detail.trim() : '无法启动 Live 后台麦克风服务');
      }
      _audioStarted = true;
    } on MissingPluginException {
      // 非 Android 或测试环境没有原生音频服务。
    } on PlatformException catch (failure) {
      throw _LiveAudioException(failure.message?.trim().isNotEmpty == true ? failure.message!.trim() : failure.code);
    }
  }

  Future<void> _updateAudioTarget(Map<String, Object?> target) => _audioOp(() async {
    if (!_audioStarted) return;
    try {
      await _invokeAudio('update', _audioTarget(target));
    } on MissingPluginException {
      // 同上。
    } on PlatformException {
      // 前台服务目标更新失败不打断通话；结束/资源释放仍由 stop/end 处理。
    }
  });

  Future<void> _stopAudio() => _audioOp(() async {
    if (!_audioStarted) return;
    _audioStarted = false;
    try {
      await _invokeAudio('stop');
    } on MissingPluginException {
      // 同上。
    } on PlatformException {
      // 服务可能已经被系统回收或通知挂断，视为已释放。
    }
  });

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
    if (state.callId.isNotEmpty) target['callId'] = state.callId;
    if (!state.active) {
      _target = null;
      unawaited(_stopAudio());
    } else {
      unawaited(_updateAudioTarget(target));
    }
    error = state.error;
    notifyListeners();
  }

  String _describe(Object failure) {
    if (failure is _LiveAudioException) return failure.message;
    if (failure is HermesRuntimeException) return failure.message ?? failure.code;
    if (failure is PlatformException) return failure.message ?? failure.code;
    if (failure is MissingPluginException) return '当前平台不支持 Live 语音';
    return failure.toString();
  }

  static const _settingKeys = ['provider', 'baseUrl', 'model', 'voice'];
  static const _switchKeys = ['voiceOnly', 'phoneControl', 'screenImages', 'screenVideo'];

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
    for (final key in _switchKeys) {
      if (raw[key] == true) map[key] = true;
    }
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
    for (final key in _switchKeys) {
      if (settings[key] is bool) params[key] = settings[key];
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
  Future<void> toggleWatch() => _run('desktop.live.watch');
  Future<void> stopTurn() => _run('desktop.live.stopTurn');
  Future<void> end() => _run('desktop.live.end');

  Future<void> _run(String method) async {
    final starting = method == 'desktop.live.start';
    if (busy || _views == 0 || starting != (_target == null)) return;
    final host = _host ??= _createHost();
    busy = true;
    error = null;
    final startToken = starting ? ++_startToken : 0;
    if (starting) _startInFlight = true;
    notifyListeners();
    Map<String, Object?>? hangUpTarget;
    try {
      if (starting) {
        // 在用户仍处于前台时先启动麦克风前台服务，避免切后台后才申请 while-in-use 权限。
        final knownSession = chat.sessionId;
        final provisional = <String, Object?>{
          if (knownSession != null && knownSession.isNotEmpty) 'session_id': knownSession,
          'profile': chat.currentProfile,
        };
        final audioReady = await _audioOp(() async {
          if (host != _host) return false;
          await _startAudio(provisional);
          return true;
        });
        if (!audioReady || host != _host) return;

        final session = await chat.ensureSession();
        if (host != _host) {
          unawaited(_stopAudio());
          return;
        }
        if (session == null || session.isEmpty) throw StateError(chat.error ?? '没有可用会话');
        final target = <String, Object?>{'session_id': session, 'profile': chat.currentProfile};
        _target = target;
        unawaited(_updateAudioTarget(target));

        final result = await _client.bridgeCall(method, {...target});
        final callId = result is Map && result['callId'] is String ? result['callId'] as String : null;
        if (callId != null) target['callId'] = callId;
        if (host != _host) {
          // 页面在启动 RPC 期间已退出：若服务端创建了通话，这里补一次挂断。
          if (callId != null) hangUpTarget = Map<String, Object?>.from(target);
          return;
        }
        if (_target != target) {
          // 启动期间已收到 idle（例如通知栏挂断）：通话已结束，只收本地资源。
          unawaited(_stopAudio());
          return;
        }
        if (callId != null) unawaited(_updateAudioTarget(target));
      } else {
        final target = _target!;
        final result = await _client.bridgeCall(method, {
          ...target,
          if (method == 'desktop.live.watch') 'enabled': !state.watching,
        });
        if (method == 'desktop.live.watch' && result == false) throw StateError('当前通话无法切换屏幕共享');
      }
    } catch (failure) {
      if (host == _host) {
        if (starting) {
          _target = null;
          unawaited(_stopAudio());
        }
        error = _describe(failure);
      }
    } finally {
      if (starting && _startToken == startToken) _startInFlight = false;
      if (host == _host) {
        busy = false;
        notifyListeners();
      }
      if (hangUpTarget != null) {
        unawaited(_stopAudio());
        unawaited(_hangUp(hangUpTarget));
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

class _LiveAudioException implements Exception {
  const _LiveAudioException(this.message);

  final String message;

  @override
  String toString() => message;
}
