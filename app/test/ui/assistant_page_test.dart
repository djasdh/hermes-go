import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/runtime/live_media_host.dart';
import 'package:hermes_go/ui/assistant/hermes_assistant_page.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/assistant/live_settings_page.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';

import '../phone/support.dart';

class _RuntimeCall {
  const _RuntimeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

class _FakeRuntime extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  final calls = <_RuntimeCall>[];
  final desktopAnswers = <Map<String, Object?>>[];
  bool denyNextLiveStart = false;
  Future<void>? liveStartGate;
  Object? settingsError;
  int _version = 0;

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connected',
    canonical: true,
    profileId: 'default',
  );

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_RuntimeCall(method, safe));
    if (method == 'desktop.request') {
      final gatewayMethod = safe['method'] as String? ?? '';
      final raw = safe['params'];
      final gatewayParams = raw is Map ? raw.cast<String, Object?>() : const <String, Object?>{};
      return _gateway(gatewayMethod, gatewayParams);
    }
    if (method == 'desktop.answer') {
      desktopAnswers.add(safe);
      _emitDesktopChanged(patch: const {'prompts': <Object?>[]});
      return true;
    }
    if (method == 'desktop.live.settings.get') {
      if (settingsError != null) throw settingsError!;
      return {
        'provider': 'gateway',
        'baseUrl': 'https://api.openai.com/v1',
        'model': 'gpt-realtime',
        'voice': 'marin',
        'hasApiKey': false,
      };
    }
    if (method == 'desktop.live.settings.set') {
      return {
        'provider': safe['provider'] ?? 'gateway',
        'baseUrl': safe['baseUrl'] ?? 'https://api.openai.com/v1',
        'model': safe['model'] ?? 'gpt-realtime',
        'voice': safe['voice'] ?? 'marin',
        'hasApiKey': (safe['apiKey'] as String?)?.isNotEmpty ?? false,
      };
    }
    if (method == 'desktop.live.start') {
      final gate = liveStartGate;
      if (gate != null) await gate;
      if (denyNextLiveStart) {
        denyNextLiveStart = false;
        throw const HermesRuntimeException('PERMISSION_DENIED', '需要麦克风权限');
      }
      return {'callId': 'call-1'};
    }
    if (method == 'desktop.live.end') {
      emitLive(status: 'idle');
      return true;
    }
    if (method == 'desktop.live.mute' || method == 'desktop.live.stopTurn') return true;
    return null;
  }

  Future<Map<Object?, Object?>> _gateway(String method, Map<String, Object?> params) async {
    switch (method) {
      case 'model.options':
        return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
      case 'commands.catalog':
        return {'pairs': <Object?>[], 'categories': <Object?>[]};
      case 'config.get':
        return {'value': params['key'] == 'yolo' ? '0' : 'manual'};
      case 'approval.pending':
        return {'approvals': <Object?>[]};
      case 'session.list':
        return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
      case 'session.most_recent':
        return {'session_id': null};
      case 'session.create':
        _version = 1;
        return {
          'session_id': 'chat-1',
          'stored_session_id': 'chat-1',
          'info': {'approval_mode': 'manual'},
          'desktopState': {
            'epoch': 'epoch-1',
            'profile': 'default',
            'session_id': 'chat-1',
            'stored_session_id': 'chat-1',
            'version': 1,
            'state': {
              'messages': <Object?>[],
              'busy': false,
              'model': 'm0',
              'provider': 'auto',
              'revision': 0,
              'executionGeneration': 0,
              'title': '',
              'prompts': <Object?>[],
              'queue': <Object?>[],
            },
          },
        };
      case 'prompt.submit':
        final text = params['text'] is String ? params['text'] as String : '';
        _emitDesktopChanged(
          patch: const {'busy': true, 'executionGeneration': 1, 'queue': <Object?>[]},
          messageTail: [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': text},
              ],
            },
          ],
        );
        return {'execution_generation': 1};
      case 'session.interrupt':
        return {'execution_generation': 1};
      default:
        return <Object?, Object?>{};
    }
  }

  void setPrompts(List<Map<String, Object?>> prompts) {
    _emitDesktopChanged(patch: {'prompts': prompts});
  }

  void _emitDesktopChanged({Map<String, Object?> patch = const {}, List<Object?>? messageTail}) {
    final base = _version;
    _version += 1;
    final data = <String, Object?>{
      'epoch': 'epoch-1',
      'profile': 'default',
      'session_id': 'chat-1',
      'stored_session_id': 'chat-1',
      'baseVersion': base,
      'version': _version,
      'patch': patch,
    };
    if (messageTail != null) {
      data['messageStart'] = 0;
      data['messageTail'] = messageTail;
    }
    emitBridge('desktop.changed', data);
  }

  void emitLive({required String status, bool muted = false, String caption = '', String? error}) {
    emitBridge('desktop.live.changed', {
      'callId': 'call-1',
      'status': status,
      'muted': muted,
      'caption': caption,
      'error': error ?? '',
    });
  }

  void emitBridge(String event, Map<Object?, Object?> data) {
    _events.add({'type': 'bridge', 'event': event, 'data': data});
  }

  List<Map<String, Object?>> gatewayParams(String method) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == method)
        (call.params['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{},
  ];

  List<Map<String, Object?>> liveParams(String method) => [
    for (final call in calls)
      if (call.method == method) call.params,
  ];

  Future<void> close() => _events.close();
}

class _FakeMediaHost extends LiveMediaHost {
  final handled = <Map<Object?, Object?>>[];
  int disposed = 0;

  @override
  Future<void> handle(Map<Object?, Object?> data) async {
    handled.add(Map<Object?, Object?>.from(data));
  }

  @override
  void dispose() {
    disposed += 1;
  }
}

Future<void> _pumpFrames(WidgetTester tester, {int frames = 6}) async {
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 80));
  }
}

Widget _app(Widget home) {
  return ProviderScope(
    child: MaterialApp(
      theme: buildLightTheme(accent: AppAccent.rhine),
      darkTheme: buildDarkTheme(accent: AppAccent.rhine),
      home: home,
    ),
  );
}

void main() {
  testWidgets('Live 设置遇到旧运行时显示可读错误而不带 Bad state 前缀', (tester) async {
    final runtime = _FakeRuntime()
      ..settingsError = const HermesRuntimeException(
        'UNKNOWN_METHOD',
        'Unknown bridge method: desktop.live.settings.get',
      );
    final controller = HermesChatController(client: runtime);
    final live = LiveBinding(controller, client: runtime);
    addTearDown(() async {
      live.dispose();
      controller.dispose();
      await runtime.close();
    });
    await tester.pumpWidget(_app(LiveSettingsPage(live: live)));
    await tester.pumpAndSettle();
    expect(find.textContaining('Unknown bridge method: desktop.live.settings.get'), findsOneWidget);
    expect(find.textContaining('Bad state'), findsNothing);
  });

  testWidgets('首页 Live 与系统助理共享同一通话，最后一个页面退出才释放媒体', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    final hosts = <_FakeMediaHost>[];
    const channel = MethodChannel('hermes/assistant');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    var launch = false;
    messenger.setMockMethodCallHandler(channel, (call) async => call.method == 'takeLaunch' && launch);
    addTearDown(() async {
      messenger.setMockMethodCallHandler(channel, null);
      controller.dispose();
      await runtime.close();
    });
    await tester.pumpWidget(
      _app(
        HermesHomePage(
          controller: controller,
          liveClient: runtime,
          mediaHostFactory: () {
            final host = _FakeMediaHost();
            hosts.add(host);
            return host;
          },
        ),
      ),
    );
    await _pumpFrames(tester);
    await tester.tap(find.text('Live'));
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    await tester.tap(find.byTooltip('Live 设置'));
    await _pumpFrames(tester);
    expect(find.byKey(const ValueKey('live-settings-page')), findsOneWidget);
    expect(find.text('OpenAI 兼容'), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('live-settings-back')));
    await _pumpFrames(tester);
    expect(find.text('开始 Live'), findsOneWidget);
    await tester.tap(find.text('开始 Live'));
    await _pumpFrames(tester);
    runtime.emitLive(status: 'listening', caption: '共享字幕');
    await tester.pump();
    expect(find.text('共享字幕'), findsOneWidget);
    launch = true;
    await messenger.handlePlatformMessage(
      'hermes/assistant',
      const StandardMethodCodec().encodeMethodCall(const MethodCall('show')),
      null,
    );
    await _pumpFrames(tester);
    expect(find.byType(HermesAssistantPage), findsOneWidget);
    expect(find.text('共享字幕'), findsOneWidget);
    runtime.emitBridge('desktop.live.media', {'callId': 'call-1', 'op': 'send', 'text': 'one'});
    expect(hosts.single.handled, hasLength(1));
    await tester.tap(find.byTooltip('退出助理'));
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end'), isEmpty);
    expect(hosts.single.disposed, 0);
    await tester.tap(find.text('静音'));
    await tester.pump();
    expect(runtime.liveParams('desktop.live.mute').single['callId'], 'call-1');
    await tester.tap(find.byTooltip('返回'));
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end').single['callId'], 'call-1');
    expect(hosts.single.disposed, 1);
  });

  testWidgets('assistant route shares shell controller, sends, handles approval and finishes', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    final host = _FakeMediaHost();
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });

    const channel = MethodChannel('hermes/assistant');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final platformCalls = <MethodCall>[];
    var takeLaunch = false;
    messenger.setMockMethodCallHandler(channel, (call) async {
      platformCalls.add(call);
      if (call.method == 'takeLaunch') return takeLaunch;
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    FakePhoneNative().install();

    await tester.pumpWidget(
      _app(HermesHomePage(controller: controller, liveClient: runtime, mediaHostFactory: () => host)),
    );
    await _pumpFrames(tester, frames: 3);

    expect(find.byType(HermesHomePage), findsOneWidget);
    expect(find.byType(HermesAssistantPage), findsNothing);
    expect(platformCalls.where((call) => call.method == 'takeLaunch'), isNotEmpty);

    // 系统入口先调 show（返回 true）；页面再调 takeLaunch -> true 打开路由。
    takeLaunch = true;
    const codec = StandardMethodCodec();
    final response = await messenger.handlePlatformMessage(
      'hermes/assistant',
      codec.encodeMethodCall(const MethodCall('show')),
      null,
    );
    expect(response, isNotNull);
    expect(codec.decodeEnvelope(response!), isTrue);
    await _pumpFrames(tester);

    expect(find.byType(HermesAssistantPage), findsOneWidget);
    expect(find.text('助理'), findsOneWidget);
    expect(find.text('开始 Live'), findsOneWidget);

    // 重复 show 不会叠加第二个独立路由。
    await messenger.handlePlatformMessage('hermes/assistant', codec.encodeMethodCall(const MethodCall('show')), null);
    await _pumpFrames(tester);
    expect(find.byType(HermesAssistantPage), findsOneWidget);

    // 无会话时发送消息：合理建立会话后提交，并渲染消息。
    await tester.enterText(find.byKey(const ValueKey('assistant-composer')), '帮我看看');
    await tester.pump();
    await tester.tap(find.byTooltip('发送'));
    await _pumpFrames(tester);

    expect(runtime.gatewayParams('session.create'), hasLength(1));
    final submit = runtime.gatewayParams('prompt.submit').single;
    expect(submit['session_id'], 'chat-1');
    expect(submit['text'], '帮我看看');
    expect(controller.sessionId, 'chat-1');
    expect(find.text('帮我看看'), findsOneWidget);

    // 任务运行中发送键变为停止键，走同一个 controller。
    expect(find.byTooltip('停止'), findsOneWidget);
    await tester.tap(find.byTooltip('停止'));
    await _pumpFrames(tester);
    expect(runtime.gatewayParams('session.interrupt'), hasLength(1));
    expect(find.text('已请求停止当前任务'), findsOneWidget);

    // 待处理审批：直接通过共享 controller 响应并移除。
    runtime.setPrompts([
      {
        'kind': 'approval',
        'prompt_id': 'p1',
        'session_id': 'chat-1',
        'execution_generation': 1,
        'approvalKind': 'command',
        'command': 'echo hi',
        'choices': ['once', 'deny'],
      },
    ]);
    await tester.pump();
    expect(find.text('需要授权：执行命令'), findsOneWidget);
    await tester.tap(find.text('允许一次'));
    await _pumpFrames(tester);
    expect(runtime.desktopAnswers, hasLength(1));
    expect(runtime.desktopAnswers.single['answer'], 'once');
    expect(find.text('需要授权：执行命令'), findsNothing);

    // 退出：调 finish 并恢复主界面；主对话页复用同一 controller 的消息。
    await tester.tap(find.byKey(const ValueKey('assistant-exit')));
    await _pumpFrames(tester, frames: 8);
    expect(find.byType(HermesAssistantPage), findsNothing);
    expect(find.byType(HermesHomePage), findsOneWidget);
    expect(platformCalls.where((call) => call.method == 'finish'), hasLength(1));

    expect(find.text('帮我看看'), findsOneWidget);
  });

  testWidgets('assistant live renders node state, forwards media, retries denied start and cleans up', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    final hosts = <_FakeMediaHost>[];
    var exitCount = 0;
    final live = LiveBinding(
      controller,
      client: runtime,
      mediaHostFactory: () {
        final host = _FakeMediaHost();
        hosts.add(host);
        return host;
      },
    );
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () => exitCount += 1)));
    await tester.pump();

    expect(hosts, hasLength(1));
    expect(find.text('开始 Live'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.start').single, {'session_id': 'chat-1', 'profile': 'default'});
    // 尚未收到 Node 全量状态前不乐观改状态。
    expect(find.text('开始 Live'), findsOneWidget);

    runtime.emitLive(status: 'listening', caption: '你好，我在听');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);
    expect(find.text('你好，我在听'), findsOneWidget);
    expect(find.text('静音'), findsOneWidget);
    expect(find.text('开始 Live'), findsNothing);

    runtime.emitBridge('desktop.live.media', {'callId': 'call-1', 'op': 'send', 'text': 'hi'});
    await tester.pump();
    expect(hosts.single.handled, hasLength(1));
    expect(hosts.single.handled.single['op'], 'send');
    expect(hosts.single.handled.single['text'], 'hi');

    // 全量状态替换：静音/字幕/状态都来自 Node。
    runtime.emitLive(status: 'speaking', muted: true, caption: '正在回答');
    await tester.pump();
    expect(find.text('回答中'), findsOneWidget);
    expect(find.text('正在回答'), findsOneWidget);
    expect(find.text('取消静音'), findsOneWidget);
    expect(find.text('已静音'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('assistant-live-mute')));
    await tester.pump();
    expect(runtime.liveParams('desktop.live.mute').single, {
      'callId': 'call-1',
      'session_id': 'chat-1',
      'profile': 'default',
    });
    // 按钮只调 RPC；未收到 Node changed 前界面仍是上一份全量状态。
    expect(find.text('取消静音'), findsOneWidget);
    runtime.emitLive(status: 'speaking', muted: false, caption: '正在回答');
    await tester.pump();
    expect(find.text('静音'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('assistant-live-stop-turn')));
    await tester.pump();
    expect(runtime.liveParams('desktop.live.stopTurn').single, {
      'callId': 'call-1',
      'session_id': 'chat-1',
      'profile': 'default',
    });

    await tester.tap(find.byKey(const ValueKey('assistant-live-end')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(find.text('开始 Live'), findsOneWidget);

    // 权限拒绝：展示错误与重试入口，不自动开麦/静音。
    runtime.denyNextLiveStart = true;
    final muteCallsBefore = runtime.liveParams('desktop.live.mute').length;
    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(find.text('需要麦克风权限'), findsOneWidget);
    expect(find.text('重试'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.mute'), hasLength(muteCallsBefore));

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.start'), hasLength(3));
    expect(runtime.liveParams('desktop.live.mute'), hasLength(muteCallsBefore));
    expect(hosts, hasLength(1));
    runtime.emitLive(status: 'listening', caption: '重试成功');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);

    // 按 Home / 切到其他应用：保持同一通话、媒体与页面，不挂断也不重连。
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(hosts.single.disposed, 0);
    expect(find.text('聆听中'), findsOneWidget);

    // 后台期间双向媒体事件继续走同一个薄层。
    runtime.emitBridge('desktop.live.media', {'callId': 'call-1', 'op': 'send', 'text': '后台消息'});
    await tester.pump();
    expect(hosts.single.handled, hasLength(2));
    expect(hosts.single.handled.last['text'], '后台消息');

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await _pumpFrames(tester);
    expect(find.text('聆听中'), findsOneWidget);
    expect(find.text('重试成功'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(runtime.liveParams('desktop.live.start'), hasLength(3));
    expect(hosts, hasLength(1));

    // 退出页面：结束 Live 一次、释放薄层并回调退出。
    await tester.tap(find.byKey(const ValueKey('assistant-exit')));
    await tester.pumpWidget(const SizedBox());
    await tester.pumpAndSettle();
    expect(exitCount, 1);
    expect(runtime.liveParams('desktop.live.end'), hasLength(2));
    expect(hosts.single.disposed, 1);
  });

  testWidgets('Live 前后台保持同一通话，返回手势退出只挂断一次并停止原生收音', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    final hosts = <_FakeMediaHost>[];
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      return call.method == 'stop' ? null : const {'ok': true};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    await tester.pumpWidget(
      _app(
        HermesHomePage(
          controller: controller,
          liveClient: runtime,
          mediaHostFactory: () {
            final host = _FakeMediaHost();
            hosts.add(host);
            return host;
          },
        ),
      ),
    );
    await _pumpFrames(tester);
    await tester.tap(find.text('Live'));
    await _pumpFrames(tester);
    await tester.tap(find.text('开始 Live'));
    await _pumpFrames(tester);
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(1));
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));

    runtime.emitLive(status: 'listening', caption: '保持通话');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);

    // 直接按 Home / 切其他应用：不挂断、不释放媒体；回前台不重连。
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end'), isEmpty);
    expect(hosts.single.disposed, 0);
    runtime.emitBridge('desktop.live.media', {'callId': 'call-1', 'op': 'send', 'text': '后台媒体'});
    await tester.pump();
    expect(hosts.single.handled.single['text'], '后台媒体');
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await _pumpFrames(tester);
    expect(find.text('聆听中'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));
    expect(runtime.liveParams('desktop.live.end'), isEmpty);
    expect(audioCalls.where((call) => call.method == 'stop'), isEmpty);

    // 应用内返回手势退出：只挂断一次并停止前台服务、释放媒体薄层。
    await tester.binding.handlePopRoute();
    await _pumpFrames(tester, frames: 10);
    expect(find.text('开始 Live'), findsNothing);
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(runtime.liveParams('desktop.live.end').single['callId'], 'call-1');
    expect(hosts.single.disposed, 1);
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));
  });

  testWidgets('原生麦克风服务启动失败显示错误且不连接，恢复后可重试', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    var failAudioStart = true;
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      if (call.method == 'start' && failAudioStart) {
        throw PlatformException(code: 'LIVE_AUDIO_START_FAILED', message: '麦克风前台服务启动失败');
      }
      return call.method == 'stop' ? null : const {'ok': true};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    final host = _FakeMediaHost();
    final live = LiveBinding(controller, client: runtime, mediaHostFactory: () => host);
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () {})));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(find.text('麦克风前台服务启动失败'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    expect(find.text('重试'), findsOneWidget);

    // 原生服务已启动但桥接拒绝开麦时，立即停止麦克风前台服务且保持错误可重试。
    failAudioStart = false;
    runtime.denyNextLiveStart = true;
    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(find.text('需要麦克风权限'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.start'), hasLength(2));
    runtime.emitLive(status: 'listening', caption: '重试成功');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(3));

    // 结束通话释放前台服务；开始失败后不遗留录音服务。
    await tester.tap(find.byKey(const ValueKey('assistant-live-end')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(2));
  });

  testWidgets('启动请求在途时退出页面会补挂断一次并释放资源', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      return call.method == 'stop' ? null : const {'ok': true};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    final gate = Completer<void>();
    runtime.liveStartGate = gate.future;
    final host = _FakeMediaHost();
    final live = LiveBinding(controller, client: runtime, mediaHostFactory: () => host);
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () {})));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pump();
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));

    // 启动 RPC 尚未返回时退出页面。
    await tester.pumpWidget(const SizedBox());
    await tester.pump();
    expect(runtime.liveParams('desktop.live.end'), isEmpty);
    expect(host.disposed, 1);

    gate.complete();
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(runtime.liveParams('desktop.live.end').single['callId'], 'call-1');
    expect(runtime.liveParams('desktop.live.end').single['session_id'], 'chat-1');
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));
    expect(host.disposed, 1);
  });

  testWidgets('首次使用等待真实麦克风权限和冷启动超过250ms，不提前开麦也不超时中止', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    final permissionAndColdStart = Completer<Object?>();
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      switch (call.method) {
        case 'start':
          return permissionAndColdStart.future;
        case 'stop':
          return null;
        default:
          return const {'ok': true};
      }
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    final host = _FakeMediaHost();
    final live = LiveBinding(controller, client: runtime, mediaHostFactory: () => host);
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () {})));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pump();
    // 真实系统权限对话框可能停留很久：超过旧 250ms 超时仍必须继续等待，不启动 RPC/不静默停止服务。
    await tester.pump(const Duration(milliseconds: 500));
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'stop'), isEmpty);
    expect(audioCalls.where((call) => call.method == 'cancel'), isEmpty);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    expect(find.text('开始 Live'), findsOneWidget);

    permissionAndColdStart.complete(const {'ok': true});
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(1));
    runtime.emitLive(status: 'listening', caption: '首次授权成功');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);
    expect(find.text('首次授权成功'), findsOneWidget);

    await tester.pumpWidget(const SizedBox());
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));
  });

  testWidgets('首次麦克风权限被拒绝显示可读错误且可再次请求重试', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    var starts = 0;
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      if (call.method == 'start') {
        starts++;
        if (starts == 1) {
          throw PlatformException(
            code: 'LIVE_AUDIO_PERMISSION_DENIED',
            message: '需要麦克风权限才能使用 Live',
          );
        }
        return const {'ok': true};
      }
      return call.method == 'stop' ? null : const {'ok': true};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    final host = _FakeMediaHost();
    final live = LiveBinding(controller, client: runtime, mediaHostFactory: () => host);
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () {})));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(find.text('需要麦克风权限才能使用 Live'), findsOneWidget);
    expect(find.text('重试'), findsOneWidget);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    expect(audioCalls.where((call) => call.method == 'stop'), isEmpty);

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.start'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(2));
    runtime.emitLive(status: 'listening', caption: '授权后重试成功');
    await tester.pump();
    expect(find.text('聆听中'), findsOneWidget);
    expect(find.text('授权后重试成功'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('assistant-live-end')));
    await tester.pumpAndSettle();
    expect(runtime.liveParams('desktop.live.end'), hasLength(1));
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));
  });

  testWidgets('权限对话框/冷启动未完成时退出页面会取消启动且不误开通话或残留服务', (tester) async {
    final runtime = _FakeRuntime();
    final controller = HermesChatController(client: runtime);
    addTearDown(() async {
      controller.dispose();
      await runtime.close();
    });
    await controller.initialize();
    expect(await controller.ensureSession(), 'chat-1');

    const liveAudio = MethodChannel('hermes/live');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final audioCalls = <MethodCall>[];
    final pendingStart = Completer<Object?>();
    messenger.setMockMethodCallHandler(liveAudio, (call) async {
      audioCalls.add(call);
      switch (call.method) {
        case 'start':
          return pendingStart.future;
        case 'stop':
          return null;
        default:
          return const {'ok': true};
      }
    });
    addTearDown(() => messenger.setMockMethodCallHandler(liveAudio, null));

    final host = _FakeMediaHost();
    final live = LiveBinding(controller, client: runtime, mediaHostFactory: () => host);
    addTearDown(live.dispose);
    await tester.pumpWidget(_app(HermesAssistantPage(live: live, onExit: () {})));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('assistant-live-start')));
    await tester.pump();
    expect(audioCalls.where((call) => call.method == 'start'), hasLength(1));

    // 用户还在看权限对话框/服务冷启动时退出页面：立即发 cancel，不等待启动完成。
    await tester.pumpWidget(const SizedBox());
    await tester.pump();
    expect(audioCalls.where((call) => call.method == 'cancel'), hasLength(1));
    expect(host.disposed, 1);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    expect(runtime.liveParams('desktop.live.end'), isEmpty);

    // 模拟取消后原生仍迟到返回成功：Flutter 必须自行补 stop，且绝不发起 Live 会话。
    pendingStart.complete(const {'ok': true});
    await _pumpFrames(tester);
    expect(runtime.liveParams('desktop.live.start'), isEmpty);
    expect(runtime.liveParams('desktop.live.end'), isEmpty);
    expect(audioCalls.where((call) => call.method == 'stop'), hasLength(1));
    expect(host.disposed, 1);
  });
}
