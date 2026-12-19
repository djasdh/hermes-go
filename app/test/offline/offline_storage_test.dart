// 存储页：分类占用展示、受管边界与定向清理隔离。

import 'package:flutter_test/flutter_test.dart';

import 'support.dart';

Future<void> _openStorage(WidgetTester tester, OfflineChannelMock mock) async {
  await pumpHermesHome(tester, mock);
  await openOfflinePage(tester, entry: offlineEntryStorage, title: offlinePageStorage);
}

void main() {
  testWidgets('storage page shows isolated categories and formats byte sizes', (tester) async {
    final mock = OfflineChannelMock();
    await _openStorage(tester, mock);

    expect(mock.callsTo('storage.stats'), isNotEmpty);
    expect(find.text('模型文件'), findsOneWidget);
    expect(find.text('向量索引'), findsOneWidget);
    expect(textMatching(RegExp(r'1(\.0)?\s*GB')), findsWidgets);
    expect(textMatching(RegExp(r'32(\.0)?\s*MB')), findsWidgets);

    await scrollIntoView(tester, find.text('通知历史'));
    expect(textMatching(RegExp(r'4(\.0)?\s*MB')), findsWidgets);
    await scrollIntoView(tester, find.text('图像标注'));
    expect(textMatching(RegExp(r'2(\.0)?\s*MB')), findsWidgets);
    await scrollIntoView(tester, find.text('临时缓存'));
    expect(textMatching(RegExp(r'8(\.0)?\s*MB')), findsWidgets);
  });

  testWidgets('clearing a category only calls storage.clear for that category and leaves others intact', (tester) async {
    final mock = OfflineChannelMock();
    await _openStorage(tester, mock);

    // 模型和向量索引由各自页面管理，存储页不得提供直接清空动作。
    expect(actionInRow('模型文件', '清空'), findsNothing);
    expect(actionInRow('向量索引', '清空'), findsNothing);

    await scrollIntoView(tester, find.text('通知历史'));
    await tester.tap(actionInRow('通知历史', '清空'));
    await pumpFrames(tester, 6);
    expect(mock.callsTo('storage.clear'), isEmpty, reason: '确认前不得调用 storage.clear');
    await confirmDialog(tester, '清空');

    final firstClear = mock.requireCall('storage.clear');
    expect(OfflineChannelMock.argumentsOf(firstClear), {'category': 'notifications'});
    expect(textMatching(RegExp(r'\b0\s*B\b')), findsWidgets);
    await scrollIntoView(tester, find.text('图像标注'));
    expect(textMatching(RegExp(r'2(\.0)?\s*MB')), findsWidgets);
    await scrollIntoView(tester, find.text('临时缓存'));
    expect(textMatching(RegExp(r'8(\.0)?\s*MB')), findsWidgets);

    // 再清缓存：仍只传当前分类，且不得触发索引或模型删除方法。
    await tester.tap(actionInRow('临时缓存', '清空'));
    await pumpFrames(tester, 6);
    await confirmDialog(tester, '清空');

    final clears = mock.callsTo('storage.clear');
    expect(clears, hasLength(2));
    expect(OfflineChannelMock.argumentsOf(clears.last), {'category': 'cache'});
    await scrollIntoView(tester, find.text('临时缓存'));
    expect(textMatching(RegExp(r'\b0\s*B\b')), findsWidgets);
    await scrollIntoView(tester, find.text('图像标注'));
    expect(textMatching(RegExp(r'2(\.0)?\s*MB')), findsWidgets);

    final destructive = mock.calls.where(
      (call) => call.method != 'storage.stats' && call.method != 'storage.clear',
    );
    expect(destructive, isEmpty, reason: '存储清理与其他离线子系统必须隔离');
  });
}
