import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/permissions/permission_onboarding_page.dart';

void main() {
  testWidgets('permission onboarding explains setup and can be skipped', (tester) async {
    var finished = false;
    await tester.pumpWidget(MaterialApp(home: PermissionOnboardingPage(onFinished: () => finished = true)));
    await tester.pump();

    expect(find.text('欢迎来到 Hermes'), findsOneWidget);
    expect(find.byKey(const ValueKey('permission_start')), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('permission_start')));
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('让 Hermes 更好地工作'), findsOneWidget);
    expect(find.text('手机操控'), findsOneWidget);
    expect(find.text('麦克风'), findsOneWidget);
    expect(find.text('跳过，先进入 Hermes'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('permission_skip')));
    expect(finished, isTrue);
  });
}
