// 索引页：后台索引进度、暂停/继续/同步/重建/清空、来源配置与失败列表。

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'support.dart';

Future<void> _openIndex(WidgetTester tester, OfflineChannelMock mock) async {
  await pumpHermesHome(tester, mock);
  await openOfflinePage(tester, entry: offlineEntryIndex, title: offlinePageIndex);
}

void main() {
  testWidgets('index page shows background progress, failure details and configures sources', (tester) async {
    final mock = OfflineChannelMock();
    await _openIndex(tester, mock);

    expect(mock.callsTo('index.status'), isNotEmpty);
    expect(find.text('运行中'), findsWidgets);
    expect(textMatching(RegExp(r'28\s*%')), findsWidgets);
    expect(textMatching(RegExp(r'35\s*/\s*125')), findsWidgets);
    expect(find.text('图片'), findsOneWidget);
    expect(textMatching(RegExp(r'25\s*/\s*50')), findsWidgets);

    // 暂停与继续控制后台索引。
    await tester.tap(find.text('暂停'));
    await pumpFrames(tester, 8);
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.pause')), isEmpty);
    expect(find.text('已暂停'), findsWidgets);
    expect(find.text('继续'), findsOneWidget);

    await tester.tap(find.text('继续'));
    await pumpFrames(tester, 8);
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.resume')), isEmpty);
    expect(find.text('运行中'), findsWidgets);

    // 同步返回新进度并刷新界面。
    await tester.tap(find.text('同步'));
    await pumpFrames(tester, 8);
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.sync')), isEmpty);
    expect(textMatching(RegExp(r'36\s*%')), findsWidgets);
    expect(textMatching(RegExp(r'45\s*/\s*125')), findsWidgets);

    // 失败列表读取 index.failures 并显示来源、原因与消息。
    await scrollIntoView(tester, find.textContaining('查看失败'));
    await tester.tap(find.textContaining('查看失败'));
    await pumpFrames(tester, 8);
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.failures')), isEmpty);
    expect(find.textContaining('无法解码这张图片'), findsOneWidget);
    expect(find.textContaining('decode_failed'), findsWidgets);
    await closeOverlay(tester);

    // 七类来源都由 sources 返回；关闭的来源可以通过开关级联配置。
    for (final label in ['图片', '视频', '音频', '联系人', '日历', '通知', '标注']) {
      await scrollIntoView(tester, find.text(label));
      expect(find.text(label), findsOneWidget);
    }

    final annotationSwitch = switchForRow('标注');
    expect(tester.widget<Switch>(annotationSwitch).value, isFalse);
    await tester.tap(annotationSwitch);
    await pumpFrames(tester, 8);
    final configure = mock.requireCall('index.configure');
    expect(OfflineChannelMock.argumentsOf(configure), {
      'enabledSources': ['image', 'video', 'audio', 'contact', 'calendar', 'notification', 'annotation'],
    });
    expect(tester.widget<Switch>(switchForRow('标注')).value, isTrue);
  });

  testWidgets('rebuild and clear require confirmation and reset progress states', (tester) async {
    final mock = OfflineChannelMock();
    await _openIndex(tester, mock);

    await scrollIntoView(tester, find.text('重建'));
    await tester.tap(find.text('重建'));
    await pumpFrames(tester, 6);
    expect(mock.callsTo('index.rebuild'), isEmpty, reason: '确认前不得调用 index.rebuild');
    await confirmDialog(tester, '重建');
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.rebuild')), isEmpty);
    expect(textMatching(RegExp(r'0\s*%')), findsWidgets);
    expect(find.text('运行中'), findsWidgets);

    await scrollIntoView(tester, find.text('清空'));
    await tester.tap(find.text('清空'));
    await pumpFrames(tester, 6);
    expect(mock.callsTo('index.clear'), isEmpty, reason: '确认前不得调用 index.clear');
    await confirmDialog(tester, '清空');
    expect(OfflineChannelMock.argumentsOf(mock.requireCall('index.clear')), isEmpty);
    expect(find.text('空闲'), findsWidgets);
    expect(textMatching(RegExp(r'0\s*%')), findsWidgets);
  });
}
