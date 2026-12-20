// 蓝色吉祥物控制器：环境态 / 短暂动作 / 长闲置休眠 / 唤醒 / 跟随 / 拖拽回弹 / 合体。

import 'dart:math' as math;
import 'dart:ui' show Offset, Size;

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_controller.dart';
import 'package:hermes_go/pet/pet_painter.dart';
import 'package:hermes_go/pet/pet_theme.dart';

void advance(PetController c, double seconds, {double dt = 1 / 60}) {
  final steps = (seconds / dt).ceil();
  for (var i = 0; i < steps; i++) {
    c.tick(dt);
  }
}

void main() {
  test('starts idle and advances time safely', () {
    final c = PetController();
    addTearDown(c.dispose);
    expect(c.mood, PetMood.idle);
    expect(c.ambient, isNull);
    expect(c.moodElapsed, 0);
    expect(c.needsFullRate, isFalse);
    c.tick(1 / 60);
    expect(c.time, closeTo(1 / 60, 1e-9));
    expect(c.moodElapsed, closeTo(1 / 60, 1e-9));
    expect(c.lookX.isFinite, isTrue);
    expect(c.dragOffset.distance, 0);
  });

  test('ambient mood overrides idle and flashMood layers then expires', () {
    final c = PetController();
    addTearDown(c.dispose);

    c.setAmbient(PetMood.thinking);
    expect(c.ambient, PetMood.thinking);
    expect(c.mood, PetMood.thinking);
    expect(c.needsFullRate, isTrue);

    c.flashMood(PetMood.curious, 0.25);
    expect(c.mood, PetMood.curious);
    expect(c.transientRemaining, 0.25);
    advance(c, 0.1);
    expect(c.mood, PetMood.curious);
    advance(c, 0.2);
    expect(c.mood, PetMood.thinking, reason: '短暂动作结束后回到环境态');

    c.setAmbient(null);
    expect(c.ambient, isNull);
    expect(c.mood, PetMood.idle);
    expect(c.needsFullRate, isTrue, reason: '经中性姿态的视觉过渡期间仍需全帧率');
    advance(c, 2.0);
    expect(c.needsFullRate, isFalse);

    // PetMood.idle 与 null 等价。
    c.setAmbient(PetMood.thinking);
    c.setAmbient(PetMood.idle);
    expect(c.ambient, isNull);
    expect(c.mood, PetMood.idle);
  });

  test('moodElapsed restarts on mood change and advances while steady', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.setAmbient(PetMood.speaking);
    advance(c, 0.4);
    expect(c.moodElapsed, closeTo(0.4, 0.02));
    c.flashMood(PetMood.completed, 0.5);
    expect(c.moodElapsed, 0);
    advance(c, 0.2);
    expect(c.moodElapsed, closeTo(0.2, 0.02));
    advance(c, 0.4);
    expect(c.mood, PetMood.speaking);
    expect(c.moodElapsed, lessThan(0.1));
  });

  test('pointer follow tracks direction and decays after exit', () {
    final c = PetController();
    addTearDown(c.dispose);
    const size = Size(320, 320);
    c.hover(const Offset(300, 40), size);
    advance(c, 0.6);
    expect(c.lookX, greaterThan(0.5));
    expect(c.lookY, lessThan(-0.5));
    expect(c.pointerActive, isTrue);

    c.pointerExit();
    advance(c, 1.2);
    expect(c.lookX.abs(), lessThan(0.02));
    expect(c.lookY.abs(), lessThan(0.02));
    expect(c.pointerActive, isFalse);
  });

  test('touch hover expires on its own after 2.4s', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.hover(const Offset(260, 160), const Size(320, 320), touch: true);
    expect(c.pointerActive, isTrue);
    advance(c, 2.0);
    expect(c.pointerActive, isTrue);
    advance(c, 0.6);
    expect(c.pointerActive, isFalse);
  });

  test('long idle falls asleep; ambient change wakes directly, touch plays wake', () {
    final c = PetController();
    addTearDown(c.dispose);
    expect(PetController.idleSleepDelay, const Duration(seconds: 45));

    advance(c, 44);
    expect(c.mood, PetMood.idle);
    advance(c, 1.5);
    expect(c.mood, PetMood.sleeping);
    expect(c.isSleeping, isTrue);

    // 环境状态变化直接切换，不再由控制器插入旧的 wake 短暂态。
    c.setAmbient(PetMood.thinking);
    expect(c.mood, PetMood.thinking);
    expect(c.isSleeping, isFalse);
    expect(c.isTransient, isFalse);
    advance(c, 0.2);
    expect(c.mood, PetMood.thinking);

    // 再次休眠后触摸仍会播放唤醒动作。
    c.setAmbient(null);
    advance(c, 46);
    expect(c.mood, PetMood.sleeping);
    c.hover(const Offset(160, 160), const Size(320, 320), touch: true);
    expect(c.mood, PetMood.wake);
    advance(c, 1.0);
    expect(c.mood, PetMood.idle);
  });

  test('ambient changes interrupt goodbye / wake and other prior transients', () {
    final c = PetController();
    addTearDown(c.dispose);

    // Live 结束：setAmbient(idle) 后外层 flashMood(goodbye, 3.3) → 正在淡出。
    c.setAmbient(PetMood.listening);
    c.setAmbient(null);
    c.flashMood(PetMood.goodbye, 3.3);
    advance(c, 1.0);
    expect(c.mood, PetMood.goodbye);
    // 重新打开 Live，环境态变化必须立即中断 goodbye，避免仍在淡出。
    c.setAmbient(PetMood.listening);
    expect(c.mood, PetMood.listening);
    expect(c.isTransient, isFalse);
    expect(c.transientRemaining, 0);
    advance(c, 0.5);
    expect(c.mood, PetMood.listening);

    // 外层首次打开时用 flashMood(wake, 0.9) 编排唤醒。
    c.flashMood(PetMood.wake, 0.9);
    expect(c.mood, PetMood.wake);
    advance(c, 0.4);
    expect(c.mood, PetMood.wake);
    advance(c, 0.6);
    expect(c.mood, PetMood.listening);

    // 唤醒尚未播完时环境态变化也会中断它。
    c.flashMood(PetMood.wake, 0.9);
    c.setAmbient(PetMood.thinking);
    expect(c.mood, PetMood.thinking);
    expect(c.isTransient, isFalse);

    // 戳一戳 / 完成等短暂动作同样被新的环境态打断。
    c.poke();
    expect(c.mood, PetMood.poked);
    c.setAmbient(PetMood.alert);
    expect(c.mood, PetMood.alert);
    expect(c.isTransient, isFalse);

    // 合体过渡中再次改变环境态会取消旧合体，直接进入新环境态。
    c.setAmbient(PetMood.agents);
    expect(c.mood, PetMood.agents);
    c.setAmbient(PetMood.thinking);
    expect(c.merging, isTrue);
    c.setAmbient(PetMood.alert);
    expect(c.merging, isFalse);
    expect(c.mood, PetMood.alert);
  });

  test('poke and celebrate are transient actions', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.poke();
    expect(c.mood, PetMood.poked);
    advance(c, 1.4);
    expect(c.mood, PetMood.idle);

    c.celebrate();
    expect(c.mood, PetMood.happy);
    advance(c, 0.5);
    expect(c.mood, PetMood.happy);
    advance(c, 1.3);
    expect(c.mood, PetMood.idle);

    c.flashMood(PetMood.completed, 0.3);
    expect(c.mood, PetMood.completed);
    advance(c, 0.35);
    expect(c.mood, PetMood.idle);
  });

  test('drag follows finger, stretches, then springs home with rebound', () {
    final c = PetController();
    addTearDown(c.dispose);
    const size = Size(320, 320);
    c.beginDrag(const Offset(160, 160), size);
    c.dragTo(const Offset(225, 130), size);
    expect(c.dragging, isTrue);
    expect(c.needsFullRate, isTrue);
    expect(c.dragActive, isTrue);
    advance(c, 0.7);
    expect(c.dragOffset.dx, closeTo(62, 2), reason: '横向位移被限制在 ±62 内');
    expect(c.dragOffset.dy, closeTo(-30, 6));
    expect(c.dragStretch, greaterThan(0.8));
    expect(c.dragAngle, closeTo(math.atan2(-30, 65) - math.pi / 2, 0.05)); // 指向右上，长轴沿拖拽方向

    c.endDrag();
    expect(c.dragging, isFalse);
    advance(c, 0.5);
    // 弹簧回程中会出现过冲（反向拉伸）。
    var minStretch = 0.0;
    var maxOffset = 0.0;
    for (var i = 0; i < 120; i++) {
      c.tick(1 / 60);
      if (c.dragStretch < minStretch) minStretch = c.dragStretch;
      if (c.dragOffset.distance > maxOffset) maxOffset = c.dragOffset.distance;
    }
    expect(minStretch, lessThan(0.0), reason: '松手回弹需要有反向过冲');
    expect(c.dragOffset.distance, lessThan(0.2));
    expect(c.dragStretch.abs(), lessThan(0.02));
    expect(c.dragActive, isFalse);
    expect(c.needsFullRate, isFalse);
  });

  test('dragging keeps pose override until spring settles', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.setAmbient(PetMood.thinking);
    c.beginDrag(const Offset(160, 160), const Size(320, 320));
    c.dragTo(const Offset(120, 160), const Size(320, 320));
    advance(c, 0.4);
    expect(c.dragging, isTrue);
    expect(c.dragActive, isTrue);
    c.endDrag();
    advance(c, 2.0);
    expect(c.dragActive, isFalse);
    expect(c.mood, PetMood.thinking);
  });

  test('leaving agents runs merge transition before settling target', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.setAmbient(PetMood.agents);
    advance(c, 0.4);
    expect(c.mood, PetMood.agents);
    expect(c.merging, isFalse);

    c.setAmbient(PetMood.thinking);
    expect(c.mood, PetMood.thinking);
    expect(c.merging, isTrue);
    expect(c.mergeProgress, 0);
    advance(c, 0.3);
    expect(c.merging, isTrue);
    expect(c.mergeProgress, inExclusiveRange(0.2, 0.8));
    advance(c, 0.4);
    expect(c.merging, isFalse);
    expect(c.mood, PetMood.thinking);

    // flashMood 会取消尚未完成的合体过渡。
    c.setAmbient(PetMood.agents);
    advance(c, 0.2);
    c.setAmbient(PetMood.completed);
    expect(c.merging, isTrue);
    c.flashMood(PetMood.alert, 0.3);
    expect(c.merging, isFalse);
    expect(c.mood, PetMood.alert);
  });

  test('controller poses keep neutral eyes horizontal, spin stays in place, and transitions pass neutral', () {
    final c = PetController();
    addTearDown(c.dispose);
    final neutral = buildControllerPose(c).actors.single;
    expect(neutral.center, const Offset(160, 160));
    expect(neutral.width, 260);
    expect(neutral.eyes[0].center, const Offset(124, 156.5));
    expect(neutral.eyes[1].center, const Offset(194, 156.5));

    // 初始化原地自转：主体固定居中，眼睛平视水平扫过。
    c.setAmbient(PetMood.spin);
    advance(c, 0.3);
    final spin = buildControllerPose(c).actors.single;
    expect(spin.center, const Offset(160, 160));
    expect(spin.width, 260);
    expect(spin.eyes[0].center.dy, 156.5);
    expect(spin.eyes[1].center.dy, 156.5);
    expect(spin.eyes[0].center, isNot(const Offset(124, 156.5)));

    // 自转转完后经统一中性姿态衔接 wake，再回待机；全程不出现旧上看眼位。
    c.setAmbient(null);
    c.flashMood(PetMood.wake, 0.9);
    var sawNeutral = false;
    for (var i = 0; i < 180; i++) {
      c.tick(1 / 60);
      final pose = buildControllerPose(c);
      final actor = pose.actors.single;
      expect(actor.eyes[0].center.dy, closeTo(actor.eyes[1].center.dy, 1e-6));
      if ((actor.center - const Offset(160, 160)).distance < 0.2 &&
          (actor.width - 260).abs() < 0.2 &&
          actor.eyes[0].center == const Offset(124, 156.5) &&
          actor.eyes[1].center == const Offset(194, 156.5)) {
        sawNeutral = true;
      }
    }
    expect(sawNeutral, isTrue, reason: '自转结束与唤醒之间经过标准圆平视中间姿态');
    expect(c.mood, PetMood.idle);
  });

  test('reducedMotion can be toggled through setter', () {
    final c = PetController();
    addTearDown(c.dispose);
    var notified = 0;
    c.addListener(() => notified++);
    c.setReducedMotion(true);
    expect(c.reducedMotion, isTrue);
    expect(notified, 1);
    c.setReducedMotion(true);
    expect(notified, 1);
    c.setReducedMotion(false);
    expect(c.reducedMotion, isFalse);
    expect(notified, 2);
  });

  test('mood labels cover every mood', () {
    for (final mood in PetMood.values) {
      expect(mood.zh, isNotEmpty);
      expect(mood.en, isNotEmpty);
    }
  });
}
