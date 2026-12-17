// R-01 首页的组件测试：标题与输入条存在、控制条切换表情、发送普通任务会交给对话回调。

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/pet/pet_home_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrap(Widget child) {
  return MaterialApp(
    theme: buildLightTheme(accent: AppAccent.rhine),
    darkTheme: buildDarkTheme(accent: AppAccent.rhine),
    home: Scaffold(backgroundColor: Colors.transparent, body: child),
  );
}

/// 逐帧推进：Ticker 每帧只吃一个 dt，单次大 pump 不会让宠物物理走满时间。
Future<void> _pumpFor(WidgetTester tester, double seconds) async {
  final frames = (seconds * 60).round();
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 16));
  }
}

void main() {
  testWidgets('pet home renders headline, composer and console', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final accents = <String>[];
    final prompts = <String?>[];
    await tester.pumpWidget(
      _wrap(
        PetHomePage(
          accentId: 'rhine',
          onAccentSelected: accents.add,
          onOpenChat: prompts.add,
        ),
      ),
    );
    await _pumpFor(tester, 0.3);

    expect(find.text('R-01'), findsOneWidget);
    expect(find.text('今天想一起研究什么？'), findsOneWidget);
    expect(find.text('SPECIMEN CONTROL'), findsOneWidget);
    expect(find.text('和 R-01 说点什么……'), findsOneWidget);
    expect(find.text('SPECIMEN R-01  ·  ∞ / LAB'), findsOneWidget);

    // 点选表情芯片 → 状态读数更新。
    await tester.ensureVisible(find.text('困倦'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('困倦'));
    await _pumpFor(tester, 0.5);
    expect(find.textContaining('STATE: SLEEPY'), findsOneWidget);

    // 点「戳一下」→ 被戳状态出现，气泡文案随后消失。
    await tester.ensureVisible(find.text('戳一下'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('戳一下'));
    await _pumpFor(tester, 0.3);
    expect(find.textContaining('STATE: POKED'), findsOneWidget);
    await _pumpFor(tester, 5.0);
    expect(find.textContaining('STATE: SLEEPY'), findsOneWidget); // 回到戳之前选的基础表情

    // 输入普通任务 → 通过 onOpenChat 交给对话页。
    await tester.enterText(find.byType(TextField).first, '查看当前工作区');
    await tester.testTextInput.receiveAction(TextInputAction.send);
    await _pumpFor(tester, 0.3);
    expect(prompts, ['查看当前工作区']);
    expect(accents, isEmpty);
  });

  testWidgets('local intents act on the pet without leaving the page', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    final accents = <String>[];
    final prompts = <String?>[];
    await tester.pumpWidget(
      _wrap(
        PetHomePage(
          accentId: 'rhine',
          onAccentSelected: accents.add,
          onOpenChat: prompts.add,
        ),
      ),
    );
    await _pumpFor(tester, 0.2);

    final field = find.byType(TextField).first;
    await tester.enterText(field, '换个配色');
    await tester.testTextInput.receiveAction(TextInputAction.send);
    await _pumpFor(tester, 0.3);
    expect(accents, ['daiqing'], reason: '未指定颜色时切到预设表里的下一个（rhine 之后是 daiqing）');
    expect(prompts, isEmpty);

    await tester.enterText(field, '展示一下你的眼睛');
    await tester.testTextInput.receiveAction(TextInputAction.send);
    await _pumpFor(tester, 0.7);
    expect(prompts, isEmpty);
    expect(find.textContaining('EYES: SHOW'), findsOneWidget);

    await _pumpFor(tester, 9.0);
    expect(find.byType(PetHomePage), findsOneWidget);
  });
}
