import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';

// 吉祥物与玻璃动画持续运行，不能使用 pumpAndSettle；只推进布局、路由和弹层动画。
Future<void> _advance(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  await tester.pump();
}

/// 从根渲染层抓取当前屏幕的 1x 逻辑像素。
///
/// 与 [RenderRepaintBoundary.toImage] 同源，直接取 [RenderView] 的最终合成层，
/// 因此能同时覆盖页面、遮罩和底部弹层，而无需把整页 golden 固化到磁盘。
Future<_Frame> _capture(WidgetTester tester) async {
  final renderView = tester.binding.renderViews.firstWhere((view) => view.flutterView == tester.view);
  final layer = renderView.debugLayer! as OffsetLayer;
  final ratio = 1 / tester.view.devicePixelRatio;
  final result = await tester.runAsync(() async {
    final image = await layer.toImage(renderView.paintBounds, pixelRatio: ratio);
    final data = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
    final width = image.width;
    final height = image.height;
    image.dispose();
    final bytes = data!.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
    return (width, height, bytes);
  });
  return _Frame(result!.$1, result.$2, result.$3);
}

class _Frame {
  _Frame(this.width, this.height, this.rgba);

  final int width;
  final int height;
  final Uint8List rgba;

  int _index(int x, int y) => (y * width + x) * 4;

  int red(int x, int y) => rgba[_index(x, y)];

  int green(int x, int y) => rgba[_index(x, y) + 1];

  int blue(int x, int y) => rgba[_index(x, y) + 2];

  int alpha(int x, int y) => rgba[_index(x, y) + 3];

  bool sameDimensions(_Frame other) => width == other.width && height == other.height;
}

class _PixelBox {
  _PixelBox(this.left, this.top, this.right, this.bottom);

  final int left;
  final int top;
  final int right;
  final int bottom;

  int get width => right - left;

  int get height => bottom - top;

  int get area => width * height;
}

_PixelBox _boxFor(_Frame frame, Rect logicalRect, {double scaleX = 1, double scaleY = 1, double inset = 0}) {
  final rect = logicalRect.deflate(inset);
  final left = (rect.left * scaleX).ceil().clamp(0, frame.width);
  final top = (rect.top * scaleY).ceil().clamp(0, frame.height);
  final right = (rect.right * scaleX).floor().clamp(0, frame.width);
  final bottom = (rect.bottom * scaleY).floor().clamp(0, frame.height);
  return _PixelBox(left, top, right, bottom);
}

/// 统计区域内相邻像素的明显色差，用来确认控件内部真的有可见墨迹。
///
/// 玻璃边框和背景渐变都是低频变化，被排除在 inset 之外；图标、文字和开关
/// 滑块会产生高频边缘。透明或未绘制的可命中控件只会留下平滑背景。
int _edgePixels(_Frame frame, Rect logicalRect, {double scaleX = 1, double scaleY = 1, int threshold = 24}) {
  final box = _boxFor(frame, logicalRect, scaleX: scaleX, scaleY: scaleY, inset: 0);
  final margin = (logicalRect.shortestSide * 0.12).clamp(1.0, 5.0);
  final inner = _boxFor(frame, logicalRect, scaleX: scaleX, scaleY: scaleY, inset: margin);
  if (inner.width < 2 || inner.height < 2) return 0;
  var edges = 0;
  for (var y = inner.top; y < inner.bottom - 1; y++) {
    for (var x = inner.left; x < inner.right - 1; x++) {
      if (x < box.left || x >= box.right || y < box.top || y >= box.bottom) continue;
      final dr = (frame.red(x, y) - frame.red(x + 1, y)).abs() + (frame.red(x, y) - frame.red(x, y + 1)).abs();
      final dg = (frame.green(x, y) - frame.green(x + 1, y)).abs() + (frame.green(x, y) - frame.green(x, y + 1)).abs();
      final db = (frame.blue(x, y) - frame.blue(x + 1, y)).abs() + (frame.blue(x, y) - frame.blue(x, y + 1)).abs();
      if (dr + dg + db >= threshold) edges++;
    }
  }
  return edges;
}

class _EntrySnapshot {
  _EntrySnapshot(this.name, this.rect);

  final String name;
  final Rect rect;
}

Rect _globalViewRect(WidgetTester tester) => Offset.zero & (tester.view.physicalSize / tester.view.devicePixelRatio);

/// 提取当前页面上所有关键可操作入口：带 Tooltip 的按钮、输入框和发送键。
Map<String, Finder> _pageTargets(WidgetTester tester) {
  final labels = tester
      .widgetList<Tooltip>(find.byType(Tooltip))
      .map((widget) => widget.message)
      .whereType<String>()
      .toSet();
  return {
    for (final label in labels) label: find.byTooltip(label),
    '输入框': find.byType(TextField),
    if (find.byIcon(Icons.arrow_upward_rounded).evaluate().isNotEmpty) '发送': find.byIcon(Icons.arrow_upward_rounded),
  };
}

Map<String, _EntrySnapshot> _probePage(WidgetTester tester, _Frame frame, String step) {
  final viewRect = _globalViewRect(tester);
  final scaleX = frame.width / viewRect.width;
  final scaleY = frame.height / viewRect.height;
  final entries = _pageTargets(tester);
  final result = <String, _EntrySnapshot>{};
  for (final MapEntry(key: name, value: target) in entries.entries) {
    final reason = '$step：$name';
    expect(target, findsOneWidget, reason: reason);
    final rect = tester.getRect(target);
    expect(
      rect.isEmpty || viewRect.intersect(rect) != rect,
      isFalse,
      reason: '$reason 应完整落在可见区域内，实际 $rect / $viewRect',
    );
    expect(target.hitTestable(), findsOneWidget, reason: '$reason 中心无法命中');
    final edges = _edgePixels(frame, rect, scaleX: scaleX, scaleY: scaleY);
    final minimum = (rect.shortestSide * 0.12).clamp(1.0, 5.0);
    final inner = _boxFor(frame, rect, scaleX: scaleX, scaleY: scaleY, inset: minimum);
    final required = (inner.area * 0.004).ceil().clamp(4, 1 << 20);
    expect(edges, greaterThanOrEqualTo(required), reason: '$reason 可命中但最终像素没有足够可见墨迹（边缘像素 $edges < $required，区域 $rect）');
    result[name] = _EntrySnapshot(name, rect);
  }
  return result;
}

void _expectSamePixels(_Frame before, Rect beforeRect, _Frame after, Rect afterRect, String reason) {
  expect(
    before.sameDimensions(after),
    isTrue,
    reason: '$reason 画面尺寸变化：${before.width}×${before.height} → ${after.width}×${after.height}',
  );
  expect(
    (beforeRect.left - afterRect.left).abs() +
        (beforeRect.top - afterRect.top).abs() +
        (beforeRect.right - afterRect.right).abs() +
        (beforeRect.bottom - afterRect.bottom).abs(),
    lessThan(0.01),
    reason: '$reason 往返后控件位置变化：$beforeRect → $afterRect',
  );
  final box = _boxFor(before, beforeRect, inset: 0.5);
  final afterBox = _boxFor(after, afterRect, inset: 0.5);
  expect(box.width, afterBox.width, reason: reason);
  expect(box.height, afterBox.height, reason: reason);
  var meaningfullyDifferent = 0;
  for (var y = 0; y < box.height; y++) {
    for (var x = 0; x < box.width; x++) {
      final ax = box.left + x;
      final ay = box.top + y;
      final bx = afterBox.left + x;
      final by = afterBox.top + y;
      final diff = [
        (before.red(ax, ay) - after.red(bx, by)).abs(),
        (before.green(ax, ay) - after.green(bx, by)).abs(),
        (before.blue(ax, ay) - after.blue(bx, by)).abs(),
        (before.alpha(ax, ay) - after.alpha(bx, by)).abs(),
      ].reduce((a, b) => a > b ? a : b);
      if (diff > 6) meaningfullyDifferent++;
    }
  }
  final allowed = (box.area * 0.005).floor() + 4;
  expect(
    meaningfullyDifferent,
    lessThanOrEqualTo(allowed),
    reason: '$reason 往返后控件像素发生变化（$meaningfullyDifferent / ${box.area} 像素明显不同）',
  );
}

void _expectSheetEntry(WidgetTester tester, _Frame frame, String label, {required String step}) {
  final viewRect = _globalViewRect(tester);
  final target = find.text(label);
  expect(target, findsOneWidget, reason: '$step：应显示「$label」');
  final rect = tester.getRect(target);
  expect(viewRect.intersect(rect), rect, reason: '$step：「$label」不在可见区域内，实际 $rect');
  expect(target.hitTestable(), findsOneWidget, reason: '$step：「$label」无法命中');
  final scaleX = frame.width / viewRect.width;
  final scaleY = frame.height / viewRect.height;
  final edges = _edgePixels(frame, rect, scaleX: scaleX, scaleY: scaleY, threshold: 18);
  expect(edges, greaterThanOrEqualTo(6), reason: '$step：「$label」可命中但文字没有渲染像素');
}

void main() {
  for (final withHistory in [false, true]) {
    testWidgets('变形：${withHistory ? '已有会话' : '空会话'}跨断点缩放往返后关键入口像素和命中一致', (tester) async {
      final chat = await mountChat(tester);
      if (withHistory) {
        chat.controller.messages.addAll([
          HermesChatMessage(id: 1, role: HermesChatRole.user, text: '请检查缩放后的绘制层'),
          HermesChatMessage(id: 2, role: HermesChatRole.assistant, text: '关键入口仍然可见且可命中。'),
        ]);
        chat.controller.emit();
      }
      await _advance(tester);
      final baseline = await _capture(tester);
      final baselineEntries = _probePage(tester, baseline, '基线 390dp');

      for (final width in <double>[480, 430, 360, 320]) {
        tester.view.physicalSize = Size(width, 640) * tester.view.devicePixelRatio;
        await _advance(tester);
        final frame = await _capture(tester);
        final current = _probePage(tester, frame, '宽度 ${width.toInt()}dp');
        expect(current.keys, containsAll(<String>['历史会话', '更多', 'Live 语音', '上传图片', '输入框']));
        if (width >= 430) {
          expect(current.keys, contains('Hermes 已连接'));
          expect(current.keys, contains(chat.controller.currentModelLabel));
        }
      }

      tester.view.physicalSize = const Size(390, 844) * tester.view.devicePixelRatio;
      await _advance(tester);
      final restoredFrame = await _capture(tester);
      final restoredEntries = _probePage(tester, restoredFrame, '缩放往返后');
      expect(restoredEntries.keys, unorderedEquals(baselineEntries.keys));
      for (final entry in baselineEntries.values) {
        final now = restoredEntries[entry.name]!;
        _expectSamePixels(baseline, entry.rect, restoredFrame, now.rect, '缩放往返后：${entry.name}');
      }
    });
  }

  testWidgets('变形：「更多」菜单打开关闭往返后无残留遮罩且关键入口像素一致', (tester) async {
    SharedPreferences.setMockInitialValues({});
    await mountChat(tester);
    await _advance(tester);
    final baseline = await _capture(tester);
    final baselineEntries = _probePage(tester, baseline, '菜单打开前');

    await tester.tap(find.byTooltip('更多'));
    await _advance(tester);
    expect(find.byType(BottomSheet), findsOneWidget);
    final opened = await _capture(tester);
    for (final label in <String>['智能画布', '手机操控', '资源库', '历史会话', '模型']) {
      _expectSheetEntry(tester, opened, label, step: '更多菜单打开时');
    }
    // 文字自身也必须真的有墨迹，而不只是存在于命中树里。
    final headerLabel = find.text('模型');
    final headerRect = tester.getRect(headerLabel);
    final openedInk = _edgePixels(opened, headerRect, threshold: 18);
    expect(openedInk, greaterThan(0), reason: '菜单项文字应有可见像素');

    await tester.binding.handlePopRoute();
    await _advance(tester);
    expect(find.byType(BottomSheet), findsNothing);
    final restoredFrame = await _capture(tester);
    final restoredEntries = _probePage(tester, restoredFrame, '菜单关闭后');
    expect(restoredEntries.keys, unorderedEquals(baselineEntries.keys));
    for (final entry in baselineEntries.values) {
      final now = restoredEntries[entry.name]!;
      _expectSamePixels(baseline, entry.rect, restoredFrame, now.rect, '菜单往返后：${entry.name}');
    }
  });

  testWidgets('变形：历史会话弹层打开关闭往返后聊天页入口像素恢复', (tester) async {
    SharedPreferences.setMockInitialValues({});
    await mountChat(tester);
    await _advance(tester);
    final baseline = await _capture(tester);
    final baselineEntries = _probePage(tester, baseline, '历史弹层打开前');

    await tester.tap(find.byTooltip('历史会话'));
    await _advance(tester);
    expect(find.byType(BottomSheet), findsOneWidget);
    final opened = await _capture(tester);
    _expectSheetEntry(tester, opened, '历史会话', step: '历史弹层打开时');
    _expectSheetEntry(tester, opened, '新建会话', step: '历史弹层打开时');
    _expectSheetEntry(tester, opened, '新会话', step: '历史弹层中的草稿条目');
    expect(find.byTooltip('刷新会话列表').hitTestable(), findsOneWidget);
    final refreshRect = tester.getRect(find.byTooltip('刷新会话列表'));
    expect(_edgePixels(opened, refreshRect, threshold: 18), greaterThanOrEqualTo(4), reason: '刷新按钮应有可见像素');

    await tester.binding.handlePopRoute();
    await _advance(tester);
    expect(find.byType(BottomSheet), findsNothing);
    final restoredFrame = await _capture(tester);
    final restoredEntries = _probePage(tester, restoredFrame, '历史弹层关闭后');
    expect(restoredEntries.keys, unorderedEquals(baselineEntries.keys));
    for (final entry in baselineEntries.values) {
      final now = restoredEntries[entry.name]!;
      _expectSamePixels(baseline, entry.rect, restoredFrame, now.rect, '历史弹层往返后：${entry.name}');
    }
  });
}
