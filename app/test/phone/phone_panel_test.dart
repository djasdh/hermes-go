import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/phone/phone_panel.dart';

import '../support/semantics_tap_check.dart';
import 'support.dart';

void main() {
  Future<void> show(WidgetTester tester) async {
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: PhonePanel())));
    await tester.pumpAndSettle();
  }

  testWidgets('开启需要主动确认，取消时不写入原生设置', (tester) async {
    final native = FakePhoneNative(status: phoneStatus(enabled: false))..install();
    await show(tester);
    expectAllButtonsTappable();
    await tester.tap(find.text('手机操控'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(native.callsOf('setEnabled'), isEmpty);
    await tester.tap(find.text('手机操控'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('开启'));
    await tester.pumpAndSettle();
    expect(native.callsOf('setEnabled').single.arguments, {'enabled': true});
  });

  testWidgets('旧快照不能覆盖新任务，停止仅针对展示的任务 ID', (tester) async {
    final native = FakePhoneNative(status: {...phoneStatus(), 'statusRevision': 1})..install();
    await show(tester);
    final pending = Completer<Map<String, Object?>>();
    native.onStatus = () => pending.future;
    await tester.tap(find.text('刷新状态'));
    await tester.pump();
    native.push({...phoneStatus(taskId: 48, taskActive: true), 'statusRevision': 3});
    await tester.pumpAndSettle();
    pending.complete({...phoneStatus(taskId: 17, taskActive: true), 'statusRevision': 2});
    await tester.pumpAndSettle();
    expect(find.text('任务 48'), findsOneWidget);
    await tester.tap(find.text('停止任务'));
    await tester.pumpAndSettle();
    expect(native.callsOf('stopTask').single.arguments, {'taskId': 48});
  });

  testWidgets('OCR 只写单字段，界面以原生回读结果为准', (tester) async {
    final native = FakePhoneNative(policies: {'localOcrEnabled': true})..install();
    await show(tester);
    native.onSetPolicies = (_) async => true;
    await tester.tap(find.text('本地文字识别'));
    await tester.pumpAndSettle();
    expect(native.callsOf('setPolicies').single.arguments, {'localOcrEnabled': false});
    expect(tester.widget<SwitchListTile>(find.widgetWithText(SwitchListTile, '本地文字识别')).value, isTrue);
  });
}
