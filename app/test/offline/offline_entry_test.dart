// 真实入口：首页「更多 → 设置 → 离线」统一暴露四个离线能力页面。

import 'package:flutter_test/flutter_test.dart';

import 'support.dart';

void main() {
  testWidgets('offline tab in real settings opens models, permissions, index and storage pages', (tester) async {
    final mock = OfflineChannelMock();
    await pumpHermesHome(tester, mock);

    await openSettings(tester);
    final offlineTab = find.text('离线');
    expect(offlineTab, findsOneWidget, reason: '设置弹层应新增「离线」标签集中管理离线能力');
    await tester.tap(offlineTab);
    await pumpFrames(tester, 8);

    expect(find.text(offlineEntryModels), findsOneWidget);
    expect(find.text(offlineEntryPermissions), findsOneWidget);
    expect(find.text(offlineEntryIndex), findsOneWidget);
    expect(find.text(offlineEntryStorage), findsOneWidget);

    Future<void> reopen() async {
      await openOfflineTab(tester);
    }

    await tester.tap(find.text(offlineEntryModels));
    await pumpFrames(tester, 10);
    expect(find.text(offlinePageModels), findsOneWidget);
    expect(mock.callsTo('models.list'), isNotEmpty, reason: '进入模型页应读取 models.list');
    await tester.pageBack();
    await pumpFrames(tester, 8);

    await reopen();
    await tester.tap(find.text(offlineEntryPermissions));
    await pumpFrames(tester, 10);
    expect(find.text(offlinePagePermissions), findsOneWidget);
    expect(mock.callsTo('permissions.list'), isNotEmpty, reason: '进入权限页应读取 permissions.list');
    await tester.pageBack();
    await pumpFrames(tester, 8);

    await reopen();
    await tester.tap(find.text(offlineEntryIndex));
    await pumpFrames(tester, 10);
    expect(find.text(offlinePageIndex), findsOneWidget);
    expect(mock.callsTo('index.status'), isNotEmpty, reason: '进入索引页应读取 index.status');
    await tester.pageBack();
    await pumpFrames(tester, 8);

    await reopen();
    await tester.tap(find.text(offlineEntryStorage));
    await pumpFrames(tester, 10);
    expect(find.text(offlinePageStorage), findsOneWidget);
    expect(mock.callsTo('storage.stats'), isNotEmpty, reason: '进入存储页应读取 storage.stats');
  });
}
