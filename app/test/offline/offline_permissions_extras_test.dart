// 权限页 extras（无障碍 / 悬浮窗 / 电池优化）黑盒契约：
// 必须读取 permissions.list 的 extras 展示状态，可打开对应系统设置，并在刷新或回到前台后重新读取。

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support.dart';

const _extraAccessibility = 'accessibility';
const _extraOverlay = 'overlay';
const _extraBattery = 'battery';

class _PermissionExtrasMock {
  final List<MethodCall> calls = <MethodCall>[];
  int listCalls = 0;

  Map<String, bool> extraGranted = <String, bool>{
    _extraAccessibility: true,
    _extraOverlay: false,
    _extraBattery: false,
  };

  void updateExtras(Map<String, bool> next) {
    extraGranted = Map<String, bool>.from(next);
  }

  Map<String, Object?> _extraRow({
    required String id,
    required String name,
    required bool granted,
    required String settingsAction,
  }) {
    final state = granted ? 'granted' : 'denied';
    return <String, Object?>{
      'id': id,
      'name': name,
      'status': state,
      'state': state,
      'granted': granted,
      'requestable': false,
      'settingsAction': settingsAction,
    };
  }

  List<Map<String, Object?>> _extras() => <Map<String, Object?>>[
    _extraRow(
      id: _extraAccessibility,
      name: '无障碍',
      granted: extraGranted[_extraAccessibility] ?? false,
      settingsAction: 'android.settings.ACCESSIBILITY_SETTINGS',
    ),
    _extraRow(
      id: _extraOverlay,
      name: '悬浮窗',
      granted: extraGranted[_extraOverlay] ?? false,
      settingsAction: 'android.settings.action.MANAGE_OVERLAY_PERMISSION',
    ),
    _extraRow(
      id: _extraBattery,
      name: '电池优化',
      granted: extraGranted[_extraBattery] ?? false,
      settingsAction: 'android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS',
    ),
  ];

  List<Map<String, Object?>> _items() => <Map<String, Object?>>[
    {'id': 'images', 'name': '图片', 'status': 'partial', 'requestable': true},
    {'id': 'videos', 'name': '视频', 'status': 'granted', 'requestable': false},
    {'id': 'audio', 'name': '音频', 'status': 'denied', 'requestable': true},
    {'id': 'contacts', 'name': '联系人', 'status': 'granted', 'requestable': false},
    {'id': 'calendar', 'name': '日历', 'status': 'denied', 'requestable': true},
    {'id': 'notifications', 'name': '通知', 'status': 'denied', 'requestable': true},
    {'id': 'listener', 'name': '通知监听', 'status': 'denied', 'requestable': false},
  ];

  Map<String, Object?> argumentsOf(MethodCall call) {
    final raw = call.arguments;
    if (raw is Map) return raw.cast<String, Object?>();
    return const <String, Object?>{};
  }

  MethodCall requireCall(String method, {int index = -1}) {
    final matches = calls.where((call) => call.method == method).toList();
    expect(matches, isNotEmpty, reason: '应通过离线 channel 调用 $method');
    return index < 0 ? matches.last : matches[index];
  }

  Future<Object?> handle(MethodCall call) async {
    calls.add(MethodCall(call.method, call.arguments));
    switch (call.method) {
      case 'permissions.list':
        listCalls += 1;
        return <String, Object?>{
          'items': _items(),
          'extras': _extras(),
        };
      case 'permissions.settings':
        final id = argumentsOf(call)['id'];
        if (id is! String || id.isEmpty) {
          throw PlatformException(code: 'BAD_ARGS', message: 'id 必填');
        }
        return <String, Object?>{'opened': true};
      default:
        throw MissingPluginException('extras mock 未处理 ${call.method}');
    }
  }

  void install() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      offlineChannel,
      handle,
    );
  }

  void uninstall() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(offlineChannel, null);
  }
}

Future<void> _pumpPermissionsPage(WidgetTester tester, _PermissionExtrasMock mock) async {
  mock.install();
  addTearDown(mock.uninstall);
  SharedPreferences.setMockInitialValues(<String, Object>{});
  tester.view.physicalSize = const Size(1170, 2532);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);

  await tester.pumpWidget(
    ProviderScope(
      child: MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        darkTheme: buildDarkTheme(accent: AppAccent.rhine),
        home: const Scaffold(
          backgroundColor: Colors.transparent,
          body: HermesHomePage(),
        ),
      ),
    ),
  );
  await pumpFrames(tester, 12);
  await openOfflinePage(tester, entry: offlineEntryPermissions, title: offlinePagePermissions);
}

Future<void> _expectRowStatus(WidgetTester tester, String row, String status) async {
  try {
    await scrollIntoView(tester, find.text(row));
  } catch (_) {
    fail('权限页应展示 extras 行「$row」');
  }
  expect(find.text(row), findsOneWidget, reason: '权限页应展示 extras 行「$row」');
  expect(
    find.descendant(of: rowFor(row), matching: find.text(status)),
    findsOneWidget,
    reason: '「$row」应显示状态「$status」',
  );
}

Future<void> _resumeFromBackground(WidgetTester tester) async {
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
  await tester.pump();
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
  await tester.pump();
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
  await tester.pump();
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
  await tester.pump();
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
  await tester.pump();
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
  await pumpFrames(tester, 10);
}

void main() {
  testWidgets('permission extras are rendered with granted state and open system settings', (tester) async {
    final mock = _PermissionExtrasMock();
    await _pumpPermissionsPage(tester, mock);

    expect(mock.listCalls, 1);
    await _expectRowStatus(tester, '无障碍', '已授权');
    await _expectRowStatus(tester, '悬浮窗', '未授权');
    await _expectRowStatus(tester, '电池优化', '未授权');

    await scrollIntoView(tester, find.text('悬浮窗'));
    await tapRowAction(tester, '悬浮窗', '打开设置');
    final settingsCall = mock.requireCall('permissions.settings');
    expect(mock.argumentsOf(settingsCall), {'id': _extraOverlay});
    expect(find.text('已打开系统设置'), findsOneWidget);
  });

  testWidgets('permission extras refresh on toolbar refresh and returning to foreground', (tester) async {
    final mock = _PermissionExtrasMock();
    await _pumpPermissionsPage(tester, mock);

    await _expectRowStatus(tester, '悬浮窗', '未授权');
    await _expectRowStatus(tester, '电池优化', '未授权');

    // 系统设置返回后由顶部刷新按钮主动重读；extras 新状态必须替换旧值。
    mock.updateExtras(<String, bool>{
      _extraAccessibility: true,
      _extraOverlay: true,
      _extraBattery: true,
    });
    await tester.tap(find.byTooltip('刷新'));
    await pumpFrames(tester, 8);
    expect(mock.listCalls, 2);
    await _expectRowStatus(tester, '无障碍', '已授权');
    await _expectRowStatus(tester, '悬浮窗', '已授权');
    await _expectRowStatus(tester, '电池优化', '已授权');

    // 应用回到前台时 silent 刷新同样必须更新 extras，而不是只重读 items。
    mock.updateExtras(<String, bool>{
      _extraAccessibility: true,
      _extraOverlay: true,
      _extraBattery: false,
    });
    await _resumeFromBackground(tester);
    expect(mock.listCalls, 3);
    await _expectRowStatus(tester, '电池优化', '未授权');
    await _expectRowStatus(tester, '悬浮窗', '已授权');
  });
}
