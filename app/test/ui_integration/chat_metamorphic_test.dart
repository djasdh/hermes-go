import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';
import '../support/ui/chat_morph_probe.dart';

// 吉祥物持续绘制，只推进布局和路由动画所需的帧。
Future<void> _advance(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  await tester.pump();
}

// 从当前页面提取带提示的入口，补上没有提示的输入和发送控件。
// 只在聊天页处于前台时采样，避免把弹层正常拦截的操作判为丢失。
Set<String> _actions(WidgetTester tester, String step) {
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  final area = Rect.fromLTWH(0, 0, size.width, size.height - keyboard);
  final labels = tester.widgetList<Tooltip>(find.byType(Tooltip)).map((w) => w.message).whereType<String>();
  final targets = {
    for (final label in labels) label: find.byTooltip(label),
    '输入框': find.byType(TextField),
    if (find.byIcon(Icons.arrow_upward_rounded).evaluate().isNotEmpty) '发送': find.byIcon(Icons.arrow_upward_rounded),
  };
  for (final MapEntry(key: name, value: target) in targets.entries) {
    final reason = '$step：$name，可用区域 $area';
    expect(target, findsOneWidget, reason: reason);
    final rect = tester.getRect(target);
    expect(rect.isEmpty || area.intersect(rect) != rect, isFalse, reason: '$reason，控件 $rect');
    expect(target.hitTestable(), findsOneWidget, reason: '$reason，控件 $rect 中心无法命中');
  }
  return targets.keys.toSet();
}

// 复用原有 _actions 断言，同时排空 Flutter 异常并检查输入条外框是否完整落在
// 键盘上方。_actions 失败会抛 TestFailure，这里转成可比较的采样结果。
Future<({Set<String> actions, List<String> issues})> _audit(
  WidgetTester tester,
  String step, {
  bool collectErrors = true,
}) async {
  final errors = await settleAndCollectErrors(tester);
  final issues = <String>[
    ...composerShellIssues(tester, step),
    if (collectErrors) ...errors,
  ];
  var actions = <String>{};
  try {
    actions = _actions(tester, step);
  } on TestFailure catch (error) {
    issues.add(error.toString());
  }
  return (actions: actions, issues: issues);
}

void main() {
  for (final withHistory in [false, true]) {
    testWidgets('变形：${withHistory ? "已有会话" : "空会话"}跨断点缩放后保留操作能力', (tester) async {
      final chat = await mountChat(tester);
      if (withHistory) {
        chat.controller.messages.add(HermesChatMessage(id: 1, role: HermesChatRole.user, text: '历史消息'));
        chat.controller.emit();
      }
      Future<Set<String>> resize(double width) async {
        tester.view.physicalSize = Size(width, 640) * tester.view.devicePixelRatio;
        await _advance(tester);
        return _actions(tester, '宽度 $width dp');
      }

      final wide = await resize(480);
      // 宽屏额外提供运行时和模型快捷方式，窄屏允许收起这两个副本。
      final common = wide.difference({'Hermes 已连接', chat.controller.currentModelLabel});
      for (final width in <double>[431, 430, 429, 360, 320, 480]) {
        final current = await resize(width);
        expect(current, unorderedEquals(width >= 430 ? wide : common), reason: '480 → $width dp，入口集合变化');
      }
    });
  }

  for (final menuFirst in [false, true]) {
    final order = menuFirst ? '菜单 → 键盘' : '键盘 → 菜单';
    testWidgets('变形：窄屏草稿经过 $order 往返后仍能原样发送', (tester) async {
      SharedPreferences.setMockInitialValues({});
      final chat = await mountChat(tester);
      tester.view.physicalSize = const Size(320, 568) * tester.view.devicePixelRatio;
      await _advance(tester);
      final field = find.byType(TextField);
      const draft = '第一行\n第二行\n第三行';
      await tester.tap(field);
      await tester.enterText(field, draft);
      await _advance(tester);
      final before = _actions(tester, '输入草稿');

      Future<void> keyboard() async {
        await tester.tap(field);
        tester.view.viewInsets = FakeViewPadding(bottom: 260 * tester.view.devicePixelRatio);
        await _advance(tester);
        expect(_actions(tester, '键盘打开'), unorderedEquals(before));
        tester.view.resetViewInsets();
      }

      Future<void> menu() async {
        await tester.tap(find.byTooltip('更多'));
        await _advance(tester);
        expect(find.text('智能画布').hitTestable(), findsOneWidget);
        await tester.binding.handlePopRoute();
      }

      for (final action in menuFirst ? [menu, keyboard] : [keyboard, menu]) {
        await action();
        await _advance(tester);
        expect(find.byType(BottomSheet), findsNothing);
        expect(_actions(tester, order), unorderedEquals(before));
        expect(tester.widget<TextField>(field).controller!.text, draft);
      }
      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await _advance(tester);
      final submits = chat.runtime.requests.where((r) => r.method == 'prompt.submit');
      expect(submits.map((r) => r.params['text']), [draft]);
    });
  }

  testWidgets('变形：连续宽度粗扫并在异常处细化历史顶栏临界宽度', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final chat = await mountChat(tester);
    final widths = <double>[
      for (var width = 220.0; width <= 760; width += 20) width,
      430,
    ]..sort();

    final emptyChecks = <double>[];
    final emptyActions = <double, Set<String>>{};
    final historyFailing = <double>[];
    final historyPassing = <double>[];
    Set<String>? wideEmpty;
    Set<String>? compactEmpty;

    // 先扫空会话：当前实现除极小高度外宽度一路可用，同时记录 430dp 前后入口集合。
    for (final width in widths) {
      setLogicalSize(tester, Size(width, 640));
      final sample = await _audit(tester, '空会话宽度 $width dp');
      if (width == 480) wideEmpty = sample.actions;
      if (sample.issues.isEmpty) {
        emptyChecks.add(width);
        emptyActions[width] = sample.actions;
        if (width < 430) compactEmpty = sample.actions;
      }
      if (width >= 320) {
        expect(sample.issues, isEmpty, reason: '空会话宽度 $width dp 不应丢失操作能力');
      }
    }
    expect(emptyChecks, containsAll(widths.where((w) => w >= 320)));
    expect(wideEmpty, isNotNull);
    expect(compactEmpty, isNotNull);
    final emptyCommon = wideEmpty!.difference({'Hermes 已连接', chat.controller.currentModelLabel});
    for (final entry in emptyActions.entries) {
      expect(
        entry.value,
        unorderedEquals(entry.key >= 430 ? wideEmpty : emptyCommon),
        reason: '空会话宽度 ${entry.key} dp 入口集合变化',
      );
    }

    // 再扫已有会话：小宽度会触发顶栏溢出，粗扫后只在异常区间附近细化。
    chat.controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '历史问题'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '历史回答'),
    ]);
    chat.controller.emit();
    final historyWide = await _audit(tester, '已有会话基准宽度');
    expect(historyWide.issues, isEmpty);
    final historyCommon = historyWide.actions.difference({'Hermes 已连接', chat.controller.currentModelLabel});
    for (final width in widths) {
      setLogicalSize(tester, Size(width, 640));
      final sample = await _audit(tester, '已有会话宽度 $width dp');
      if (sample.issues.isEmpty) {
        historyPassing.add(width);
        final expected = width >= 430 ? historyWide.actions : historyCommon;
        expect(sample.actions, unorderedEquals(expected), reason: '已有会话宽度 $width dp 入口集合变化');
      } else {
        historyFailing.add(width);
      }
      if (width >= 320) {
        expect(sample.issues, isEmpty, reason: '已有会话宽度 $width dp 不应丢失操作能力');
      }
    }
    expect(historyFailing, isNotEmpty, reason: '粗扫应捕获历史顶栏在窄宽度下的异常');
    expect(historyPassing, containsAll(widths.where((w) => w >= 320)));

    final highestFailingBelow320 = historyFailing.where((w) => w < 320).reduce((a, b) => a > b ? a : b);
    final lowestPassingAbove = historyPassing.where((w) => w > highestFailingBelow320).reduce((a, b) => a < b ? a : b);
    Future<bool> widthPasses(double width) async {
      setLogicalSize(tester, Size(width, 640));
      final sample = await _audit(tester, '细化已有会话宽度 $width dp', collectErrors: false);
      return sample.issues.isEmpty;
    }

    final criticalWidth = await refineBoundary(
      good: lowestPassingAbove,
      bad: highestFailingBelow320,
      passes: widthPasses,
      label: '已有会话顶栏临界宽度',
    );
    debugPrint('宽度粗扫：已有会话顶栏最小可用宽度 ≈ ${criticalWidth.toStringAsFixed(2)} dp');
    expect(await widthPasses(criticalWidth + 0.5), isTrue);
    expect(await widthPasses(criticalWidth - 0.5), isFalse);
    expect(historyPassing, contains(280));
  });

  testWidgets('变形：连续高度粗扫并在异常处细化空会话与已有会话临界高度', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final chat = await mountChat(tester);
    setLogicalSize(tester, const Size(320, 640));
    final heights = <double>[for (var height = 80.0; height <= 800; height += 40) height];

    final emptyPassing = <double>[];
    final emptyFailing = <double>[];
    final historyPassing = <double>[];
    final historyFailing = <double>[];
    Set<String>? compactActions;

    for (final height in heights) {
      setLogicalSize(tester, Size(320, height));
      final sample = await _audit(tester, '空会话高度 $height dp');
      if (sample.issues.isEmpty) {
        emptyPassing.add(height);
        compactActions ??= sample.actions;
      } else {
        emptyFailing.add(height);
      }
      if (height >= 240) {
        expect(sample.issues, isEmpty, reason: '空会话高度 $height dp 不应丢失操作能力');
      }
    }
    expect(emptyFailing, isNotEmpty, reason: '粗扫应捕获空会话最小高度异常');
    expect(compactActions, isNotNull);
    final emptyHighFail = emptyFailing.reduce((a, b) => a > b ? a : b);
    final emptyLowPass = emptyPassing.where((h) => h > emptyHighFail).reduce((a, b) => a < b ? a : b);
    Future<bool> emptyHeightPasses(double height) async {
      setLogicalSize(tester, Size(320, height));
      final sample = await _audit(tester, '细化空会话高度 $height dp', collectErrors: false);
      return sample.issues.isEmpty;
    }

    final emptyCritical = await refineBoundary(
      good: emptyLowPass,
      bad: emptyHighFail,
      passes: emptyHeightPasses,
      label: '空会话临界高度',
      tolerance: 0.5,
    );
    debugPrint('高度粗扫：空会话最小可用高度 ≈ ${emptyCritical.toStringAsFixed(2)} dp');
    expect(await emptyHeightPasses(emptyCritical + 0.5), isTrue);
    expect(await emptyHeightPasses(emptyCritical - 0.5), isFalse);

    chat.controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '历史问题'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '历史回答'),
    ]);
    chat.controller.emit();
    for (final height in heights) {
      setLogicalSize(tester, Size(320, height));
      final sample = await _audit(tester, '已有会话高度 $height dp');
      if (sample.issues.isEmpty) {
        historyPassing.add(height);
        expect(sample.actions, unorderedEquals(compactActions!), reason: '已有会话高度 $height dp 入口集合变化');
      } else {
        historyFailing.add(height);
      }
      if (height >= 240) {
        expect(sample.issues, isEmpty, reason: '已有会话高度 $height dp 不应丢失操作能力');
      }
    }
    expect(historyFailing, isNotEmpty, reason: '粗扫应捕获已有会话最小高度异常');
    final historyHighFail = historyFailing.reduce((a, b) => a > b ? a : b);
    final historyLowPass = historyPassing.where((h) => h > historyHighFail).reduce((a, b) => a < b ? a : b);
    Future<bool> historyHeightPasses(double height) async {
      setLogicalSize(tester, Size(320, height));
      final sample = await _audit(tester, '细化已有会话高度 $height dp', collectErrors: false);
      return sample.issues.isEmpty;
    }

    final historyCritical = await refineBoundary(
      good: historyLowPass,
      bad: historyHighFail,
      passes: historyHeightPasses,
      label: '已有会话临界高度',
      tolerance: 0.5,
    );
    debugPrint('高度粗扫：已有会话最小可用高度 ≈ ${historyCritical.toStringAsFixed(2)} dp');
    expect(await historyHeightPasses(historyCritical + 0.5), isTrue);
    expect(await historyHeightPasses(historyCritical - 0.5), isFalse);
    expect(historyCritical, greaterThan(emptyCritical), reason: '顶栏出现小吉祥物后最小高度应更高');
  });

  testWidgets('变形：系统字体放大跨断点保留入口并细化历史顶栏临界宽度', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final chat = await mountChat(tester);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    chat.controller.messages.addAll([
      HermesChatMessage(id: 1, role: HermesChatRole.user, text: '历史问题'),
      HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '历史回答'),
    ]);
    chat.controller.emit();

    final minima = <double, double>{};
    for (final scale in const [1.0, 1.3, 1.6, 2.0]) {
      tester.platformDispatcher.textScaleFactorTestValue = scale;
      setLogicalSize(tester, const Size(480, 640));
      final wideSample = await _audit(tester, '字体 $scale x 宽屏基准');
      expect(wideSample.issues, isEmpty, reason: '字体 $scale x 宽屏不应丢失操作能力');
      final common = wideSample.actions.difference({'Hermes 已连接', chat.controller.currentModelLabel});

      for (final width in const [320.0, 430.0, 480.0]) {
        setLogicalSize(tester, Size(width, 640));
        final sample = await _audit(tester, '字体 $scale x 宽度 $width dp');
        expect(sample.issues, isEmpty, reason: '字体 $scale x、宽度 $width dp 不应丢失操作能力');
        expect(
          sample.actions,
          unorderedEquals(width >= 430 ? wideSample.actions : common),
          reason: '字体 $scale x、宽度 $width dp 入口集合变化',
        );
      }

      Future<bool> passes(double width) async {
        setLogicalSize(tester, Size(width, 640));
        final sample = await _audit(tester, '细化字体 $scale x 宽度 $width dp', collectErrors: false);
        return sample.issues.isEmpty;
      }

      final minWidth = await refineBoundary(
        good: 480,
        bad: 180,
        passes: passes,
        label: '字体 $scale x 已有会话顶栏临界宽度',
      );
      minima[scale] = minWidth;
      debugPrint('字体 $scale x：已有会话顶栏最小可用宽度 ≈ ${minWidth.toStringAsFixed(2)} dp');
      expect(minWidth, lessThan(320), reason: '320dp 常见窄屏在字体 $scale x 下仍应保留顶栏操作');
      expect(await passes(minWidth + 0.5), isTrue);
      expect(await passes(minWidth - 0.5), isFalse);
    }
    expect(minima[1.3]!, greaterThan(minima[1.0]!));
    expect(minima[1.6]!, greaterThan(minima[1.3]!));
    expect(minima[2.0]!, greaterThan(minima[1.6]!));
  });

  testWidgets('变形：1.6x 字体加键盘、3 行草稿经过菜单往返后仍原样发送', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final chat = await mountChat(tester);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 1.6;
    setLogicalSize(tester, const Size(320, 568));
    await settleAndCollectErrors(tester);

    final field = find.byType(TextField);
    const draft = '第一行\n第二行\n第三行';
    await tester.tap(field);
    await tester.pump();
    await tester.enterText(field, draft);
    final initialErrors = await settleAndCollectErrors(tester);
    expect(initialErrors, isEmpty, reason: '1.6x 字体输入 3 行草稿不应溢出');
    expect(tester.widget<TextField>(field).controller!.text, draft);
    expect(tester.getRect(field).height, greaterThan(50), reason: '3 行草稿应展开多行输入框');

    final opened = await _audit(tester, '1.6x 字体 3 行草稿');
    expect(opened.issues, isEmpty, reason: '1.6x 字体 3 行草稿应保留全部操作');
    final before = opened.actions;

    setKeyboardInset(tester, 260);
    final keyboard = await _audit(tester, '1.6x 字体 3 行草稿 + 260dp 键盘');
    expect(keyboard.issues, isEmpty, reason: '320x568 剩 308dp 可用高度时应保留全部操作');
    expect(keyboard.actions, unorderedEquals(before), reason: '键盘打开后入口集合变化');
    expect(tester.widget<TextField>(field).controller!.text, draft);

    tester.view.resetViewInsets();
    await settleAndCollectErrors(tester);

    await tester.tap(find.byTooltip('更多'));
    await settleAndCollectErrors(tester);
    expect(find.text('智能画布').hitTestable(), findsOneWidget);
    await tester.binding.handlePopRoute();
    final afterMenu = await _audit(tester, '1.6x 字体 3 行草稿菜单往返后');
    expect(afterMenu.issues, isEmpty);
    expect(afterMenu.actions, unorderedEquals(before));
    expect(tester.widget<TextField>(field).controller!.text, draft);

    await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
    await settleAndCollectErrors(tester);
    final submits = chat.runtime.requests.where((r) => r.method == 'prompt.submit');
    expect(submits.map((r) => r.params['text']), [draft]);
  });

  testWidgets('变形：2x 字体加 260dp 键盘时 3 行草稿仍应保留全部操作入口', (tester) async {
    SharedPreferences.setMockInitialValues({});
    await mountChat(tester);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.platformDispatcher.textScaleFactorTestValue = 2.0;
    setLogicalSize(tester, const Size(320, 568));
    await settleAndCollectErrors(tester);

    final field = find.byType(TextField);
    const draft = '第一行\n第二行\n第三行';
    await tester.tap(field);
    await tester.pump();
    await tester.enterText(field, draft);
    await settleAndCollectErrors(tester);
    expect(tester.widget<TextField>(field).controller!.text, draft);

    setKeyboardInset(tester, 260);
    final keyboard = await _audit(tester, '2x 字体 3 行草稿 + 260dp 键盘');
    expect(
      keyboard.issues,
      isEmpty,
      reason: '实测发现：320x568 仅剩 308dp 可用高度时，2x 字体 3 行草稿顶栏仍可见，但输入条被推到 320/330dp，键盘遮住操作区',
    );
  });

  testWidgets('变形：5 行草稿在键盘与字体缩放下细化最小可用高度临界值', (tester) async {
    SharedPreferences.setMockInitialValues({});
    await mountChat(tester);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    setLogicalSize(tester, const Size(320, 568));
    const draft = '第一行\n第二行\n第三行\n第四行\n第五行';
    const scales = [1.0, 1.3, 1.6, 2.0];
    final minima = <double, double>{};

    for (final scale in scales) {
      tester.platformDispatcher.textScaleFactorTestValue = scale;
      tester.view.resetViewInsets();
      await settleAndCollectErrors(tester);
      final field = find.byType(TextField);
      await tester.tap(field);
      await tester.pump();
      await tester.enterText(field, draft);
      await settleAndCollectErrors(tester);
      expect(tester.widget<TextField>(field).controller!.text, draft);
      expect(tester.getRect(field).height, greaterThan(80), reason: '5 行草稿应展开为多行输入框');

      Future<bool> passes(double availableHeight) async {
        final keyboard = (568 - availableHeight).clamp(0.0, 568.0).toDouble();
        setKeyboardInset(tester, keyboard);
        final step = '字体 $scale x、可用高度 ${availableHeight.toStringAsFixed(1)} dp';
        final issues = <String>[
          ...await settleAndCollectErrors(tester),
          ...composerShellIssues(tester, step),
        ];
        if (tester.widget<TextField>(find.byType(TextField)).controller!.text != draft) {
          issues.add('$step：草稿被修改或清空');
        }
        try {
          _actions(tester, step);
        } on TestFailure catch (error) {
          issues.add(error.toString());
        }
        return issues.isEmpty;
      }

      // 同一宽度下不铺满键盘笛卡尔积：先用固定上下界粗夹，再在异常边界二分。
      final minHeight = await refineBoundary(
        good: 560,
        bad: 120,
        passes: passes,
        label: '字体 $scale x 5 行草稿最小可用高度',
        tolerance: 0.5,
      );
      minima[scale] = minHeight;
      if (scale >= 1.6) {
        expect(
          await passes(308),
          isTrue,
          reason: '字体 $scale x 5 行草稿在 320x568 加 260dp 键盘时应保持输入与操作可达',
        );
      }
      debugPrint(
        '字体 $scale x + 5 行草稿：最小可用高度 ≈ ${minHeight.toStringAsFixed(2)} dp'
        '（320x568 加 260dp 键盘仅剩 308dp）',
      );
      expect(await passes(minHeight + 1), isTrue, reason: '临界值上方 1dp 应恢复可操作');
      expect(await passes(minHeight - 1), isFalse, reason: '临界值下方 1dp 应出现遮挡或溢出');
    }

    expect(minima[1.3]!, greaterThan(minima[1.0]!));
    expect(minima[1.6]!, greaterThan(minima[1.3]!));
    expect(minima[2.0]!, greaterThan(minima[1.6]!));
    expect(minima[1.0]!, lessThan(308));
    expect(minima[1.3]!, lessThan(308));
    // 紧凑布局会在窄高可用空间内压缩输入条间距与行高，
    // 320x568 加 260dp 键盘仅剩 308dp 时各字体档位仍能保留全部入口。
    expect(
      minima[1.6]!,
      lessThan(308),
      reason: '320x568 加 260dp 键盘仅剩 308dp 时 1.6x 字体 5 行草稿应可操作',
    );
    expect(
      minima[2.0]!,
      lessThan(308),
      reason: '320x568 加 260dp 键盘仅剩 308dp 时 2x 字体 5 行草稿应可操作',
    );
  });
}
