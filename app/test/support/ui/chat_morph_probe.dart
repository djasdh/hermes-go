import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/theme/glass.dart';

/// 模拟键盘：Flutter 的 [TestFlutterView.viewInsets] 使用物理像素，这里统一用
/// 逻辑像素传入，避免调用方重复乘 devicePixelRatio。
void setKeyboardInset(WidgetTester tester, double logicalBottom) {
  tester.view.viewInsets = FakeViewPadding(bottom: logicalBottom * tester.view.devicePixelRatio);
}

/// 以逻辑像素设置测试窗口尺寸。
void setLogicalSize(WidgetTester tester, Size logicalSize) {
  tester.view.physicalSize = logicalSize * tester.view.devicePixelRatio;
}

/// 排空测试绑定当前帧捕获的异常，返回简短首行。
List<String> drainFlutterExceptions(WidgetTester tester) {
  final errors = <String>[];
  while (true) {
    final error = tester.takeException();
    if (error == null) break;
    errors.add(error.toString().split('\n').first);
  }
  return errors;
}

/// 推进布局帧并收集每个 pump 产生的异常。与现有 `_advance` 保持相同的动画
/// 推进节奏，但显式排空异常，避免连续扫描时异常残留污染后续断言。
Future<List<String>> settleAndCollectErrors(
  WidgetTester tester, {
  Duration settle = const Duration(milliseconds: 500),
}) async {
  final errors = <String>[];
  await tester.pump();
  errors.addAll(drainFlutterExceptions(tester));
  await tester.pump(settle);
  errors.addAll(drainFlutterExceptions(tester));
  await tester.pump();
  errors.addAll(drainFlutterExceptions(tester));
  return errors;
}

/// 输入框所在输入条的玻璃外壳必须完整落在键盘上方的可见区域内；只检查
/// 按钮本身可能漏掉外壳底部被键盘/屏幕裁掉的情况。
List<String> composerShellIssues(WidgetTester tester, String step) {
  final view = tester.view;
  final size = view.physicalSize / view.devicePixelRatio;
  final keyboard = view.viewInsets.bottom / view.devicePixelRatio;
  final visible = Rect.fromLTWH(0, 0, size.width, size.height - keyboard);
  final field = find.byType(TextField);
  if (field.evaluate().isEmpty) return ['$step：输入框缺失'];
  final shells = find.ancestor(of: field, matching: find.byType(GlassSurface));
  if (shells.evaluate().isEmpty) return ['$step：输入框不在 GlassSurface 内'];
  final issues = <String>[];
  final rect = tester.getRect(shells.first);
  if (rect.isEmpty || visible.intersect(rect) != rect) {
    issues.add('$step：输入条外壳超出可用区域 $rect，可用区域 $visible');
  }
  final containers = find.ancestor(of: shells.first, matching: find.byType(Padding));
  if (containers.evaluate().isNotEmpty) {
    final outer = tester.getRect(containers.first);
    if (outer.isEmpty || visible.intersect(outer) != outer) {
      issues.add('$step：输入条外边距超出可用区域 $outer，可用区域 $visible');
    }
  }
  return issues;
}

/// 在单调的“失败→通过”或“通过→失败”区间内用二分法细化临界值。
/// [good] 必须通过，[bad] 必须失败；返回最接近失败一侧的通过值。
Future<double> refineBoundary({
  required double good,
  required double bad,
  required Future<bool> Function(double) passes,
  required String label,
  double tolerance = 0.25,
}) async {
  if (!await passes(good)) {
    throw StateError('$label：预期通过端 $good 实际未通过');
  }
  if (await passes(bad)) {
    throw StateError('$label：预期失败端 $bad 实际通过');
  }
  var passing = good;
  var failing = bad;
  while ((passing - failing).abs() > tolerance) {
    final mid = (passing + failing) / 2;
    if (await passes(mid)) {
      passing = mid;
    } else {
      failing = mid;
    }
  }
  return passing;
}
