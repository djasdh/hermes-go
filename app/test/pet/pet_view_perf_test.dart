// PetView：待机 20fps、手势 / 动作 60fps、不可见停止、减少动画、点击与拖拽。

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_controller.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/pet/pet_view.dart';

import '../support/haptics.dart';

class _CountingPetController extends PetController {
  int ticks = 0;

  @override
  void tick(double dt) {
    ticks++;
    super.tick(dt);
  }
}

Widget _host(PetController controller, {bool reduced = false, bool tickerEnabled = true, String? semanticLabel}) {
  return MaterialApp(
    home: MediaQuery(
      data: MediaQueryData(disableAnimations: reduced),
      child: TickerMode(
        enabled: tickerEnabled,
        child: Scaffold(
          body: Center(
            child: SizedBox.square(
              dimension: 180,
              child: semanticLabel == null
                  ? PetView(controller: controller)
                  : PetView(controller: controller, semanticLabel: semanticLabel),
            ),
          ),
        ),
      ),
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
  testWidgets('idle pet uses 20fps cadence and interaction resumes full frame rate', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);
    await tester.pumpWidget(_host(pet));
    await tester.pump();
    for (var i = 0; i < 60; i++) {
      await tester.pump(const Duration(milliseconds: 16));
    }
    // 约 1 秒待机：20fps（约 19~20 次）而不是 60/120fps。
    expect(pet.ticks, inInclusiveRange(13, 24));

    final before = pet.ticks;
    final gesture = await tester.startGesture(tester.getCenter(find.byType(PetView)));
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 16));
    }
    expect(pet.ticks - before, greaterThanOrEqualTo(6));
    await gesture.up();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
  });

  testWidgets('active mood switches to full rate', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);
    await tester.pumpWidget(_host(pet));
    await tester.pump();
    pet.setAmbient(PetMood.thinking);
    await tester.pump(const Duration(milliseconds: 60));
    final before = pet.ticks;
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 16));
    }
    expect(pet.ticks - before, greaterThanOrEqualTo(6));
  });

  testWidgets('TickerMode disabled stops all ticking', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);
    await tester.pumpWidget(_host(pet, tickerEnabled: false));
    await tester.pump();
    pet.setAmbient(PetMood.thinking);
    await _pumpFor(tester, 0.6);
    expect(pet.ticks, 0);

    final idlePet = _CountingPetController();
    addTearDown(idlePet.dispose);
    await tester.pumpWidget(_host(idlePet, tickerEnabled: false));
    await tester.pump();
    await _pumpFor(tester, 0.6);
    expect(idlePet.ticks, 0);
  });

  testWidgets('app lifecycle paused stops animation and resumed restarts it', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);
    await tester.pumpWidget(_host(pet));
    await tester.pump();
    await _pumpFor(tester, 0.3);
    expect(pet.ticks, greaterThan(0));

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();
    final pausedAt = pet.ticks;
    await _pumpFor(tester, 0.6);
    expect(pet.ticks, pausedAt);

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    await _pumpFor(tester, 0.3);
    expect(pet.ticks, greaterThan(pausedAt));
  });

  testWidgets('reduced motion keeps idle static and marks controller', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);
    await tester.pumpWidget(_host(pet, reduced: true));
    await tester.pump();
    expect(pet.reducedMotion, isTrue);
    final before = pet.ticks;
    await _pumpFor(tester, 1.0);
    expect(pet.ticks, before);
    pet.setAmbient(PetMood.speaking);
    await _pumpFor(tester, 0.5);
    expect(pet.ticks, before, reason: '系统减少动画时无需持续重绘说话帧');
    pet.flashMood(PetMood.alert, 0.2);
    await _pumpFor(tester, 0.4);
    expect(pet.mood, PetMood.speaking, reason: '临时表情到期后仍应回到说话状态');
  });

  testWidgets('single tap pokes, double tap celebrates, haptics fire', (tester) async {
    final pet = PetController();
    addTearDown(pet.dispose);
    final haptics = recordHaptics(tester);
    await tester.pumpWidget(_host(pet));
    await tester.pump();

    // 单击：等待 220ms 判定窗口后触发被戳。
    await tester.tap(find.byType(PetView));
    await tester.pump();
    expect(pet.mood, PetMood.idle);
    await tester.pump(const Duration(milliseconds: 230));
    expect(pet.mood, PetMood.poked);
    expect(haptics, isNotEmpty);
    await _pumpFor(tester, 1.5);
    expect(pet.mood, PetMood.idle);

    // 双击：第二下立即触发庆祝，不会先被戳。
    haptics.clear();
    await tester.tap(find.byType(PetView));
    await tester.tap(find.byType(PetView));
    await tester.pump();
    expect(pet.mood, PetMood.happy);
    expect(haptics, isNotEmpty);
    await _pumpFor(tester, 2.0);
    expect(pet.mood, PetMood.idle);
  });

  testWidgets('drag stretches and follows, release springs back home', (tester) async {
    final pet = PetController();
    addTearDown(pet.dispose);
    final haptics = recordHaptics(tester);
    await tester.pumpWidget(_host(pet));
    await tester.pump();

    final center = tester.getCenter(find.byType(PetView));
    final gesture = await tester.startGesture(center);
    await tester.pump();
    await gesture.moveBy(const Offset(40, 0));
    await _pumpFor(tester, 0.3);
    expect(pet.dragging, isTrue);
    expect(pet.dragOffset.dx, greaterThan(15));
    expect(pet.dragStretch, greaterThan(0.3));
    expect(haptics, isNotEmpty);

    await gesture.up();
    await tester.pump();
    expect(pet.dragging, isFalse);
    await _pumpFor(tester, 2.0);
    expect(pet.dragActive, isFalse);
    expect(pet.dragOffset.distance, lessThan(0.2));
  });

  testWidgets('semantic label is exposed', (tester) async {
    final pet = PetController();
    addTearDown(pet.dispose);
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(_host(pet, semanticLabel: 'Hermes Live 智能体'));
    await tester.pump();
    expect(find.bySemanticsLabel('Hermes Live 智能体'), findsOneWidget);
    handle.dispose();
  });
}
