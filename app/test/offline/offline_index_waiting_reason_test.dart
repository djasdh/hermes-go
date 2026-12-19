// 索引页等待原因与立即建库黑盒契约：
// 后台任务 active=true 但 idle 时展示真实 waitReason（低电量）与主按钮「立即建立索引」；
// 点击主按钮调用 index.sync（空参数）；真实 running 状态仍保留原「同步」按钮。

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support.dart';

class _IndexWaitMock {
  _IndexWaitMock(this.status);

  final List<MethodCall> calls = <MethodCall>[];
  Map<String, Object?> status;

  Map<String, Object?> _waitingStatus() => <String, Object?>{
    'state': 'idle',
    'running': false,
    'paused': false,
    'active': true,
    'waitReason': 'low_battery',
    'completed': 0,
    'total': 0,
    'progress': 0.0,
    'failedCount': 0,
    'sources': <Map<String, Object?>>[],
  };

  Map<String, Object?> _runningStatus() => <String, Object?>{
    'state': 'running',
    'running': true,
    'paused': false,
    'active': true,
    'waitReason': null,
    'completed': 10,
    'total': 100,
    'progress': 0.1,
    'failedCount': 0,
    'sources': <Map<String, Object?>>[],
  };

  Map<String, Object?> argumentsOf(MethodCall call) {
    final raw = call.arguments;
    if (raw is Map) return raw.cast<String, Object?>();
    return const <String, Object?>{};
  }

  List<MethodCall> callsTo(String method) => calls.where((call) => call.method == method).toList();

  Future<Object?> handle(MethodCall call) async {
    calls.add(MethodCall(call.method, call.arguments));
    switch (call.method) {
      case 'index.status':
        return <String, Object?>{...status};
      case 'index.sync':
        status = _runningStatus();
        return <String, Object?>{...status};
      default:
        throw MissingPluginException('index-wait mock 未处理 ${call.method}');
    }
  }

  void install() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(offlineChannel, handle);
  }

  void uninstall() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(offlineChannel, null);
  }
}

Future<void> _openIndex(WidgetTester tester, _IndexWaitMock mock) async {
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
  await openOfflinePage(tester, entry: offlineEntryIndex, title: offlinePageIndex);
}

void main() {
  testWidgets('idle background job at zero total shows actual low battery wait reason and immediate build action', (
    tester,
  ) async {
    final mock = _IndexWaitMock(<String, Object?>{});
    mock.status = mock._waitingStatus();
    await _openIndex(tester, mock);

    expect(mock.callsTo('index.status'), isNotEmpty);

    // 等待原因必须来自 waitReason=low_battery，而不是静态的「低电量时暂停」策略说明。
    const policyTitle = '低电量时暂停';
    const policySubtitle = '电量过低时自动暂停后台任务';
    final waitReason = find.byWidgetPredicate((widget) {
      if (widget is! Text) return false;
      final text = (widget.data ?? widget.textSpan?.toPlainText() ?? '').trim();
      if (text.isEmpty) return false;
      return text.contains('电量') && text != policyTitle && text != policySubtitle;
    });
    expect(
      waitReason.hitTestable(),
      findsWidgets,
      reason: '首屏应显示含「电量」的实际等待原因（waitReason=low_battery）',
    );

    // 明确的主按钮「立即建立索引」，且位于首屏可点击区域。
    expect(find.text('立即建立索引').hitTestable(), findsOneWidget, reason: '首屏应显示主按钮「立即建立索引」');
    final primaryAction = find.ancestor(
      of: find.text('立即建立索引'),
      matching: find.byWidgetPredicate((widget) => widget is FilledButton),
    );
    expect(primaryAction.hitTestable(), findsOneWidget, reason: '「立即建立索引」应是 FilledButton 主按钮');

    await tester.tap(find.text('立即建立索引'));
    await pumpFrames(tester, 8);

    final syncCalls = mock.callsTo('index.sync');
    expect(syncCalls, hasLength(1), reason: '点击「立即建立索引」应调用一次 index.sync');
    expect(mock.argumentsOf(syncCalls.single), isEmpty, reason: 'index.sync 不应携带额外参数');
  });

  testWidgets('real running state keeps the original sync button and does not show immediate idle action', (tester) async {
    final mock = _IndexWaitMock(<String, Object?>{});
    mock.status = mock._runningStatus();
    await _openIndex(tester, mock);

    expect(find.text('运行中').hitTestable(), findsWidgets);
    expect(find.text('同步').hitTestable(), findsOneWidget, reason: '真实 running 状态仍保留原「同步」按钮');
    expect(find.text('立即建立索引'), findsNothing, reason: '真实 running 状态不应显示等待时的「立即建立索引」');

    await tester.tap(find.text('同步'));
    await pumpFrames(tester, 8);
    final syncCalls = mock.callsTo('index.sync');
    expect(syncCalls, hasLength(1));
    expect(mock.argumentsOf(syncCalls.single), isEmpty);
  });
}
