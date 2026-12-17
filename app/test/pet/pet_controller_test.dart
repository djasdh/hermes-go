// R-01 宠物控制器：状态机、眼睛演出、指针跟随、拖拽弹簧与粒子的单元测试。

import 'dart:ui' show Offset, Size;

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_controller.dart';
import 'package:hermes_go/pet/pet_theme.dart';

void advance(PetController c, double seconds) {
  final steps = (seconds * 60).round();
  for (var i = 0; i < steps; i++) {
    c.tick(1 / 60);
  }
}

void main() {
  test('starts idle, tracks look, and wanders without a pointer', () {
    final c = PetController();
    addTearDown(c.dispose);
    expect(c.mood, PetMood.idle);
    expect(c.moodNotifier.value, PetMood.idle);
    expect(c.readout.value.state, 'STATE: IDLE');

    // 指针在宠物右上方：lookX / lookY 会向正向靠近，near 升高。
    const size = Size(360, 320);
    c.hover(const Offset(300, 90), size);
    for (var i = 0; i < 40; i++) {
      c.tick(1 / 60);
    }
    expect(c.lookX, greaterThan(0.5));
    expect(c.lookY, lessThan(-0.3));
    expect(c.near, greaterThan(0.2));
    expect(c.readout.value.eyes, 'EYES: TRACKING');

    // 指针离开后自己东张西望，读数变回 WANDERING。
    c.pointerExit();
    for (var i = 0; i < 20; i++) {
      c.tick(1 / 60);
    }
    expect(c.readout.value.eyes, 'EYES: WANDERING');
  });

  test('base mood, transient flashes and ambient mood layer correctly', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.setBaseMood(PetMood.curious);
    expect(c.mood, PetMood.curious);

    c.flashMood(PetMood.poked, 0.25);
    expect(c.mood, PetMood.poked);
    for (var i = 0; i < 20; i++) {
      c.tick(1 / 60); // 0.33s > 0.25s
    }
    expect(c.mood, PetMood.curious, reason: '短暂态度结束后回到基础表情');

    // 对话忙碌 → thinking 覆盖基础表情；结束后恢复。
    c.setAmbient(PetMood.thinking);
    expect(c.mood, PetMood.thinking);
    c.setAmbient(null);
    expect(c.mood, PetMood.curious);

    // 用户主动选择表情会清掉环境态。
    c.setAmbient(PetMood.thinking);
    c.setBaseMood(PetMood.idle);
    expect(c.mood, PetMood.idle);
  });

  test('eye show turns both eyes into + and −, then restores capsules', () {
    final c = PetController();
    addTearDown(c.dispose);
    expect(c.shapeLeft, PetEyeShape.capsule);

    c.startEyeShow(kInfinityEyeSteps);
    advance(c, 0.5); // 第一步 320ms 之后、第二步中段
    expect(c.shapeLeft, PetEyeShape.plus);
    expect(c.shapeRight, PetEyeShape.minus);

    advance(c, 0.9); // 共 1.4s < 1.57s，仍在 +/− 段内
    expect(c.shapeLeft, PetEyeShape.plus);

    advance(c, 1.2); // 共 2.6s > 2.27s，演出结束
    expect(c.eyeShowStep, isNull);
    expect(c.shapeLeft, PetEyeShape.capsule);
    expect(c.shapeRight, PetEyeShape.capsule);
  });

  test('drag moves the jelly toward the finger, release springs it home', () {
    final c = PetController();
    addTearDown(c.dispose);
    const size = Size(360, 320);
    final start = const Offset(180, 160);
    c.dragging = true;
    c.beginDrag(start, size);
    c.dragTo(const Offset(320, 100), size);
    expect(c.target.dx, greaterThan(60));
    expect(c.target.dy, lessThan(-20));
    for (var i = 0; i < 90; i++) {
      c.tick(1 / 60);
    }
    expect(c.pose.dx, greaterThan(50));
    expect(c.pose.dy, lessThan(-15));
    expect(c.readout.value.eyes, 'EYES: CARRIED');

    c.endDrag();
    expect(c.dragging, isFalse);
    expect(c.target, Offset.zero);
    for (var i = 0; i < 260; i++) {
      c.tick(1 / 60);
    }
    expect(c.pose.distance, lessThan(2.0), reason: '松手后回到中心附近');
  });

  test('genuine glances keep wandering and physics stay finite', () {
    final c = PetController();
    addTearDown(c.dispose);
    for (var i = 0; i < 600; i++) {
      c.tick(1 / 30);
    }
    expect(c.lookX.isFinite, isTrue);
    expect(c.lookY.isFinite, isTrue);
    expect(c.pose.distance, lessThan(1.0));
    expect(c.lookX.abs(), lessThanOrEqualTo(1.0001));
    expect(c.lookY.abs(), lessThanOrEqualTo(1.0001));
  });

  test('blink closes the capsule eyes occasionally', () {
    final c = PetController();
    addTearDown(c.dispose);
    var minBlink = 1.0;
    for (var i = 0; i < 60 * 9; i++) {
      c.tick(1 / 60);
      if (c.blinkFactor < minBlink) minBlink = c.blinkFactor;
    }
    expect(minBlink, lessThan(0.3));
  });

  test('petting bursts +/− particles that fade out; reduced motion spawns none', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.petMe();
    expect(c.mood, PetMood.happy);
    expect(c.particles, isNotEmpty);
    expect(c.particles.any((p) => p.text == '+' || p.text == '−'), isTrue);
    advance(c, 4.0);
    expect(c.particles, isEmpty);

    final calm = PetController(reducedMotion: true);
    addTearDown(calm.dispose);
    calm.petMe();
    expect(calm.particles, isEmpty);
  });

  test('poked mood shows chevron eyes until the flash expires', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.poke();
    expect(c.mood, PetMood.poked);
    expect(c.shapeLeft, PetEyeShape.chevron);
    expect(c.shapeRight, PetEyeShape.chevron);
    for (var i = 0; i < 80; i++) {
      c.tick(1 / 60); // 1.33s > 1.15s
    }
    expect(c.mood, PetMood.idle);
    expect(c.shapeLeft, PetEyeShape.capsule);
  });
}
