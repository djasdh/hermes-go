import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';
import '../support/ui/chat_morph_probe.dart';

const String _draft = '第一行\n第二行\n第三行';

class _Scenario {
  const _Scenario(
    this.name,
    this.size, {
    this.textScale = 1.0,
    this.safeArea = EdgeInsets.zero,
  });

  final String name;
  final Size size;
  final double textScale;
  final EdgeInsets safeArea;

  String repro() {
    final safe = safeArea == EdgeInsets.zero
        ? '无安全区'
        : '安全区 左${safeArea.left.toStringAsFixed(0)}/上${safeArea.top.toStringAsFixed(0)}/'
              '右${safeArea.right.toStringAsFixed(0)}/下${safeArea.bottom.toStringAsFixed(0)}dp';
    return '逻辑尺寸 ${size.width.toStringAsFixed(0)}×${size.height.toStringAsFixed(0)}dp，'
        '字体 ${textScale}x，$safe';
  }
}

const List<_Scenario> _scenarios = <_Scenario>[
  _Scenario('基准 390×844 默认字体', Size(390, 844)),
  _Scenario('窄屏 320×568 默认字体', Size(320, 568)),
  _Scenario('窄屏 320×568 1.6x 大字', Size(320, 568), textScale: 1.6),
  _Scenario('窄屏 320×568 2.0x 超大字', Size(320, 568), textScale: 2.0),
  _Scenario('横屏 844×390 默认字体', Size(844, 390)),
  _Scenario(
    '安全区 360×640 1.3x 大字',
    Size(360, 640),
    textScale: 1.3,
    safeArea: EdgeInsets.fromLTRB(8, 44, 8, 34),
  ),
];

String _viewEvidence(WidgetTester tester) {
  final view = tester.view;
  final dpr = view.devicePixelRatio;
  final size = view.physicalSize / dpr;
  final padding = view.padding;
  return '逻辑视口 ${size.width.toStringAsFixed(1)}×${size.height.toStringAsFixed(1)}，dpr=$dpr，'
      'viewInsets.bottom=${(view.viewInsets.bottom / dpr).toStringAsFixed(1)}，'
      'padding 左${(padding.left / dpr).toStringAsFixed(1)}/上${(padding.top / dpr).toStringAsFixed(1)}/'
      '右${(padding.right / dpr).toStringAsFixed(1)}/下${(padding.bottom / dpr).toStringAsFixed(1)}';
}

String _reason(_Scenario scenario, String step, String detail, WidgetTester tester) {
  return '场景「${scenario.name}」[$step]：$detail\n'
      '复现条件：${scenario.repro()}；当前 ${_viewEvidence(tester)}';
}

Rect _visibleRect(WidgetTester tester) {
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  final height = (size.height - keyboard).clamp(0.0, size.height).toDouble();
  return Rect.fromLTWH(0, 0, size.width, height);
}

bool _inside(Rect inner, Rect outer) {
  return inner.left >= outer.left - 0.5 &&
      inner.top >= outer.top - 0.5 &&
      inner.right <= outer.right + 0.5 &&
      inner.bottom <= outer.bottom + 0.5;
}

Finder _inSheet(Finder matching) => find.descendant(of: find.byType(BottomSheet), matching: matching);

Offset _along(Offset direction, double distance) {
  final length = direction.distance;
  if (length == 0) return Offset.zero;
  return Offset(direction.dx / length * distance, direction.dy / length * distance);
}

Future<void> _settleChecked(WidgetTester tester, _Scenario scenario, String step) async {
  final errors = <String>[];
  final previousOnError = FlutterError.onError;
  FlutterError.onError = (details) {
    final summary = details.exceptionAsString().split('\n').first;
    if (!errors.contains(summary)) errors.add(summary);
    previousOnError?.call(details);
  };
  try {
    Future<void> advance([Duration? duration]) async {
      await tester.pump(duration);
      final drained = drainFlutterExceptions(tester);
      if (errors.isEmpty && drained.isNotEmpty) errors.addAll(drained);
    }

    await advance();
    // 弹层动作常在 pop 后的 post-frame 回调里 push 新路由；先给一帧启动路由，
    // 再推进足够的动画时间，最后收一帧确保转场真正落到终态。
    await advance(const Duration(milliseconds: 120));
    await advance(const Duration(milliseconds: 600));
    await advance(const Duration(milliseconds: 120));
    await advance();
  } finally {
    FlutterError.onError = previousOnError;
  }
  expect(
    errors,
    isEmpty,
    reason: _reason(scenario, step, '出现 Flutter 异常：${errors.join(' | ')}', tester),
  );
}

Finder _scrollableContaining(WidgetTester tester, Finder child) {
  final nearest = find.ancestor(of: child, matching: find.byType(Scrollable)).first;
  final element = tester.element(nearest);
  return find.byElementPredicate((candidate) => identical(candidate, element));
}

Finder _sheetListViewScrollable() {
  final listView = _inSheet(find.byType(ListView));
  return find.descendant(of: listView, matching: find.byType(Scrollable)).first;
}

void _expectHit(WidgetTester tester, _Scenario scenario, String step, Finder target) {
  final found = target.evaluate();
  expect(
    found,
    hasLength(1),
    reason: _reason(scenario, step, '目标应唯一存在，实际匹配 ${found.length} 个', tester),
  );
  final rect = tester.getRect(target);
  final visible = _visibleRect(tester);
  expect(
    rect.isEmpty || visible.intersect(rect) != rect,
    isFalse,
    reason: _reason(scenario, step, '目标 $rect 未完整落在可见区域 $visible', tester),
  );
  expect(
    target.hitTestable(),
    findsOneWidget,
    reason: _reason(scenario, step, '目标 $rect 中心无法命中（可能被裁剪或遮挡）', tester),
  );
}

Future<void> _bringIntoView(
  WidgetTester tester,
  _Scenario scenario,
  String step,
  Finder target, {
  required Finder scrollable,
  Offset forward = const Offset(0, -120),
  bool horizontal = false,
}) async {
  expect(
    scrollable,
    findsOneWidget,
    reason: _reason(scenario, step, '应找到唯一可滚动容器', tester),
  );
  var reached = false;
  for (var attempt = 0; attempt < 40; attempt++) {
    final clip = _visibleRect(tester).intersect(tester.getRect(scrollable));
    final targets = target.evaluate();
    if (targets.length == 1 && clip.width > 0 && clip.height > 0) {
      final rect = tester.getRect(target);
      if (_inside(rect, clip) && target.hitTestable().evaluate().length == 1) {
        reached = true;
        break;
      }
      if (_inside(rect, clip)) {
        // 已经完整在滚动视口内却仍不可命中，继续拖拽不会改变遮挡关系。
        break;
      }
      final horizontalGap = rect.left < clip.left
          ? clip.left - rect.left
          : rect.right > clip.right
          ? rect.right - clip.right
          : 0.0;
      final verticalGap = rect.top < clip.top
          ? clip.top - rect.top
          : rect.bottom > clip.bottom
          ? rect.bottom - clip.bottom
          : 0.0;
      final double slack;
      final Offset direction;
      final double gap;
      if (horizontal) {
        slack = clip.width - rect.width;
        direction = rect.left < clip.left ? -forward : forward;
        gap = horizontalGap;
      } else {
        slack = clip.height - rect.height;
        direction = rect.top < clip.top ? -forward : forward;
        gap = verticalGap;
      }
      // tester.drag 的前 kDragSlopDefault 像素用于越过手势判定，不产生滚动；
      // 偏移量需额外加上 slop，同时不能越过目标完整落入视口后剩余的 slack。
      final margin = slack > 0 ? (slack * 0.25).clamp(0.0, 4.0).toDouble() : 0.0;
      final shift = gap <= 0 ? 0.0 : gap + margin;
      final distance = gap > 0
          ? (kDragSlopDefault + shift).clamp(kDragSlopDefault, 220.0).toDouble()
          : 120.0;
      await tester.drag(scrollable, _along(direction, distance));
    } else {
      await tester.drag(scrollable, forward);
    }
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 60));
  }
  if (!reached) {
    final targets = target.evaluate();
    final detail = targets.isEmpty
        ? '真实拖拽 40 次后目标仍未构建'
        : '真实拖拽 40 次后目标 ${
            tester.getRect(target)
          } 仍无法完整命中，滚动视口 ${_visibleRect(tester).intersect(tester.getRect(scrollable))}，'
              'hitTestable=${target.hitTestable().evaluate().length}';
    fail(_reason(scenario, step, detail, tester));
  }
  await tester.pump();
}

Future<ChatHarness> _mountScenario(
  WidgetTester tester,
  _Scenario scenario, {
  required String draft,
}) async {
  SharedPreferences.setMockInitialValues(<String, Object>{});
  final chat = await mountChat(tester);
  addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
  tester.platformDispatcher.textScaleFactorTestValue = scenario.textScale;
  setLogicalSize(tester, scenario.size);
  if (scenario.safeArea != EdgeInsets.zero) {
    final dpr = tester.view.devicePixelRatio;
    final padding = FakeViewPadding(
      left: scenario.safeArea.left * dpr,
      top: scenario.safeArea.top * dpr,
      right: scenario.safeArea.right * dpr,
      bottom: scenario.safeArea.bottom * dpr,
    );
    tester.view.padding = padding;
    tester.view.viewPadding = padding;
  }
  await _settleChecked(tester, scenario, '应用视口、字体与安全区');

  chat.controller.messages.addAll([
    HermesChatMessage(id: 1, role: HermesChatRole.user, text: '历史问题'),
    HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '历史回答'),
  ]);
  chat.controller.emit();
  await _settleChecked(tester, scenario, '载入已有会话');

  final field = find.byType(TextField);
  _expectHit(tester, scenario, '输入草稿前', field);
  await tester.tap(field);
  await tester.pump();
  await tester.enterText(field, draft);
  await _settleChecked(tester, scenario, '输入多行草稿后');
  expect(
    tester.widget<TextField>(field).controller!.text,
    draft,
    reason: _reason(scenario, '输入多行草稿后', '草稿内容被改变', tester),
  );
  return chat;
}

Future<void> _expectSafeInsets(WidgetTester tester, _Scenario scenario) async {
  if (scenario.safeArea == EdgeInsets.zero) return;
  final moreRect = tester.getRect(find.byTooltip('更多'));
  expect(
    moreRect.top,
    greaterThanOrEqualTo(scenario.safeArea.top - 0.5),
    reason: _reason(scenario, '安全区顶栏', '「更多」按钮 $moreRect 侵入顶部安全区', tester),
  );
  final sheetScrollable = _inSheet(find.byType(Scrollable));
  final scrollRect = tester.getRect(sheetScrollable);
  final logicalHeight = scenario.size.height;
  expect(
    scrollRect.bottom,
    lessThanOrEqualTo(logicalHeight - scenario.safeArea.bottom + 0.5),
    reason: _reason(scenario, '安全区底部弹层', '弹层滚动区 $scrollRect 侵入底部安全区', tester),
  );
}

Future<void> _openMore(WidgetTester tester, _Scenario scenario) async {
  final more = find.byTooltip('更多');
  _expectHit(tester, scenario, '打开「更多」前', more);
  await tester.tap(more);
  await _settleChecked(tester, scenario, '打开「更多」菜单');
  expect(
    find.byType(BottomSheet),
    findsOneWidget,
    reason: _reason(scenario, '打开「更多」菜单', '应出现唯一的底部弹层', tester),
  );
  final canvas = _inSheet(find.text('智能画布'));
  _expectHit(tester, scenario, '打开「更多」菜单后', canvas);
  await _expectSafeInsets(tester, scenario);
}

Future<void> _tapMoreTile(
  WidgetTester tester,
  _Scenario scenario,
  String title, {
  required bool expectInitiallyOffscreen,
}) async {
  final sheetScrollable = _inSheet(find.byType(Scrollable));
  expect(
    sheetScrollable,
    findsOneWidget,
    reason: _reason(scenario, '更多菜单滚动', '更多菜单内应只有一个滚动视图', tester),
  );
  final tile = _inSheet(find.text(title));
  expect(
    tile,
    findsOneWidget,
    reason: _reason(scenario, '更多菜单入口', '找不到「$title」', tester),
  );
  if (expectInitiallyOffscreen) {
    expect(
      tile.hitTestable(),
      findsNothing,
      reason: _reason(
        scenario,
        '更多菜单滚动前',
        '屏外入口「$title」不应可命中，实际 rect=${tester.getRect(tile)}，'
            '滚动区=${tester.getRect(sheetScrollable)}',
        tester,
      ),
    );
  }
  await _bringIntoView(
    tester,
    scenario,
    '真实滚动更多菜单到「$title」',
    tile,
    scrollable: sheetScrollable,
  );
  await _settleChecked(tester, scenario, '滚动更多菜单到「$title」');
  _expectHit(tester, scenario, '更多菜单滚动后「$title」', tile);
  await tester.tap(tile);
  await _settleChecked(tester, scenario, '点击更多菜单「$title」后');
}

Future<void> _expectChatRestoredAndSend(
  WidgetTester tester,
  _Scenario scenario,
  ChatHarness chat, {
  required String step,
}) async {
  expect(
    find.byType(BottomSheet),
    findsNothing,
    reason: _reason(scenario, step, '返回聊天页后不应残留底部弹层', tester),
  );
  final field = find.byType(TextField);
  expect(
    field,
    findsOneWidget,
    reason: _reason(scenario, step, '返回聊天页后应只有一个主输入框', tester),
  );
  expect(
    tester.widget<TextField>(field).controller!.text,
    _draft,
    reason: _reason(scenario, step, '返回后草稿应保持原样', tester),
  );
  for (final label in <String>['历史会话', 'Live 语音', '更多']) {
    _expectHit(tester, scenario, '$step：顶栏「$label」', find.byTooltip(label));
  }
  _expectHit(tester, scenario, '$step：主输入框', field);
  final shellIssues = composerShellIssues(tester, '$step 场景「${scenario.name}」');
  expect(
    shellIssues,
    isEmpty,
    reason: _reason(scenario, step, '返回后输入条外壳越界：${shellIssues.join(' | ')}', tester),
  );
  final send = find.byIcon(Icons.arrow_upward_rounded);
  _expectHit(tester, scenario, '$step：发送按钮', send);
  await tester.tap(send);
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
  await tester.pump();
  final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
  expect(
    submits.map((request) => request.params['text']).toList(),
    contains(_draft),
    reason: _reason(scenario, step, '发送按钮未提交原草稿，实际提交 $_draft -> ${submits.map((r) => r.params['text']).toList()}', tester),
  );
  await _settleChecked(tester, scenario, '$step：提交草稿后');
  expect(
    tester.widget<TextField>(field).controller!.text,
    isEmpty,
    reason: _reason(scenario, step, '发送后输入框应清空', tester),
  );
}

Future<Map<Object?, Object?>> _historyRequest(String method, Map<String, Object?> params) async {
  if (method == 'session.list') {
    final scope = params['scope'];
    if (scope == 'stored') {
      final query = (params['query'] as String?)?.trim() ?? '';
      final rows = <Map<Object?, Object?>>[
        <Object?, Object?>{
          'id': 'stored-1',
          'session_id': 'stored-1',
          'resolved_id': 'runtime-1',
          'root_title': '历史会话 A',
          'title': '历史会话 A',
          'preview': '预览 A',
          'source': 'cli',
          'model': 'deepseek-chat',
          'cwd': '/root/workspace',
          'git_branch': 'main',
          'started_at': 1700000000,
          'message_count': 12,
          'running': false,
          'pinned': false,
          'last_active_at': 1700000100,
        },
        <Object?, Object?>{
          'id': 'stored-2',
          'session_id': 'stored-2',
          'resolved_id': 'runtime-2',
          'root_title': '历史会话 B',
          'title': '历史会话 B',
          'preview': '预览 B',
          'source': 'cli',
          'model': 'deepseek-chat',
          'cwd': '/root/workspace',
          'git_branch': 'main',
          'started_at': 1700000000,
          'message_count': 4,
          'running': false,
          'pinned': false,
          'last_active_at': 1700000200,
        },
      ];
      final filtered = query.isEmpty
          ? rows
          : rows.where((row) => '${row['title']}'.contains(query)).toList();
      return <Object?, Object?>{'sessions': filtered, 'scope': 'stored', 'next_cursor': null};
    }
    return <Object?, Object?>{'sessions': <Object?>[], 'scope': scope ?? 'live', 'next_cursor': null};
  }
  if (method == 'commands.catalog') {
    return <Object?, Object?>{
      'pairs': <Object?>[],
      'categories': <Object?>[
        <Object?, Object?>{
          'name': 'Info',
          'pairs': <Object?>[
            <Object?>['/status', '查看会话状态'],
          ],
        },
      ],
    };
  }
  return defaultRequest(method);
}

void main() {
  for (final scenario in _scenarios) {
    testWidgets('变形：${scenario.name} 从更多真实滚动进入设置界面并恢复草稿与发送', (tester) async {
      final chat = await _mountScenario(tester, scenario, draft: _draft);
      await _openMore(tester, scenario);

      final sheetScrollable = _inSheet(find.byType(Scrollable));
      final settingsTile = _inSheet(find.text('设置'));
      expect(
        settingsTile,
        findsOneWidget,
        reason: _reason(scenario, '更多菜单入口', '找不到屏外「设置」入口', tester),
      );
      expect(
        settingsTile.hitTestable(),
        findsNothing,
        reason: _reason(
          scenario,
          '更多菜单滚动前',
          '屏外「设置」不应可命中，实际 rect=${tester.getRect(settingsTile)}，'
              '滚动区=${tester.getRect(sheetScrollable)}',
          tester,
        ),
      );
      await _bringIntoView(
        tester,
        scenario,
        '真实滚动更多菜单到「设置」',
        settingsTile,
        scrollable: sheetScrollable,
      );
      await _settleChecked(tester, scenario, '真实滚动更多菜单到「设置」后');
      _expectHit(tester, scenario, '更多菜单滚动后「设置」', settingsTile);
      await tester.tap(settingsTile);
      await _settleChecked(tester, scenario, '点击更多菜单「设置」后');

      expect(
        _inSheet(find.text('设置')),
        findsOneWidget,
        reason: _reason(scenario, '设置弹层', '设置弹层未打开', tester),
      );
      final interfaceTab = _inSheet(find.text('界面'));
      expect(
        interfaceTab,
        findsOneWidget,
        reason: _reason(scenario, '设置标签', '找不到「界面」标签', tester),
      );
      if (interfaceTab.hitTestable().evaluate().isEmpty) {
        final tabScrollable = _scrollableContaining(tester, interfaceTab);
        await _bringIntoView(
          tester,
          scenario,
          '真实横拖设置标签到「界面」',
          interfaceTab,
          scrollable: tabScrollable,
          forward: const Offset(-120, 0),
          horizontal: true,
        );
        await _settleChecked(tester, scenario, '横拖设置标签到「界面」后');
      }
      _expectHit(tester, scenario, '设置标签「界面」', interfaceTab);
      await tester.tap(interfaceTab);
      await _settleChecked(tester, scenario, '切换到设置「界面」标签');

      expect(
        _inSheet(find.text('主题模式')),
        findsOneWidget,
        reason: _reason(scenario, '界面标签内容', '界面面板未渲染主题模式', tester),
      );
      final interfaceScrollable = _scrollableContaining(tester, _inSheet(find.text('主题模式')));
      final landscapeSwitch = _inSheet(find.byKey(const ValueKey('ui_allow_landscape')));
      await _bringIntoView(
        tester,
        scenario,
        '真实滚动界面设置到「允许横屏显示」',
        landscapeSwitch,
        scrollable: interfaceScrollable,
      );
      await _settleChecked(tester, scenario, '滚动界面设置到「允许横屏显示」后');
      _expectHit(tester, scenario, '界面设置「允许横屏显示」开关', landscapeSwitch);
      expect(
        tester.widget<SwitchListTile>(landscapeSwitch).value,
        isFalse,
        reason: _reason(scenario, '界面设置开关初值', '默认应为关闭', tester),
      );
      await tester.tap(landscapeSwitch);
      await _settleChecked(tester, scenario, '切换「允许横屏显示」开关');
      final toggled = _inSheet(find.byKey(const ValueKey('ui_allow_landscape')));
      expect(
        tester.widget<SwitchListTile>(toggled).value,
        isTrue,
        reason: _reason(scenario, '界面设置开关结果', '点击后开关应变为开启', tester),
      );
      final prefs = await SharedPreferences.getInstance();
      expect(
        prefs.getBool('ui.allow_landscape'),
        isTrue,
        reason: _reason(scenario, '界面设置持久化', '「ui.allow_landscape」未写入偏好设置', tester),
      );

      await tester.binding.handlePopRoute();
      await _settleChecked(tester, scenario, '关闭设置弹层返回聊天页');
      await _expectChatRestoredAndSend(tester, scenario, chat, step: '设置界面往返后');
    });

    testWidgets('变形：${scenario.name} 从更多真实滚动进入历史会话并恢复草稿与发送', (tester) async {
      final chat = await _mountScenario(tester, scenario, draft: _draft);
      chat.runtime.onRequest = _historyRequest;
      await _openMore(tester, scenario);
      await _tapMoreTile(tester, scenario, '历史会话', expectInitiallyOffscreen: false);

      expect(
        _inSheet(find.text('历史会话')),
        findsOneWidget,
        reason: _reason(scenario, '历史弹层', '历史会话弹层未打开', tester),
      );
      await _settleChecked(tester, scenario, '历史弹层加载会话');
      expect(
        chat.controller.sessions.map((row) => row.title).toSet(),
        containsAll(<String>['历史会话 A', '历史会话 B']),
        reason: _reason(
          scenario,
          '历史会话加载结果',
          '应载入两条历史会话，实际 ${chat.controller.sessions.map((row) => row.title).toList()}',
          tester,
        ),
      );
      final historyRowA = _inSheet(find.text('历史会话 A'));
      final historyScrollable = _sheetListViewScrollable();
      await _bringIntoView(
        tester,
        scenario,
        '真实滚动历史会话列表到「历史会话 A」',
        historyRowA,
        scrollable: historyScrollable,
      );
      await _settleChecked(tester, scenario, '滚动历史会话列表到「历史会话 A」后');
      _expectHit(tester, scenario, '历史会话列表项「历史会话 A」', historyRowA);
      final searchField = _inSheet(find.byType(TextField));
      _expectHit(tester, scenario, '历史会话搜索框', searchField);
      await tester.enterText(searchField, '历史会话 B');
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 350));
      await _settleChecked(tester, scenario, '历史会话搜索「历史会话 B」');
      final storedQueries = chat.runtime.requests
          .where((r) => r.method == 'session.list' && r.params['scope'] == 'stored')
          .map((r) => r.params['query'])
          .toList();
      expect(
        storedQueries,
        contains('历史会话 B'),
        reason: _reason(scenario, '历史会话搜索请求', '未发出带 query 的 stored 请求，实际 $storedQueries', tester),
      );
      expect(
        chat.controller.sessions.map((row) => row.title).toList(),
        <String>['历史会话 B'],
        reason: _reason(scenario, '历史会话搜索结果', '搜索后应只剩「历史会话 B」', tester),
      );
      final clearButton = _inSheet(find.byTooltip('清除'));
      _expectHit(tester, scenario, '历史会话清除搜索按钮', clearButton);
      await tester.tap(clearButton);
      await _settleChecked(tester, scenario, '清除历史会话搜索');
      expect(
        chat.controller.sessions.map((row) => row.title).toSet(),
        containsAll(<String>['历史会话 A', '历史会话 B']),
        reason: _reason(scenario, '清除搜索后历史会话', '清除后应恢复两条历史会话', tester),
      );

      await tester.binding.handlePopRoute();
      await _settleChecked(tester, scenario, '关闭历史会话弹层返回聊天页');
      await _expectChatRestoredAndSend(tester, scenario, chat, step: '历史会话往返后');
    });
  }

  for (final scenario in _scenarios) {
    testWidgets('变形：${scenario.name} 从更多真实滚动进入命令面板搜索并执行命令', (tester) async {
      final chat = await _mountScenario(tester, scenario, draft: _draft);
      chat.runtime.onRequest = _historyRequest;
      await _openMore(tester, scenario);
      await _tapMoreTile(tester, scenario, '命令面板', expectInitiallyOffscreen: true);

      expect(
        _inSheet(find.text('命令面板')),
        findsOneWidget,
        reason: _reason(scenario, '命令面板弹层', '命令面板未打开', tester),
      );
      final searchField = _inSheet(find.byType(TextField));
      _expectHit(tester, scenario, '命令面板搜索框', searchField);
      await tester.enterText(searchField, '状态');
      await tester.pump();
      await _settleChecked(tester, scenario, '命令面板搜索「状态」');
      final resultTile = _inSheet(find.text('会话状态'));
      expect(
        resultTile,
        findsOneWidget,
        reason: _reason(scenario, '命令面板搜索结果', '找不到「会话状态」结果', tester),
      );
      final commandScrollable = _sheetListViewScrollable();
      await _bringIntoView(
        tester,
        scenario,
        '真实滚动命令面板到搜索结果',
        resultTile,
        scrollable: commandScrollable,
      );
      await _settleChecked(tester, scenario, '命令面板定位搜索结果');
      _expectHit(tester, scenario, '命令面板搜索结果「会话状态」', resultTile);
      await tester.tap(resultTile);
      await _settleChecked(tester, scenario, '执行命令面板「会话状态」');
      final dispatches = chat.runtime.requests.where((request) => request.method == 'command.dispatch').toList();
      expect(
        dispatches.map((request) => request.params['name']).toList(),
        contains('status'),
        reason: _reason(
          scenario,
          '命令执行请求',
          '点击「会话状态」应发送 command.dispatch status，实际 ${dispatches.map((r) => r.params)}',
          tester,
        ),
      );
      await _expectChatRestoredAndSend(tester, scenario, chat, step: '命令面板执行后');
    });

    testWidgets('变形：${scenario.name} 从更多真实滚动进入模型面板并刷新模型列表', (tester) async {
      final chat = await _mountScenario(tester, scenario, draft: _draft);
      await _openMore(tester, scenario);
      await _tapMoreTile(tester, scenario, '模型', expectInitiallyOffscreen: false);

      expect(
        _inSheet(find.text('模型与 API Key')),
        findsOneWidget,
        reason: _reason(scenario, '模型弹层', '模型面板未打开', tester),
      );
      final refresh = _inSheet(find.byTooltip('刷新模型列表'));
      _expectHit(tester, scenario, '模型面板刷新按钮', refresh);
      final before = chat.runtime.requests.where((request) => request.method == 'model.options').length;
      await tester.tap(refresh);
      await _settleChecked(tester, scenario, '点击模型面板刷新');
      final after = chat.runtime.requests.where((request) => request.method == 'model.options').length;
      final refreshed = chat.runtime.requests.where(
        (request) => request.method == 'model.options' && request.params['refresh'] == true,
      );
      expect(
        after,
        greaterThan(before),
        reason: _reason(scenario, '模型刷新请求', '点击刷新后 model.options 次数未增加：$before -> $after', tester),
      );
      expect(
        refreshed,
        isNotEmpty,
        reason: _reason(scenario, '模型刷新请求', '刷新请求未携带 refresh=true', tester),
      );

      await tester.binding.handlePopRoute();
      await _settleChecked(tester, scenario, '关闭模型弹层返回聊天页');
      await _expectChatRestoredAndSend(tester, scenario, chat, step: '模型面板往返后');
    });

    testWidgets('变形：${scenario.name} 从更多真实滚动进入手机操控并返回', (tester) async {
      final chat = await _mountScenario(tester, scenario, draft: _draft);
      await _openMore(tester, scenario);
      await _tapMoreTile(tester, scenario, '手机操控', expectInitiallyOffscreen: false);

      expect(
        find.text('手机操控'),
        findsOneWidget,
        reason: _reason(scenario, '手机操控页面', '未进入手机操控页面', tester),
      );
      final back = find.byTooltip('返回');
      _expectHit(tester, scenario, '手机操控页面返回按钮', back);
      await tester.tap(back);
      await _settleChecked(tester, scenario, '从手机操控返回聊天页');
      expect(
        find.text('手机操控'),
        findsNothing,
        reason: _reason(scenario, '手机操控页面返回', '返回后页面仍残留', tester),
      );
      await _expectChatRestoredAndSend(tester, scenario, chat, step: '手机操控往返后');
    });
  }

  testWidgets('高度 320dp 横屏真实打开历史、模型与命令面板不触发高度异常', (tester) async {
    final scenario = _Scenario('高度 320dp 横屏 568×320', Size(568, 320));
    final chat = await _mountScenario(tester, scenario, draft: _draft);
    chat.runtime.onRequest = _historyRequest;
    for (final entry in const <({String tile, String heading})>[
      (tile: '历史会话', heading: '历史会话'),
      (tile: '模型', heading: '模型与 API Key'),
      (tile: '命令面板', heading: '命令面板'),
    ]) {
      await _openMore(tester, scenario);
      await _tapMoreTile(tester, scenario, entry.tile, expectInitiallyOffscreen: false);
      expect(
        _inSheet(find.text(entry.heading)),
        findsOneWidget,
        reason: _reason(scenario, '高度 320dp 打开「${entry.tile}」', '应真实打开「${entry.heading}」面板', tester),
      );
      await tester.binding.handlePopRoute();
      await _settleChecked(tester, scenario, '关闭「${entry.tile}」面板返回聊天页');
      expect(
        find.byType(BottomSheet),
        findsNothing,
        reason: _reason(scenario, '关闭「${entry.tile}」面板', '返回聊天页后不应残留底部弹层', tester),
      );
    }
    await _expectChatRestoredAndSend(tester, scenario, chat, step: '高度 320dp 三面板往返后');
  });
}
