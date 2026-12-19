// 模型页：列表、详情、下载/暂停/继续/取消、测速、导入、校验、卸载、删除。

import 'package:flutter_test/flutter_test.dart';

import 'support.dart';

Future<void> _openModels(WidgetTester tester, OfflineChannelMock mock) async {
  await pumpHermesHome(tester, mock);
  await openOfflinePage(tester, entry: offlineEntryModels, title: offlinePageModels);
}

void main() {
  testWidgets('models list shows both models and download controls expose progress and speed', (tester) async {
    final mock = OfflineChannelMock();
    await _openModels(tester, mock);

    expect(mock.callsTo('models.list'), isNotEmpty);
    expect(find.text('EmbeddingGemma 2'), findsOneWidget);
    expect(find.text('Qwen3-VL 2B'), findsOneWidget);
    expect(find.text('已就绪'), findsOneWidget);
    expect(find.text('未安装'), findsOneWidget);

    // 下载视觉模型：25% 进度与 MB/s 速率必须真实来自 models.download 返回值。
    await tapRowAction(tester, 'Qwen3-VL 2B', '下载');
    final download = mock.requireCall('models.download');
    expect(OfflineChannelMock.argumentsOf(download), {'id': 'vision'});
    expect(find.text('下载中'), findsOneWidget);
    expect(textMatching(RegExp(r'25\s*%')), findsWidgets);
    expect(textMatching(RegExp(r'\d+(\.\d+)?\s*MB/s')), findsWidgets);

    // 暂停后保留进度但不再显示传输速率。
    await tapRowAction(tester, 'Qwen3-VL 2B', '暂停');
    final pause = mock.requireCall('models.pause');
    expect(OfflineChannelMock.argumentsOf(pause), {'id': 'vision'});
    expect(find.text('已暂停'), findsOneWidget);
    expect(textMatching(RegExp(r'MB/s')), findsNothing);

    // 继续后恢复下载中与测速。
    await tapRowAction(tester, 'Qwen3-VL 2B', '继续');
    final resume = mock.requireCall('models.resume');
    expect(OfflineChannelMock.argumentsOf(resume), {'id': 'vision'});
    expect(find.text('下载中'), findsOneWidget);
    expect(textMatching(RegExp(r'\d+(\.\d+)?\s*MB/s')), findsWidgets);

    // 取消回到未安装且清空该模型的进度。
    await tapRowAction(tester, 'Qwen3-VL 2B', '取消');
    final cancel = mock.requireCall('models.cancel');
    expect(OfflineChannelMock.argumentsOf(cancel), {'id': 'vision'});
    expect(find.text('未安装'), findsOneWidget);
    expect(find.text('下载中'), findsNothing);
    expect(
      find.descendant(of: rowFor('Qwen3-VL 2B'), matching: textMatching(RegExp(r'\d+\s*%'))),
      findsNothing,
    );

    // 本地导入后可用，仍由 models.import 返回的 item 驱动。
    await tapRowAction(tester, 'Qwen3-VL 2B', '导入');
    final import = mock.requireCall('models.import');
    expect(OfflineChannelMock.argumentsOf(import), {'id': 'vision'});
    expect(find.text('未安装'), findsNothing);
    expect(find.text('Qwen3-VL 2B'), findsOneWidget);
    expect(find.text('已就绪'), findsNWidgets(2));
  });

  testWidgets('model detail, speed test, verify, unload and delete use the offline channel', (tester) async {
    final mock = OfflineChannelMock();
    await _openModels(tester, mock);

    // 详情读取 models.info，并展示冻结的版本与后端字段。
    await tapRowAction(tester, 'EmbeddingGemma 2', '详情');
    final info = mock.requireCall('models.info');
    expect(OfflineChannelMock.argumentsOf(info), {'id': 'embedding'});
    expect(find.textContaining('2.0.0'), findsWidgets);
    expect(find.textContaining('litert-lm'), findsWidgets);
    await closeOverlay(tester);

    // 测速/测试调用 models.test，界面展示耗时与吞吐字段。
    await tapRowAction(tester, 'EmbeddingGemma 2', '测试');
    final testCall = mock.requireCall('models.test');
    expect(OfflineChannelMock.argumentsOf(testCall), {'id': 'embedding'});
    expect(find.textContaining('42 ms'), findsWidgets);
    expect(find.textContaining('12.5'), findsWidgets);

    // 校验调用 models.verify，保持已就绪。
    await tapRowAction(tester, 'EmbeddingGemma 2', '校验');
    final verify = mock.requireCall('models.verify');
    expect(OfflineChannelMock.argumentsOf(verify), {'id': 'embedding'});
    expect(find.text('已就绪'), findsOneWidget);

    // 卸载只改变 loaded 状态，模型仍安装。
    await tapRowAction(tester, 'EmbeddingGemma 2', '卸载');
    final unload = mock.requireCall('models.unload');
    expect(OfflineChannelMock.argumentsOf(unload), {'id': 'embedding'});
    expect(find.text('未加载'), findsWidgets);
    expect(find.text('已就绪'), findsOneWidget);

    // 删除必须二次确认，成功后回到未安装。
    await scrollIntoView(tester, find.text('EmbeddingGemma 2'));
    await tester.tap(actionInRow('EmbeddingGemma 2', '删除'));
    await pumpFrames(tester, 6);
    expect(mock.callsTo('models.delete'), isEmpty, reason: '确认前不得调用 models.delete');
    await confirmDialog(tester, '删除');
    final deleteCall = mock.requireCall('models.delete');
    expect(OfflineChannelMock.argumentsOf(deleteCall), {'id': 'embedding'});
    expect(find.text('未安装'), findsWidgets);
  });
}
