import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/resources/resource_models.dart';
import 'package:hermes_go/resources/resource_repository.dart';
import 'package:hermes_go/ui/resources/resource_library_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';

/// 1×1 透明 PNG，用来验证图片文件的缩略图与预览路由。
final List<int> _onePixelPng = base64Decode(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==',
);

Widget _wrap(Widget child, {ThemeMode themeMode = ThemeMode.light}) {
  return ProviderScope(
    child: MaterialApp(
      theme: buildLightTheme(accent: AppAccent.rhine),
      darkTheme: buildDarkTheme(accent: AppAccent.rhine),
      themeMode: themeMode,
      home: child,
    ),
  );
}

class _Harness {
  _Harness(this.tempDir, this.repository);

  final Directory tempDir;
  final ResourceRepository repository;
}

void _useSmallScreen(WidgetTester tester) {
  // 360×800 逻辑像素，覆盖小屏宽度下不溢出的要求。
  tester.view.physicalSize = const Size(1080, 2400);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);
}

Future<_Harness> _seedRepository(WidgetTester tester) async {
  late _Harness harness;
  await tester.runAsync(() async {
    final tempDir = await Directory.systemTemp.createTemp('hermes_resource_library_test_');
    final repository = await ResourceRepository.open(directory: tempDir);
    final now = DateTime.now().toUtc();

    await repository.saveConversation(
      ResourceConversation(
        sessionId: 'sess-circuit',
        title: '电路实验笔记',
        createdAt: now.subtract(const Duration(hours: 3)),
        updatedAt: now.subtract(const Duration(minutes: 12)),
        messages: [
          ResourceMessage(
            id: 'm1',
            role: 'user',
            text: '串联电路的总电阻怎么算？',
            createdAt: now.subtract(const Duration(minutes: 15)),
          ),
          ResourceMessage(
            id: 'm2',
            role: 'tool',
            text: '计算完成：6 Ω',
            label: '计算器',
            createdAt: now.subtract(const Duration(minutes: 14)),
          ),
          ResourceMessage(
            id: 'm3',
            role: 'assistant',
            text: '串联电路的总电阻等于各电阻之和，即 R = R1 + R2。',
            createdAt: now.subtract(const Duration(minutes: 13)),
          ),
        ],
      ),
    );

    await repository.saveConversation(
      ResourceConversation(
        sessionId: 'sess-travel',
        title: '周末旅行计划',
        createdAt: now.subtract(const Duration(days: 2, hours: 1)),
        updatedAt: now.subtract(const Duration(days: 2)),
        remoteDeleted: true,
        messages: [
          ResourceMessage(
            id: 'm4',
            role: 'user',
            text: '推荐一个适合周末徒步的地方。',
            createdAt: now.subtract(const Duration(days: 2, hours: 1)),
          ),
          ResourceMessage(
            id: 'm5',
            role: 'assistant',
            text: '可以考虑近郊的森林公园，空气很好。',
            createdAt: now.subtract(const Duration(days: 2, minutes: 59)),
          ),
        ],
      ),
    );

    await repository.addFile(
      name: '实验截图.png',
      mime: 'image/png',
      bytes: _onePixelPng,
      sessionId: 'sess-circuit',
    );
    await repository.addFile(
      name: '实验数据.txt',
      mime: 'text/plain',
      bytes: utf8.encode('R1 = 2 Ω, R2 = 4 Ω, R = 6 Ω'),
      sessionId: 'sess-circuit',
    );

    harness = _Harness(tempDir, repository);
  });
  addTearDown(() {
    try {
      if (harness.tempDir.existsSync()) harness.tempDir.deleteSync(recursive: true);
    } catch (_) {
      // Windows 上偶尔残留的文件句柄不影响测试结论。
    }
  });
  return harness;
}

/// 让真实磁盘 IO（仓库删除、索引重写）有机会完成，并推进假异步时钟刷新界面。
Future<void> _pumpUntil(WidgetTester tester, bool Function() condition, {int maxRounds = 150}) async {
  for (var i = 0; i < maxRounds; i++) {
    if (condition()) {
      await tester.pumpAndSettle();
      return;
    }
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
    await tester.pump(const Duration(milliseconds: 10));
  }
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('shows conversations, switches to files and opens image preview', (tester) async {
    _useSmallScreen(tester);
    final harness = await _seedRepository(tester);
    await tester.pumpWidget(_wrap(ResourceLibraryPage(repository: harness.repository)));
    await tester.pumpAndSettle();

    expect(find.text('资源库'), findsOneWidget);
    expect(find.byTooltip('返回'), findsOneWidget);
    expect(find.text('对话'), findsOneWidget);
    expect(find.text('文件'), findsOneWidget);

    // 对话列表：标题、预览、消息数、远程删除标记。
    expect(find.text('电路实验笔记'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsOneWidget);
    expect(find.textContaining('串联电路的总电阻等于各电阻之和'), findsOneWidget);
    expect(find.textContaining('3 条消息'), findsOneWidget);
    expect(find.text('远程已删除'), findsOneWidget);
    expect(tester.takeException(), isNull);

    // 切到文件列表。
    await tester.tap(find.text('文件'));
    await tester.pumpAndSettle();
    expect(find.text('实验截图.png'), findsOneWidget);
    expect(find.text('实验数据.txt'), findsOneWidget);
    expect(find.text('本地'), findsNWidgets(2));
    expect(find.textContaining('会话 sess-circuit'), findsNWidgets(2));
    expect(find.text('电路实验笔记'), findsNothing);
    expect(tester.takeException(), isNull);

    // 图片点击进入预览页，再返回。
    await tester.tap(find.text('实验截图.png'));
    await tester.pumpAndSettle();
    expect(find.byType(InteractiveViewer), findsOneWidget);
    expect(find.text('实验截图.png'), findsOneWidget);
    expect(find.text('实验数据.txt'), findsNothing);

    await tester.tap(find.byTooltip('返回'));
    await tester.pumpAndSettle();
    expect(find.byType(InteractiveViewer), findsNothing);
    expect(find.text('实验数据.txt'), findsOneWidget);

    // 切回对话分段。
    await tester.tap(find.text('对话'));
    await tester.pumpAndSettle();
    expect(find.text('电路实验笔记'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsOneWidget);
  });

  testWidgets('search filters conversations and files, and empty results show hint', (tester) async {
    _useSmallScreen(tester);
    final harness = await _seedRepository(tester);
    await tester.pumpWidget(_wrap(ResourceLibraryPage(repository: harness.repository)));
    await tester.pumpAndSettle();

    expect(find.text('电路实验笔记'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsOneWidget);
    expect(find.text('搜索对话、文件…'), findsNothing);

    await tester.tap(find.byTooltip('搜索'));
    await tester.pumpAndSettle();
    expect(find.text('搜索对话、文件…'), findsOneWidget);
    expect(find.byType(TextField), findsOneWidget);

    await tester.enterText(find.byType(TextField), '旅行');
    await tester.pumpAndSettle();
    expect(find.text('周末旅行计划'), findsOneWidget);
    expect(find.text('电路实验笔记'), findsNothing);
    expect(find.textContaining('串联电路的总电阻'), findsNothing);

    await tester.enterText(find.byType(TextField), '不存在关键词');
    await tester.pumpAndSettle();
    expect(find.text('没有找到匹配内容'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsNothing);

    // 清除搜索后切到文件分段，再按文件名过滤。
    await tester.tap(find.byTooltip('清除搜索'));
    await tester.pumpAndSettle();
    expect(find.text('电路实验笔记'), findsOneWidget);

    await tester.tap(find.text('文件'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'txt');
    await tester.pumpAndSettle();
    expect(find.text('实验数据.txt'), findsOneWidget);
    expect(find.text('实验截图.png'), findsNothing);

    // 关闭搜索输入框后恢复完整列表。
    await tester.tap(find.byTooltip('关闭搜索'));
    await tester.pumpAndSettle();
    expect(find.byType(TextField), findsNothing);
    expect(find.text('实验截图.png'), findsOneWidget);
    expect(find.text('实验数据.txt'), findsOneWidget);
  });

  testWidgets('opens read-only detail, shows messages, resumes online and hides action when remote deleted', (tester) async {
    _useSmallScreen(tester);
    final harness = await _seedRepository(tester);
    String? openedSession;
    await tester.pumpWidget(
      _wrap(
        ResourceLibraryPage(
          repository: harness.repository,
          onOpenConversation: (sessionId) async {
            openedSession = sessionId;
            return true;
          },
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('电路实验笔记'));
    await tester.pumpAndSettle();

    expect(find.text('对话详情'), findsOneWidget);
    expect(find.text('电路实验笔记'), findsOneWidget);
    expect(find.textContaining('3 条消息'), findsOneWidget);
    expect(find.text('串联电路的总电阻怎么算？'), findsOneWidget);
    expect(find.textContaining('串联电路的总电阻等于各电阻之和', findRichText: true), findsWidgets);
    expect(find.text('计算器'), findsOneWidget);
    expect(find.text('计算完成：6 Ω'), findsOneWidget);
    expect(find.text('在对话中打开'), findsOneWidget);
    expect(tester.takeException(), isNull);

    // 在线打开：回调成功后面板 pop 回资源库列表。
    await tester.tap(find.text('在对话中打开'));
    await tester.pumpAndSettle();
    expect(openedSession, 'sess-circuit');
    expect(find.text('对话详情'), findsNothing);
    expect(find.text('资源库'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsOneWidget);

    // 顶栏返回按钮也能从详情回到列表。
    await tester.tap(find.text('电路实验笔记'));
    await tester.pumpAndSettle();
    expect(find.text('对话详情'), findsOneWidget);
    await tester.tap(find.byTooltip('返回'));
    await tester.pumpAndSettle();
    expect(find.text('对话详情'), findsNothing);
    expect(find.text('资源库'), findsOneWidget);

    // 远程已删除的会话：不显示打开按钮，给出仅本地查看的说明。
    await tester.tap(find.text('周末旅行计划'));
    await tester.pumpAndSettle();
    expect(find.text('对话详情'), findsOneWidget);
    expect(find.text('远程已删除，仅本地可查看'), findsOneWidget);
    expect(find.text('在对话中打开'), findsNothing);

    await tester.tap(find.byTooltip('返回'));
    await tester.pumpAndSettle();
    expect(find.text('资源库'), findsOneWidget);
  });

  testWidgets('deletes a conversation and a file after confirmation and updates lists', (tester) async {
    _useSmallScreen(tester);
    final harness = await _seedRepository(tester);
    await tester.pumpWidget(_wrap(ResourceLibraryPage(repository: harness.repository)));
    await tester.pumpAndSettle();

    expect(find.text('电路实验笔记'), findsOneWidget);
    expect(find.text('周末旅行计划'), findsOneWidget);
    expect(find.byTooltip('删除对话'), findsNWidgets(2));

    // 取消删除不改变仓库与列表。
    await tester.tap(find.byTooltip('删除对话').first);
    await tester.pumpAndSettle();
    expect(find.text('删除对话？'), findsOneWidget);
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(find.text('删除对话？'), findsNothing);
    expect(harness.repository.conversations.length, 2);
    expect(find.text('电路实验笔记'), findsOneWidget);

    // 确认删除：仓库与列表同步更新，并提示已删除。
    await tester.tap(find.byTooltip('删除对话').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await _pumpUntil(
      tester,
      () =>
          harness.repository.conversations.length == 1 &&
          find.text('已删除对话「电路实验笔记」').evaluate().isNotEmpty,
    );
    expect(harness.repository.conversations.single.sessionId, 'sess-travel');
    expect(find.text('电路实验笔记'), findsNothing);
    expect(find.text('周末旅行计划'), findsOneWidget);
    expect(find.text('已删除对话「电路实验笔记」'), findsOneWidget);
    expect(find.byTooltip('删除对话'), findsOneWidget);

    // 文件删除。
    await tester.tap(find.text('文件'));
    await tester.pumpAndSettle();
    expect(harness.repository.files.length, 2);
    expect(find.byTooltip('删除文件'), findsNWidgets(2));

    await tester.tap(find.byTooltip('删除文件').first);
    await tester.pumpAndSettle();
    expect(find.text('删除文件？'), findsOneWidget);
    await tester.tap(find.text('删除'));
    await _pumpUntil(
      tester,
      () => harness.repository.files.length == 1 && find.textContaining('已删除文件').evaluate().isNotEmpty,
    );
    expect(harness.repository.files.length, 1);
    expect(find.byTooltip('删除文件'), findsOneWidget);
    expect(find.textContaining('已删除文件'), findsOneWidget);
  });

  testWidgets('empty library shows empty states and renders in dark theme', (tester) async {
    _useSmallScreen(tester);
    late _Harness harness;
    await tester.runAsync(() async {
      final tempDir = await Directory.systemTemp.createTemp('hermes_resource_library_empty_');
      final repository = await ResourceRepository.open(directory: tempDir);
      harness = _Harness(tempDir, repository);
    });
    addTearDown(() {
      try {
        if (harness.tempDir.existsSync()) harness.tempDir.deleteSync(recursive: true);
      } catch (_) {
        // 忽略清理失败。
      }
    });

    await tester.pumpWidget(
      _wrap(ResourceLibraryPage(repository: harness.repository), themeMode: ThemeMode.dark),
    );
    await tester.pumpAndSettle();

    expect(find.text('资源库'), findsOneWidget);
    expect(find.text('还没有对话记录'), findsOneWidget);
    expect(tester.takeException(), isNull);

    await tester.tap(find.text('文件'));
    await tester.pumpAndSettle();
    expect(find.text('还没有上传文件'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
