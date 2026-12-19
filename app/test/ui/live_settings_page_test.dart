import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/assistant/live_settings_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';

class _FakeLiveBinding implements LiveBinding {
  _FakeLiveBinding({Map<String, dynamic>? initial})
    : loadResult = initial != null ? Map<String, dynamic>.from(initial) : gatewaySettings();

  static Map<String, dynamic> gatewaySettings({
    String baseUrl = 'https://api.openai.com/v1',
    String model = 'gpt-realtime',
    String voice = 'marin',
    bool hasApiKey = false,
  }) => {'provider': 'gateway', 'baseUrl': baseUrl, 'model': model, 'voice': voice, 'hasApiKey': hasApiKey};

  static Map<String, dynamic> openAiSettings({
    String baseUrl = 'https://api.openai.com/v1',
    String model = 'gpt-realtime',
    String voice = 'marin',
    bool hasApiKey = true,
  }) => {'provider': 'openai', 'baseUrl': baseUrl, 'model': model, 'voice': voice, 'hasApiKey': hasApiKey};

  static Map<String, dynamic> aliyunSettings({
    String baseUrl = 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    String model = 'qwen3.8-omni-flash-realtime',
    String voice = 'Tina',
    bool hasApiKey = true,
  }) => {'provider': 'aliyun', 'baseUrl': baseUrl, 'model': model, 'voice': voice, 'hasApiKey': hasApiKey};

  Map<String, dynamic> loadResult;
  Object? loadError;
  Object? saveError;
  int loadCalls = 0;
  final saveCalls = <Map<String, dynamic>>[];
  Completer<Map<String, dynamic>>? loadCompleter;
  Map<String, dynamic> Function(Map<String, dynamic> settings)? saveResponder;

  @override
  Future<Map<String, dynamic>> loadSettings() async {
    loadCalls += 1;
    final gate = loadCompleter;
    if (gate != null) return gate.future;
    final error = loadError;
    if (error != null) throw error;
    return Map<String, dynamic>.from(loadResult);
  }

  @override
  Future<Map<String, dynamic>> saveSettings(Map<String, dynamic> settings) async {
    final snapshot = Map<String, dynamic>.from(settings);
    saveCalls.add(snapshot);
    final error = saveError;
    if (error != null) throw error;
    final responder = saveResponder;
    if (responder != null) return responder(snapshot);
    final merged = Map<String, dynamic>.from(loadResult)..addAll(snapshot);
    merged.remove('apiKey');
    if (snapshot.containsKey('apiKey')) {
      merged['hasApiKey'] = (snapshot['apiKey'] as String).isNotEmpty;
    }
    loadResult = Map<String, dynamic>.from(merged);
    return merged;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Widget _app(_FakeLiveBinding live, {ThemeData? theme}) {
  return MaterialApp(
    theme: theme ?? buildLightTheme(accent: AppAccent.rhine),
    home: LiveSettingsPage(live: live),
  );
}

void _usePhoneSurface(WidgetTester tester, {Size logicalSize = const Size(390, 844)}) {
  tester.view.physicalSize = Size(logicalSize.width * 3, logicalSize.height * 3);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);
}

Future<void> _openPage(WidgetTester tester, _FakeLiveBinding live, {ThemeData? theme}) async {
  await tester.pumpWidget(_app(live, theme: theme));
  await tester.pumpAndSettle();
}

Future<void> _tapKey(WidgetTester tester, String key) async {
  final finder = find.byKey(ValueKey<String>(key));
  await tester.ensureVisible(finder);
  await tester.pumpAndSettle();
  await tester.tap(finder);
  await tester.pumpAndSettle();
}

Future<void> _enterKey(WidgetTester tester, String key, String text) async {
  final finder = find.byKey(ValueKey<String>(key));
  await tester.ensureVisible(finder);
  await tester.pumpAndSettle();
  await tester.enterText(finder, text);
  await tester.pump();
}

Future<void> _selectProvider(WidgetTester tester, String label) async {
  final segment = find.descendant(
    of: find.byKey(const ValueKey<String>('live-settings-provider')),
    matching: find.text(label),
  );
  await tester.ensureVisible(segment);
  await tester.pumpAndSettle();
  await tester.tap(segment);
  await tester.pumpAndSettle();
}

Future<void> _tapSave(WidgetTester tester) => _tapKey(tester, 'live-settings-save');

String _fieldText(WidgetTester tester, String key) {
  final field = tester.widget<TextField>(find.byKey(ValueKey<String>(key)));
  return field.controller?.text ?? '';
}

void main() {
  testWidgets('纯语音关闭直控和截图，更换模型不继承屏幕授权', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(initial: _FakeLiveBinding.openAiSettings());
    await _openPage(tester, live);
    await _tapKey(tester, 'live-settings-phoneControl');
    await _tapKey(tester, 'live-settings-screenImages');
    await _tapSave(tester);
    expect(live.saveCalls.last['screenImages'], true);
    expect(live.saveCalls.last['phoneControl'], true);
    await _enterKey(tester, 'live-settings-model', 'audio-model');
    await _tapKey(tester, 'live-settings-voiceOnly');
    expect(find.text('允许屏幕图片输入'), findsNothing);
    await _tapSave(tester);
    expect(live.saveCalls.last['voiceOnly'], true);
    expect(live.saveCalls.last['screenImages'], false);
    expect(live.saveCalls.last['phoneControl'], false);
  });
  testWidgets('默认 Hermes Gateway 加载并保存扁平配置，不发送 apiKey', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding();
    await _openPage(tester, live);

    expect(live.loadCalls, 1);
    expect(find.byKey(const ValueKey<String>('live-settings-page')), findsOneWidget);
    expect(find.text('Live 设置'), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-notice')), findsOneWidget);
    expect(find.textContaining('下次通话生效'), findsWidgets);
    expect(find.byKey(const ValueKey<String>('live-settings-gateway-info')), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-provider-fields')), findsNothing);

    await _tapSave(tester);

    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single, {
      'provider': 'gateway',
      'baseUrl': 'https://api.openai.com/v1',
      'model': 'gpt-realtime',
      'voice': 'marin',
    });
    expect(live.saveCalls.single.containsKey('apiKey'), isFalse);
    expect(find.byKey(const ValueKey<String>('live-settings-saved')), findsOneWidget);
    expect(find.textContaining('Live 设置已保存'), findsOneWidget);
  });

  testWidgets('加载中显示进度，失败后展示错误并可重试', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding();
    live.loadCompleter = Completer<Map<String, dynamic>>();
    await tester.pumpWidget(_app(live));
    await tester.pump();
    expect(find.byKey(const ValueKey<String>('live-settings-loading')), findsOneWidget);
    expect(find.textContaining('正在加载'), findsOneWidget);

    live.loadCompleter!.complete(_FakeLiveBinding.gatewaySettings());
    live.loadCompleter = null;
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey<String>('live-settings-loading')), findsNothing);
    expect(find.byKey(const ValueKey<String>('live-settings-gateway-info')), findsOneWidget);

    final failing = _FakeLiveBinding()..loadError = Exception('无法连接运行时');
    await tester.pumpWidget(_app(failing));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey<String>('live-settings-load-error')), findsOneWidget);
    expect(find.textContaining('无法连接运行时'), findsOneWidget);
    expect(failing.loadCalls, 1);

    failing.loadError = null;
    await _tapKey(tester, 'live-settings-retry');
    expect(failing.loadCalls, 2);
    expect(find.byKey(const ValueKey<String>('live-settings-load-error')), findsNothing);
    expect(find.byKey(const ValueKey<String>('live-settings-gateway-info')), findsOneWidget);
  });

  testWidgets('OpenAI 兼容配置回填字段，已有凭据不回显且留空保留旧值', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(
      initial: _FakeLiveBinding.openAiSettings(baseUrl: 'https://gateway.example.com:8443/openai/v1', hasApiKey: true),
    );
    await _openPage(tester, live);

    expect(find.byKey(const ValueKey<String>('live-settings-provider-fields')), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-gateway-info')), findsNothing);
    expect(_fieldText(tester, 'live-settings-base-url'), 'https://gateway.example.com:8443/openai/v1');
    expect(_fieldText(tester, 'live-settings-model'), 'gpt-realtime');
    expect(_fieldText(tester, 'live-settings-voice'), 'marin');
    expect(_fieldText(tester, 'live-settings-api-key'), isEmpty);
    final keyField = tester.widget<TextField>(find.byKey(const ValueKey<String>('live-settings-api-key')));
    expect(keyField.obscureText, isTrue);
    expect(find.textContaining('不回显'), findsWidgets);
    expect(find.byKey(const ValueKey<String>('live-settings-clear-key')), findsOneWidget);

    await _enterKey(tester, 'live-settings-model', 'gpt-realtime-mini');
    await _enterKey(tester, 'live-settings-voice', 'alloy');
    await _enterKey(tester, 'live-settings-api-key', '   ');
    await _tapSave(tester);

    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single, {
      'provider': 'openai',
      'baseUrl': 'https://gateway.example.com:8443/openai/v1',
      'model': 'gpt-realtime-mini',
      'voice': 'alloy',
    });
    expect(live.saveCalls.single.containsKey('apiKey'), isFalse);
    expect(_fieldText(tester, 'live-settings-api-key'), isEmpty);
    expect(tester.widget<TextField>(find.byKey(const ValueKey<String>('live-settings-api-key'))).obscureText, isTrue);
  });

  testWidgets('变更服务地址时必须重新填写 API Key，保存后不回显新凭据', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(
      initial: _FakeLiveBinding.openAiSettings(baseUrl: 'https://old.example.com/v1', hasApiKey: true),
    );
    await _openPage(tester, live);

    await _enterKey(tester, 'live-settings-base-url', 'https://new.example.com:9443/v2');
    await _tapSave(tester);
    expect(live.saveCalls, isEmpty);
    expect(find.textContaining('语音服务已变更，请重新填写 API Key'), findsOneWidget);
    expect(find.textContaining('旧密钥不会发送到新服务'), findsOneWidget);

    await _enterKey(tester, 'live-settings-api-key', 'sk-new-secret');
    await _tapSave(tester);
    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single['baseUrl'], 'https://new.example.com:9443/v2');
    expect(live.saveCalls.single['apiKey'], 'sk-new-secret');
    expect(find.text('sk-new-secret'), findsNothing);
    expect(_fieldText(tester, 'live-settings-api-key'), isEmpty);
    expect(tester.widget<TextField>(find.byKey(const ValueKey<String>('live-settings-api-key'))).obscureText, isTrue);

    // 保存后新地址成为基准；再次留空保存只保留已保存的新密钥。
    await _tapSave(tester);
    expect(live.saveCalls, hasLength(2));
    expect(live.saveCalls.last.containsKey('apiKey'), isFalse);
  });

  testWidgets('可以明确清除已保存的 API Key，也可以撤销清除', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(initial: _FakeLiveBinding.openAiSettings(hasApiKey: true));
    await _openPage(tester, live);

    await _tapKey(tester, 'live-settings-clear-key');
    expect(find.textContaining('保存后将清除已保存的 API Key'), findsWidgets);
    expect(find.byKey(const ValueKey<String>('live-settings-undo-clear-key')), findsOneWidget);

    await _tapKey(tester, 'live-settings-undo-clear-key');
    expect(find.byKey(const ValueKey<String>('live-settings-clear-key')), findsOneWidget);
    expect(find.textContaining('已保存 API Key'), findsOneWidget);

    await _tapKey(tester, 'live-settings-clear-key');
    await _tapSave(tester);
    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single['apiKey'], '');
    expect(find.byKey(const ValueKey<String>('live-settings-clear-key')), findsNothing);
    expect(find.textContaining('尚未保存 API Key'), findsOneWidget);

    await _tapSave(tester);
    expect(live.saveCalls, hasLength(2));
    expect(live.saveCalls.last.containsKey('apiKey'), isFalse);
  });

  testWidgets('OpenAI 兼容配置校验地址、模型和音色，并接受本机 HTTP', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding();
    await _openPage(tester, live);

    await _selectProvider(tester, 'OpenAI 兼容');
    expect(find.byKey(const ValueKey<String>('live-settings-provider-fields')), findsOneWidget);
    expect(_fieldText(tester, 'live-settings-base-url'), 'https://api.openai.com/v1');
    expect(_fieldText(tester, 'live-settings-model'), 'gpt-realtime');
    expect(_fieldText(tester, 'live-settings-voice'), 'marin');

    await _enterKey(tester, 'live-settings-base-url', '');
    await _tapSave(tester);
    expect(find.text('请填写服务地址'), findsOneWidget);
    expect(live.saveCalls, isEmpty);

    await _enterKey(tester, 'live-settings-base-url', 'http://example.com/v1');
    await _tapSave(tester);
    expect(find.textContaining('仅支持 HTTPS'), findsOneWidget);
    expect(live.saveCalls, isEmpty);

    await _enterKey(tester, 'live-settings-base-url', 'ftp://127.0.0.1/v1');
    await _tapSave(tester);
    expect(find.textContaining('请输入以 https:// 或 http:// 开头的服务地址'), findsOneWidget);
    expect(live.saveCalls, isEmpty);

    await _enterKey(tester, 'live-settings-base-url', 'https://example.com:8443/custom/path');
    await _enterKey(tester, 'live-settings-model', '');
    await _tapSave(tester);
    expect(find.text('请填写模型名称'), findsOneWidget);
    expect(live.saveCalls, isEmpty);

    await _enterKey(tester, 'live-settings-model', 'custom-model');
    await _enterKey(tester, 'live-settings-voice', '');
    await _tapSave(tester);
    expect(find.text('请填写音色名称'), findsOneWidget);
    expect(live.saveCalls, isEmpty);

    await _enterKey(tester, 'live-settings-voice', 'custom-voice');
    await _enterKey(tester, 'live-settings-base-url', 'http://127.0.0.1:8080/v1');
    await _tapSave(tester);
    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single, {
      'provider': 'openai',
      'baseUrl': 'http://127.0.0.1:8080/v1',
      'model': 'custom-model',
      'voice': 'custom-voice',
    });
    expect(find.byKey(const ValueKey<String>('live-settings-saved')), findsOneWidget);
  });

  testWidgets('阿里云百炼作为独立提供商预填默认值、使用业务空间地址并保存密钥', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding();
    await _openPage(tester, live);

    await _selectProvider(tester, '阿里云百炼');
    expect(find.text('阿里云百炼 Realtime WebRTC'), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-provider-fields')), findsOneWidget);
    expect(_fieldText(tester, 'live-settings-base-url'), 'https://dashscope.aliyuncs.com/compatible-mode/v1');
    expect(_fieldText(tester, 'live-settings-model'), 'qwen3.8-omni-flash-realtime');
    expect(_fieldText(tester, 'live-settings-voice'), 'Tina');

    await _enterKey(
      tester,
      'live-settings-base-url',
      'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1',
    );
    await _enterKey(tester, 'live-settings-api-key', 'sk-aliyun-secret');
    await _tapSave(tester);

    expect(live.saveCalls, hasLength(1));
    expect(live.saveCalls.single, {
      'provider': 'aliyun',
      'baseUrl': 'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1',
      'model': 'qwen3.8-omni-flash-realtime',
      'voice': 'Tina',
      'apiKey': 'sk-aliyun-secret',
    });
    expect(find.text('sk-aliyun-secret'), findsNothing);
    expect(find.byKey(const ValueKey<String>('live-settings-saved')), findsOneWidget);
  });

  testWidgets('已配置的阿里云百炼设置回填字段，留空保存保留已保存密钥', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(
      initial: _FakeLiveBinding.aliyunSettings(
        baseUrl: 'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1',
        hasApiKey: true,
      ),
    );
    await _openPage(tester, live);

    expect(find.text('阿里云百炼 Realtime WebRTC'), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-gateway-info')), findsNothing);
    expect(
      _fieldText(tester, 'live-settings-base-url'),
      'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1',
    );
    expect(_fieldText(tester, 'live-settings-model'), 'qwen3.8-omni-flash-realtime');
    expect(_fieldText(tester, 'live-settings-voice'), 'Tina');
    expect(_fieldText(tester, 'live-settings-api-key'), isEmpty);
    expect(find.byKey(const ValueKey<String>('live-settings-clear-key')), findsOneWidget);

    await _enterKey(tester, 'live-settings-model', 'qwen3.5-omni-plus-realtime');
    await _enterKey(tester, 'live-settings-voice', 'Cherry');
    await _tapSave(tester);

    expect(live.saveCalls.single, {
      'provider': 'aliyun',
      'baseUrl': 'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1',
      'model': 'qwen3.5-omni-plus-realtime',
      'voice': 'Cherry',
    });
    expect(live.saveCalls.single.containsKey('apiKey'), isFalse);
  });

  testWidgets('保存失败保留输入并可重试', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding(initial: _FakeLiveBinding.openAiSettings());
    live.saveError = Exception('网络断开');
    await _openPage(tester, live);

    await _enterKey(tester, 'live-settings-model', 'gpt-realtime-2');
    await _tapSave(tester);
    expect(live.saveCalls, hasLength(1));
    expect(find.byKey(const ValueKey<String>('live-settings-save-error')), findsOneWidget);
    expect(find.textContaining('保存失败'), findsOneWidget);
    expect(find.textContaining('网络断开'), findsOneWidget);
    expect(_fieldText(tester, 'live-settings-model'), 'gpt-realtime-2');

    live.saveError = null;
    await _tapKey(tester, 'live-settings-save-retry');
    expect(live.saveCalls, hasLength(2));
    expect(live.saveCalls.last['model'], 'gpt-realtime-2');
    expect(find.byKey(const ValueKey<String>('live-settings-save-error')), findsNothing);
    expect(find.byKey(const ValueKey<String>('live-settings-saved')), findsOneWidget);
  });

  testWidgets('小屏幕下内容可滚动，保存按钮可到达', (tester) async {
    _usePhoneSurface(tester, logicalSize: const Size(360, 420));
    final live = _FakeLiveBinding(initial: _FakeLiveBinding.openAiSettings());
    await _openPage(tester, live);

    final scrollable = tester.state<ScrollableState>(
      find
          .descendant(of: find.byKey(const ValueKey<String>('live-settings-scroll')), matching: find.byType(Scrollable))
          .first,
    );
    expect(scrollable.position.maxScrollExtent, greaterThan(0));
    expect(find.byKey(const ValueKey<String>('live-settings-save')), findsOneWidget);

    await _tapSave(tester);
    expect(live.saveCalls, hasLength(1));
  });

  testWidgets('返回按钮关闭独立设置页，深色主题正常渲染', (tester) async {
    _usePhoneSurface(tester);
    final live = _FakeLiveBinding();
    await tester.pumpWidget(
      MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        darkTheme: buildDarkTheme(accent: AppAccent.rhine),
        themeMode: ThemeMode.dark,
        home: Builder(
          builder: (context) => Scaffold(
            body: Center(
              child: FilledButton(
                onPressed: () =>
                    Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => LiveSettingsPage(live: live))),
                child: const Text('打开 Live 设置'),
              ),
            ),
          ),
        ),
      ),
    );

    await tester.tap(find.text('打开 Live 设置'));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey<String>('live-settings-page')), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('live-settings-notice')), findsOneWidget);

    await tester.tap(find.byTooltip('返回'));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey<String>('live-settings-page')), findsNothing);
    expect(find.text('打开 Live 设置'), findsOneWidget);
  });
}
