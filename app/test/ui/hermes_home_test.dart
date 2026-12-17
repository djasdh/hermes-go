// Hermes 首页：进入 App 直接是简洁的对话页 —— 空态只有 R-01 宠物、一句标题与输入条。

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_view.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/hermes/hermes_theme.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrap(Widget child) {
  return ProviderScope(
    child: MaterialApp(
      theme: buildLightTheme(accent: AppAccent.rhine),
      home: Scaffold(backgroundColor: Colors.transparent, body: child),
    ),
  );
}

Future<void> _pumpFor(WidgetTester tester, double seconds) async {
  final frames = (seconds * 60).round();
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 16));
  }
}

void main() {
  testWidgets('home opens directly on the chat page with the R-01 pet and no clutter', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    await tester.pumpWidget(_wrap(const HermesHomePage()));
    await _pumpFor(tester, 0.3);

    expect(find.byType(PetView), findsOneWidget);
    expect(find.text('Hermes'), findsOneWidget);
    expect(find.text('Live'), findsOneWidget);
    expect(find.text('今天想一起研究什么？'), findsOneWidget);
    expect(find.text('和 Hermes 说点什么……'), findsOneWidget);

    // 旧宠物首页的 HUD 小字、控制台、建议 chips 与底部 Dock 都不应再出现。
    expect(find.text('SPECIMEN CONTROL'), findsNothing);
    expect(find.textContaining('SPECIMEN R-01'), findsNothing);
    expect(find.textContaining('STATE:'), findsNothing);
    expect(find.text('展示一下你的眼睛'), findsNothing);
    expect(find.text('对话'), findsNothing);
    expect(find.text('手机'), findsNothing);

    // 顶栏独立 Live 按钮 → 打开莱茵风格占位页，不发起任何会话。
    await tester.tap(find.text('Live'));
    await _pumpFor(tester, 0.8);
    expect(find.text('Live 语音'), findsOneWidget);
    expect(find.text('入口已就绪，语音会话尚未接入。'), findsOneWidget);

    await tester.tap(find.byTooltip('返回'));
    await _pumpFor(tester, 0.8);
    expect(find.byType(PetView), findsOneWidget);
    expect(find.text('今天想一起研究什么？'), findsOneWidget);
  });

  test('timestamp and turn timer formatting', () {
    final time = DateTime(2026, 12, 17, 20, 48);
    expect(formatHermesTimestamp(time, const Locale('zh')), '12月17日 20:48');
    expect(formatHermesTimestamp(time, const Locale('en')), 'Dec 17, 20:48');
    expect(formatTurnElapsed(const Duration(seconds: 4)), '0:04');
    expect(formatTurnElapsed(const Duration(seconds: 65)), '1:05');
  });
}
