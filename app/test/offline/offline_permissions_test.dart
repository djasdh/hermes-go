// 权限页：授权状态、申请授权与跳转系统设置。

import 'package:flutter_test/flutter_test.dart';

import 'support.dart';

void main() {
  testWidgets('permission page renders every source state and requests missing authorization', (tester) async {
    final mock = OfflineChannelMock();
    await pumpHermesHome(tester, mock);
    await openOfflinePage(tester, entry: offlineEntryPermissions, title: offlinePagePermissions);

    expect(mock.callsTo('permissions.list'), isNotEmpty);
    expect(find.text('图片'), findsOneWidget);
    expect(find.text('部分授权'), findsOneWidget);
    expect(find.text('视频'), findsOneWidget);
    expect(find.text('音频'), findsOneWidget);
    expect(find.text('联系人'), findsOneWidget);

    for (final label in ['日历', '通知', '通知监听']) {
      await scrollIntoView(tester, find.text(label));
      expect(find.text(label), findsOneWidget);
    }

    // 音频由未授权申请为已授权，行状态必须随 permissions.request 结果更新。
    await scrollIntoView(tester, find.text('音频'));
    await tapRowAction(tester, '音频', '授权');
    final requestCall = mock.requireCall('permissions.request');
    expect(OfflineChannelMock.argumentsOf(requestCall), {'id': 'audio'});
    expect(
      find.descendant(of: rowFor('音频'), matching: find.text('已授权')),
      findsOneWidget,
    );

    // 通知监听不能直接弹运行时授权，必须走 permissions.settings 打开系统设置。
    await scrollIntoView(tester, find.text('通知监听'));
    await tapRowAction(tester, '通知监听', '打开设置');
    final settingsCall = mock.requireCall('permissions.settings');
    expect(OfflineChannelMock.argumentsOf(settingsCall), {'id': 'listener'});
    expect(find.text('已打开系统设置'), findsOneWidget);
  });

  testWidgets('already granted permissions do not offer duplicate request actions', (tester) async {
    final mock = OfflineChannelMock();
    await pumpHermesHome(tester, mock);
    await openOfflinePage(tester, entry: offlineEntryPermissions, title: offlinePagePermissions);

    await scrollIntoView(tester, find.text('视频'));
    final grantedVideoRow = rowFor('视频');
    expect(find.descendant(of: grantedVideoRow, matching: find.text('已授权')), findsOneWidget);
    expect(find.descendant(of: grantedVideoRow, matching: find.text('授权')), findsNothing);

    await scrollIntoView(tester, find.text('联系人'));
    final grantedContactsRow = rowFor('联系人');
    expect(find.descendant(of: grantedContactsRow, matching: find.text('已授权')), findsOneWidget);
    expect(find.descendant(of: grantedContactsRow, matching: find.text('授权')), findsNothing);
    expect(mock.callsTo('permissions.request'), isEmpty);
  });
}
