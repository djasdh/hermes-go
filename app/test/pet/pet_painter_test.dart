// 统一绘制器：静态待机几何 / 像素、各情绪关键帧几何与时间、合体与拖拽姿态。

import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_controller.dart';
import 'package:hermes_go/pet/pet_painter.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/pet/pet_tool_morph.dart';
import 'package:hermes_go/pet/pet_tool_shapes.dart';

PetActor _actor(PetPose pose) => pose.actors.single;

void main() {
  test('static still renders blue body with white eyes at exact keyframe geometry', () async {
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder);
    paintPetStill(canvas, const Size(320, 320));
    final picture = recorder.endRecording();
    final image = await picture.toImage(320, 320);
    final data = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
    expect(data, isNotNull);
    final bytes = data!.buffer.asUint8List();

    Color pixel(int x, int y) {
      final i = (y * 320 + x) * 4;
      return Color.fromARGB(bytes[i + 3], bytes[i], bytes[i + 1], bytes[i + 2]);
    }

    // 中心为高亮蓝（径向渐变中心）；边缘深蓝；四角透明。
    final center = pixel(160, 160);
    expect(center.a, 1.0);
    expect(center.b, greaterThan(0.8));
    expect(center.r, lessThan(0.1));
    expect(pixel(20, 20).a, 0.0);
    // 两眼中心 (124, 96.5) 与 (194, 96.5) 为白色。
    expect(pixel(124, 97), const Color(0xFFFFFFFF));
    expect(pixel(194, 97), const Color(0xFFFFFFFF));
    // 主体半径 130：x=35 在圆内，x=25 在圆外。
    expect(pixel(35, 160).a, 1.0);
    expect(pixel(25, 160).a, 0.0);
  });

  test('idle keyframes follow 3s rest / 1s breathe to 272 / 1.8s hold / blink / recover', () {
    final start = _actor(buildMoodPose(PetMood.idle, elapsed: 0));
    expect(start.width, 260);
    expect(start.height, 260);
    expect(start.eyes[0].center, const Offset(124, 96.5));
    expect(start.eyes[1].center, const Offset(194, 96.5));
    expect(start.eyes[0].size, const Size(30, 49));

    expect(_actor(buildMoodPose(PetMood.idle, elapsed: 2.9)).width, 260);
    final midBreath = _actor(buildMoodPose(PetMood.idle, elapsed: 3.5)).width;
    expect(midBreath, greaterThan(260));
    expect(midBreath, lessThan(272));
    expect(_actor(buildMoodPose(PetMood.idle, elapsed: 4.5)).width, 272);
    expect(_actor(buildMoodPose(PetMood.idle, elapsed: 5.7)).width, 272);

    final closing = _actor(buildMoodPose(PetMood.idle, elapsed: 5.875));
    expect(closing.eyes[0].size.height, inExclusiveRange(4, 49));
    final closed = _actor(buildMoodPose(PetMood.idle, elapsed: 6.0));
    expect(closed.width, 260);
    expect(closed.eyes[0].size.height, 4);
    expect(closed.eyes[0].center.dy, 96);

    final recovering = _actor(buildMoodPose(PetMood.idle, elapsed: 6.15));
    expect(recovering.eyes[0].size.height, inExclusiveRange(4, 49));
    expect(_actor(buildMoodPose(PetMood.idle, elapsed: 6.249)).eyes[0].size.height, closeTo(49, 0.5));
    // 6.25s 后回到初始帧。
    expect(_actor(buildMoodPose(PetMood.idle, elapsed: 6.25)).width, 260);
  });

  test('thinking follows prototype order 01 → 2 → 4 → 3 → 01 every 900ms', () {
    // 思考01：260 回中
    final f01 = _actor(buildMoodPose(PetMood.thinking, elapsed: 0));
    expect(f01.width, closeTo(260, 0.001));
    expect(f01.eyes[0].center, const Offset(124, 96.5));
    // 思考2：280 看左
    final f2 = _actor(buildMoodPose(PetMood.thinking, elapsed: 0.9));
    expect(f2.width, closeTo(280, 0.001));
    expect(f2.eyes[0].center.dx, closeTo(104, 0.001));
    expect(f2.eyes[1].center.dx, closeTo(174, 0.001));
    // 思考4：260 回中（与 01 同形）
    final f4 = _actor(buildMoodPose(PetMood.thinking, elapsed: 1.8));
    expect(f4.width, closeTo(260, 0.001));
    expect(f4.eyes[0].center, const Offset(124, 96.5));
    // 思考3：280 看右
    final f3 = _actor(buildMoodPose(PetMood.thinking, elapsed: 2.7));
    expect(f3.width, closeTo(280, 0.001));
    expect(f3.eyes[0].center.dx, closeTo(144, 0.001));
    expect(f3.eyes[1].center.dx, closeTo(214, 0.001));
    // 回到 01。
    expect(_actor(buildMoodPose(PetMood.thinking, elapsed: 3.6)).width, closeTo(260, 0.001));
    // 2 → 4 段的中点是 INOUT_CUBIC 的中点，尺寸已回到 270。
    final mid = _actor(buildMoodPose(PetMood.thinking, elapsed: 1.35));
    expect(mid.width, closeTo(270, 0.5));
  });

  test('listening alternates 260x30 and 280 focused frame every 900ms', () {
    final k0 = _actor(buildMoodPose(PetMood.listening, elapsed: 0));
    final k1 = _actor(buildMoodPose(PetMood.listening, elapsed: 0.9));
    expect(k0.width, closeTo(260, 0.001));
    expect(k0.eyes[0].center.dx, closeTo(124, 0.001));
    expect(k1.width, closeTo(280, 0.001));
    expect(k1.eyes[0].center.dx, closeTo(134, 0.001));
    expect(k1.eyes[1].center.dx, closeTo(184, 0.001));
    expect(_actor(buildMoodPose(PetMood.listening, elapsed: 1.8)).width, closeTo(260, 0.001));
  });

  test('speaking goes light → strong → medium → light with 100ms holds and 300/220/300ms transitions', () {
    // 轻：0–100ms 停留；强：400–500ms；中：720–820ms；过渡 300 / 220 / 300ms。
    final lightEarly = _actor(buildMoodPose(PetMood.speaking, elapsed: 0));
    final lightHold = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.09));
    expect(lightEarly.wave, closeTo(0, 0.001));
    expect(lightEarly.center.dy, closeTo(160, 0.001));
    expect(lightHold.wave, closeTo(0, 0.001));

    final toStrongMid = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.25));
    expect(toStrongMid.wave, inExclusiveRange(0, 1));

    final strongStart = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.4));
    final strongHold = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.49));
    expect(strongStart.wave, closeTo(1, 0.001));
    expect(strongHold.wave, closeTo(1, 0.001));
    expect(strongStart.center.dy, closeTo(154, 0.001));
    expect(strongStart.eyes[0].center.dy, closeTo(90.5, 0.001));

    final toMediumMid = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.61));
    expect(toMediumMid.wave, inExclusiveRange(1, 2));

    final mediumStart = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.72));
    final mediumHold = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.81));
    expect(mediumStart.wave, closeTo(2, 0.001));
    expect(mediumHold.wave, closeTo(2, 0.001));
    expect(mediumStart.center.dy, closeTo(154, 0.001));

    final toLightMid = _actor(buildMoodPose(PetMood.speaking, elapsed: 0.97));
    expect(toLightMid.wave, inExclusiveRange(2, 3));

    final looped = _actor(buildMoodPose(PetMood.speaking, elapsed: 1.12));
    expect(looped.wave, closeTo(0, 0.001));
    expect(looped.center.dy, closeTo(160, 0.001));
  });

  test('loading waits 100ms and animates 600ms between left and right keyframes', () {
    // 循环 1.4s：左停留 0–100ms，过渡 100–700ms，右停留 700–800ms，过渡 800–1400ms。
    final left = _actor(buildMoodPose(PetMood.loading, elapsed: 0));
    expect(left.center, const Offset(160, 160));
    expect(left.eyes[0].center, const Offset(104, 156.5));
    expect(left.eyes[1].center, const Offset(174, 156.5));
    expect(left.eyes[0].size, const Size(30, 49));
    expect(_actor(buildMoodPose(PetMood.loading, elapsed: 0.09)).center, left.center);

    final midForward = _actor(buildMoodPose(PetMood.loading, elapsed: 0.4));
    expect(midForward.center.dy, closeTo(150, 0.5));
    expect(midForward.eyes[0].center.dx, inExclusiveRange(104, 149));

    final right = _actor(buildMoodPose(PetMood.loading, elapsed: 0.7));
    expect(right.center, const Offset(160, 140));
    expect(right.eyes[0].center, const Offset(149, 122));
    expect(right.eyes[1].center, const Offset(219, 122));
    expect(right.eyes[0].size, const Size(40, 60));
    expect(_actor(buildMoodPose(PetMood.loading, elapsed: 0.79)).center, right.center);

    final midBack = _actor(buildMoodPose(PetMood.loading, elapsed: 1.1));
    expect(midBack.center.dy, closeTo(150, 0.5));
    final looped = _actor(buildMoodPose(PetMood.loading, elapsed: 1.4));
    expect(looped.center, const Offset(160, 160));
    expect(looped.eyes[0].center, const Offset(104, 156.5));
  });

  test('look around follows order 下 → 左下 → 左 → 上 → 右 → 右下', () {
    final down = _actor(buildMoodPose(PetMood.lookAround, elapsed: 0));
    expect(down.width, closeTo(260, 0.001));
    expect(down.eyes[0].center, const Offset(124, 206.5));
    final leftDown = _actor(buildMoodPose(PetMood.lookAround, elapsed: 0.9));
    expect(leftDown.eyes[0].center, const Offset(94, 206.5));
    expect(leftDown.eyes[1].center, const Offset(164, 206.5));
    final left = _actor(buildMoodPose(PetMood.lookAround, elapsed: 1.8));
    expect(left.width, closeTo(280, 0.001));
    expect(left.eyes[0].center, const Offset(104, 96.5));
    final up = _actor(buildMoodPose(PetMood.lookAround, elapsed: 2.7));
    expect(up.eyes[0].center, const Offset(124, 76.5));
    final right = _actor(buildMoodPose(PetMood.lookAround, elapsed: 3.6));
    expect(right.width, closeTo(280, 0.001));
    expect(right.eyes[0].center, const Offset(144, 96.5));
    final rightDown = _actor(buildMoodPose(PetMood.lookAround, elapsed: 4.5));
    expect(rightDown.eyes[0].center, const Offset(154, 206.5));
    expect(rightDown.eyes[1].center, const Offset(224, 206.5));
    expect(_actor(buildMoodPose(PetMood.lookAround, elapsed: 5.4)).eyes[0].center, const Offset(124, 206.5));
  });

  test('curious tilts eyes 15 degrees with head-tilt keyframe geometry', () {
    final tilted = _actor(buildMoodPose(PetMood.curious, elapsed: 1.5));
    expect(tilted.eyes[0].center, const Offset(124, 86.5));
    expect(tilted.eyes[1].center, const Offset(194, 116.5));
    expect(tilted.eyes[0].rotation, closeTo(15 * 3.1415926535 / 180, 0.0001));
    expect(tilted.eyes[1].rotation, closeTo(15 * 3.1415926535 / 180, 0.0001));
    // 初始帧不倾斜。
    final start = _actor(buildMoodPose(PetMood.curious, elapsed: 0));
    expect(start.eyes[0].rotation, 0);
  });

  test('alert startles into slanted 30x15 eyes then recovers', () {
    final startled = _actor(buildMoodPose(PetMood.alert, elapsed: 0.6));
    expect(startled.eyes[0].size.width, closeTo(30, 0.001));
    expect(startled.eyes[0].size.height, closeTo(15, 0.001));
    expect(startled.eyes[0].rotation, closeTo(25 * 3.1415926535 / 180, 0.001));
    expect(startled.eyes[1].rotation, closeTo(-25 * 3.1415926535 / 180, 0.001));
    expect(startled.eyes[0].center.dy, closeTo(79.5, 0.001));
    final calm = _actor(buildMoodPose(PetMood.alert, elapsed: 2.2));
    expect(calm.eyes[0].size, const Size(30, 49));
    expect(calm.eyes[0].rotation, 0);
  });

  test('happy jumps 20 with smile eyes and four yellow dots', () {
    final peak = buildMoodPose(PetMood.happy, elapsed: 0.28);
    final actor = _actor(peak);
    expect(actor.center, const Offset(170, 140));
    expect(actor.eyes[0].smile, 1);
    expect(actor.eyes[0].size, const Size(40, 18));
    expect(actor.eyes[0].center, const Offset(139, 142));
    expect(actor.eyes[1].center, const Offset(209, 142));
    expect(peak.spots.length, 4);
    expect(peak.spots.every((s) => s.color == PetColors.spark), isTrue);
    expect(peak.spots.first.center, const Offset(25.5, 35.5));
    expect(peak.spots.first.radius, 6.5);
  });

  test('completed hops up 20 and blinks, then lands', () {
    final peak = _actor(buildMoodPose(PetMood.completed, elapsed: 0.28));
    expect(peak.center, const Offset(160, 140));
    expect(peak.eyes[0].size.height, closeTo(4, 0.001));
    expect(peak.eyes[0].center.dy, closeTo(76, 0.001));
    final landed = _actor(buildMoodPose(PetMood.completed, elapsed: 1.0));
    expect(landed.center, const Offset(160, 160));
    expect(landed.eyes[0].size, const Size(30, 49));
  });

  test('wake opens from small closed 240 to open 260', () {
    final closed = _actor(buildMoodPose(PetMood.wake, elapsed: 0));
    expect(closed.width, 240);
    expect(closed.eyes[0].size.height, 4);
    final mid = _actor(buildMoodPose(PetMood.wake, elapsed: 0.35));
    expect(mid.eyes[0].size.height, inExclusiveRange(4, 49));
    final open = _actor(buildMoodPose(PetMood.wake, elapsed: 0.9));
    expect(open.width, 260);
    expect(open.eyes[0].size, const Size(30, 49));
  });

  test('poked squashes to the 230x260 compressed keyframe', () {
    final squashed = _actor(buildMoodPose(PetMood.poked, elapsed: 0.15));
    expect(squashed.width, 230);
    expect(squashed.height, 260);
    expect(squashed.center, const Offset(160, 170));
    expect(squashed.eyes[0].center, const Offset(129, 160));
    expect(squashed.eyes[1].center, const Offset(199, 160));
    expect(squashed.eyes[0].size, const Size(28, 10));
    // 回弹结束后恢复。
    final rest = _actor(buildMoodPose(PetMood.poked, elapsed: 1.3));
    expect(rest.width, 260);
    expect(rest.center, const Offset(160, 160));
  });

  test('sleeping sinks 14 and closes eyes', () {
    final sleep = _actor(buildMoodPose(PetMood.sleeping));
    expect(sleep.center, const Offset(160, 174));
    expect(sleep.eyes[0].center, const Offset(124, 112));
    expect(sleep.eyes[0].size, const Size(30, 4));
  });

  test('goodbye closes eyes, shrinks to 78 and fades out', () {
    final closing = _actor(buildMoodPose(PetMood.goodbye, elapsed: 1.05));
    expect(closing.eyes[0].size.height, inExclusiveRange(5, 49));
    final shrinking = _actor(buildMoodPose(PetMood.goodbye, elapsed: 2.7));
    expect(shrinking.width, lessThan(260));
    expect(shrinking.width, greaterThan(78));
    final gone = buildMoodPose(PetMood.goodbye, elapsed: 3.3);
    expect(gone.opacity, lessThan(0.02));
    expect(_actor(gone).width, closeTo(78, 0.01));
  });

  test('Flow 3 shape sources keep original figma paths with normalized child offsets', () {
    expect(toolCircleNormalSource.path.getBounds(), const Rect.fromLTRB(30, 30, 290, 290));
    expect(toolCircleSmallSource.path.getBounds(), const Rect.fromLTRB(40, 40, 280, 280));
    expect(toolCircleSmallSource.frame, 45);
    expect(toolSquareNormalSource.path.getBounds().width, closeTo(260, 0.01));
    expect(toolSquareNormalSource.path.getBounds().height, closeTo(260, 0.01));
    expect(toolSquareBulgeSource.path.getBounds().left, closeTo(10, 0.05));
    expect(toolSquareBulgeSource.path.getBounds().width, greaterThan(295));
    expect(toolSquarePinchSource.path.getBounds().left, closeTo(23, 0.35));
    expect(toolTriangleNormalSource.path.getBounds().left, closeTo(8.12, 0.05));
    expect(toolTriangleNormalSource.path.getBounds().top, closeTo(-2.33, 0.05));
    expect(toolTriangleBulgeSource.path.getBounds().bottom, closeTo(279.13, 0.05));
    expect(toolTriangleDeepBulgeSource.path.getBounds().bottom, closeTo(286.09, 0.05));
    expect(toolTrianglePinchSource.path.getBounds().bottom, closeTo(267.03, 0.1));
    expect(toolStarNormalSource.path.getBounds().left, closeTo(24.28, 0.05));
    expect(toolStarExpandedSource.path.getBounds().width, greaterThan(275));
    expect(toolStarContractedSource.path.getBounds().width, lessThan(267));
    // 每组膨胀/收缩帧与原稿 Frame 编号一一对应。
    expect(toolSquareBulgeSource.frame, 23);
    expect(toolSquarePinchSource.frame, 39);
    expect(toolTriangleBulgeSource.frame, 33);
    expect(toolTriangleDeepBulgeSource.frame, 29);
    expect(toolTrianglePinchSource.frame, 41);
    expect(toolStarExpandedSource.frame, 31);
    expect(toolStarContractedSource.frame, 43);
  });

  test('tool pose cycles four shapes deterministically with fixed eyes and 400ms transitions', () {
    // 眼睛固定在 (124,156.5) / (194,156.5)，尺寸保持 30×49。
    for (final elapsed in <double>[0, 0.55, 0.68, 1.5, 3.2, 7.9]) {
      final actor = _actor(buildMoodPose(PetMood.tool, elapsed: elapsed, toolSeed: 3));
      expect(actor.bodyPath, isNotNull);
      expect(actor.eyes[0].center, const Offset(124, 156.5));
      expect(actor.eyes[1].center, const Offset(194, 156.5));
      expect(actor.eyes[0].size, const Size(30, 49));
      expect(actor.eyes[1].size, const Size(30, 49));
    }

    // 纯函数：同一 elapsed + seed 永远同一帧，time 不参与工具相位。
    final a = resolveToolMorphFrame(1.23, toolSeed: 11);
    final b = resolveToolMorphFrame(1.23, toolSeed: 11);
    expect(a.fromFrame, b.fromFrame);
    expect(a.toFrame, b.toFrame);
    expect(a.fromKind, b.fromKind);
    expect(a.toKind, b.toKind);
    expect(a.blend, b.blend);
    expect(a.path.getBounds(), b.path.getBounds());

    final poseA = _actor(buildMoodPose(PetMood.tool, elapsed: 1.23, toolSeed: 11, time: 0));
    final poseB = _actor(buildMoodPose(PetMood.tool, elapsed: 1.23, toolSeed: 11, time: 4.8));
    expect(poseA.bodyPath!.getBounds(), poseB.bodyPath!.getBounds());
    expect(poseA.eyes[0].center, poseB.eyes[0].center);
    expect(poseA.eyes[1].center, poseB.eyes[1].center);
    expect(poseA.eyes[0].size, poseB.eyes[0].size);

    // 每一轮都是四种主形状各一次，轮内 / 轮间都不相邻重复，连续两轮排列不同。
    final kinds = PetToolShapeKind.values;
    final cycle0Orders = <String>{};
    for (final seed in <int>[0, 1, 7, -3, 12345]) {
      final order = <PetToolShapeKind>[];
      for (var t = 0.0; t < 16.72; t += 0.02) {
        final frame = resolveToolMorphFrame(t, toolSeed: seed);
        if (order.isEmpty) {
          order.add(frame.fromKind);
        } else if (frame.fromKind != frame.toKind && frame.toKind != order.last) {
          order.add(frame.toKind);
        }
      }
      expect(order.length, greaterThanOrEqualTo(9), reason: 'seed $seed 应覆盖两轮以上');
      final cycle0 = order.sublist(0, 4);
      final cycle1 = order.sublist(4, 8);
      expect(cycle0.toSet(), kinds.toSet(), reason: 'seed $seed 一轮应覆盖四种主形状');
      expect(cycle1.toSet(), kinds.toSet(), reason: 'seed $seed 下一轮仍覆盖四种主形状');
      for (var i = 1; i < order.length; i++) {
        expect(order[i], isNot(order[i - 1]), reason: 'seed $seed 相邻主形状不重复');
      }
      expect(
        cycle1.map((k) => k.name).join('>'),
        isNot(cycle0.map((k) => k.name).join('>')),
        reason: 'seed $seed 连续两轮排列不应完全相同',
      );
      cycle0Orders.add(cycle0.map((k) => k.name).join('>'));
    }
    expect(cycle0Orders.length, greaterThan(1), reason: '不同 toolSeed 应有不同随机顺序');
  });

  test('tool deformation frames follow Flow 3 holds and 120ms morphs; cross transition is 400ms', () {
    // 找到圆组在 seed=0 的起始时间（二分到 1e-5s 内）。
    double? circleStart;
    for (var t = 0.0; t < 8.36; t += 0.005) {
      final f = resolveToolMorphFrame(t, toolSeed: 0);
      if (f.fromKind == PetToolShapeKind.circle &&
          f.toKind == PetToolShapeKind.circle &&
          f.fromFrame == 25 &&
          f.toFrame == 25 &&
          f.blend == 0) {
        final prev = t <= 0 ? null : resolveToolMorphFrame(t - 0.01, toolSeed: 0);
        if (prev == null || prev.fromKind != PetToolShapeKind.circle) {
          var lo = (t - 0.005).clamp(0.0, 8.36);
          var hi = t;
          for (var i = 0; i < 20; i++) {
            final mid = (lo + hi) / 2;
            final probe = resolveToolMorphFrame(mid, toolSeed: 0);
            final inCircle = probe.fromKind == PetToolShapeKind.circle && probe.toKind == PetToolShapeKind.circle;
            if (inCircle) {
              hi = mid;
            } else {
              lo = mid;
            }
          }
          circleStart = hi;
          break;
        }
      }
    }
    expect(circleStart, isNotNull);
    final s = circleStart!;

    // 25 停留 0.5s；随后 120ms 收缩到 45（240），停 0.1s，再 120ms 回到 44（260）。
    final hold25 = resolveToolMorphFrame(s + 0.49, toolSeed: 0);
    expect(hold25.fromFrame, 25);
    expect(hold25.path.getBounds().width, closeTo(260, 0.01));
    final shrinking = resolveToolMorphFrame(s + 0.56, toolSeed: 0);
    expect(shrinking.fromFrame, 25);
    expect(shrinking.toFrame, 45);
    expect(shrinking.blend, inExclusiveRange(0, 1));
    expect(shrinking.path.getBounds().width, inExclusiveRange(240, 260));
    final hold45 = resolveToolMorphFrame(s + 0.66, toolSeed: 0);
    expect(hold45.fromFrame, 45);
    expect(hold45.toFrame, 45);
    expect(hold45.path.getBounds().width, closeTo(240, 0.01));
    final expanding = resolveToolMorphFrame(s + 0.77, toolSeed: 0);
    expect(expanding.fromFrame, 45);
    expect(expanding.toFrame, 25, reason: 'Frame 44 与 Frame 25 同形，归一到同一标准圆源');
    expect(expanding.fromFrame, isNot(expanding.toFrame));
    final hold44 = resolveToolMorphFrame(s + 1.0, toolSeed: 0);
    expect(hold44.fromFrame, 25);
    expect(hold44.toFrame, 25);
    expect(hold44.path.getBounds().width, closeTo(260, 0.01));

    // 1.34s 处开始 400ms 到下一个主形状的 OUT_CUBIC 过渡。
    final crossStart = resolveToolMorphFrame(s + 1.35, toolSeed: 0);
    expect(crossStart.fromKind, PetToolShapeKind.circle);
    expect(crossStart.toKind, isNot(PetToolShapeKind.circle));
    expect(crossStart.blend, inExclusiveRange(0, 1));
    final crossMid = resolveToolMorphFrame(s + 1.54, toolSeed: 0);
    expect(crossMid.fromKind, PetToolShapeKind.circle);
    expect(crossMid.toKind, crossStart.toKind);
    expect(crossMid.blend, closeTo(Curves.easeOut.transform(0.5), 1e-6));
    final nextHold = resolveToolMorphFrame(s + 1.76, toolSeed: 0);
    expect(nextHold.fromKind, crossStart.toKind);
    expect(nextHold.toKind, crossStart.toKind);
    expect(nextHold.blend, 0);
    expect(nextHold.path, nextHold.fromSource.path);

    // 其余三组也确实经过原稿的膨胀/收缩帧。
    PetToolShapeKind? seenSquareBulge;
    var sawTriangleDeep = false;
    var sawStarExpanded = false;
    var sawStarContracted = false;
    for (var t = 0.0; t < 8.36; t += 0.005) {
      final f = resolveToolMorphFrame(t, toolSeed: 0);
      if (f.fromKind == PetToolShapeKind.square && f.fromFrame == 23) seenSquareBulge = f.fromKind;
      if (f.fromKind == PetToolShapeKind.triangle && f.fromFrame == 29) sawTriangleDeep = true;
      if (f.fromKind == PetToolShapeKind.star && f.fromFrame == 31) sawStarExpanded = true;
      if (f.fromKind == PetToolShapeKind.star && f.fromFrame == 43) sawStarContracted = true;
    }
    expect(seenSquareBulge, PetToolShapeKind.square);
    expect(sawTriangleDeep, isTrue);
    expect(sawStarExpanded, isTrue);
    expect(sawStarContracted, isTrue);
  });

  test('tool retraction blends to default circle and idle eyes while phase follows elapsed', () {
    const elapsed = 0.67;
    final base = _actor(buildMoodPose(PetMood.tool, elapsed: elapsed, toolSeed: 5));
    final start = _actor(buildMoodPose(PetMood.tool, elapsed: elapsed, toolSeed: 5, toolRetraction: 0));
    expect(start.bodyPath!.getBounds(), base.bodyPath!.getBounds());
    expect(start.eyes[0].center, const Offset(124, 156.5));

    final mid = _actor(buildMoodPose(PetMood.tool, elapsed: elapsed, toolSeed: 5, toolRetraction: 0.5));
    expect(mid.bodyPath, isNotNull);
    expect(mid.eyes[0].center.dx, 124);
    expect(mid.eyes[1].center.dx, 194);
    expect(mid.eyes[0].center.dy, closeTo(126.5, 0.001));
    expect(mid.eyes[1].center.dy, closeTo(126.5, 0.001));
    expect(mid.bodyPath!.getBounds(), isNot(const Rect.fromLTRB(30, 30, 290, 290)));
    expect(mid.bodyPath, isNot(same(base.bodyPath)));

    final retracted = _actor(buildMoodPose(PetMood.tool, elapsed: elapsed, toolSeed: 5, toolRetraction: 1));
    expect(retracted.bodyPath, isNull);
    expect(retracted.center, const Offset(160, 160));
    expect(retracted.width, 260);
    expect(retracted.height, 260);
    expect(retracted.cornerRadius, 130);
    expect(retracted.eyes[0].center, const Offset(124, 96.5));
    expect(retracted.eyes[1].center, const Offset(194, 96.5));
    expect(retracted.eyes[0].size, const Size(30, 49));

    // 收回过程中工具原始相位仍随 elapsed 推进，不受 time 影响。
    final early = _actor(buildMoodPose(PetMood.tool, elapsed: 0.3, toolSeed: 5, toolRetraction: 0.4));
    final later = _actor(buildMoodPose(PetMood.tool, elapsed: 1.2, toolSeed: 5, toolRetraction: 0.4));
    expect(early.bodyPath!.getBounds(), isNot(later.bodyPath!.getBounds()));
    final sameTime = _actor(buildMoodPose(PetMood.tool, elapsed: 0.3, time: 9.9, toolSeed: 5, toolRetraction: 0.4));
    expect(sameTime.bodyPath!.getBounds(), early.bodyPath!.getBounds());
    expect(sameTime.eyes[0].center, early.eyes[0].center);
    expect(sameTime.eyes[1].center, early.eyes[1].center);
    expect(sameTime.eyes[0].size, early.eyes[0].size);

    // toolRetraction 只对 tool 生效。
    final idleA = _actor(buildMoodPose(PetMood.idle, elapsed: 0));
    final idleB = _actor(buildMoodPose(PetMood.idle, elapsed: 0, toolRetraction: 1));
    expect(idleA.width, idleB.width);
    expect(idleA.eyes[0].center, idleB.eyes[0].center);
    expect(idleA.eyes[1].center, idleB.eyes[1].center);
  });

  test('tool and spin respect reduced motion', () {
    final tool0 = resolveToolMorphFrame(0, toolSeed: 4, reducedMotion: true);
    final tool1 = resolveToolMorphFrame(5.3, toolSeed: 4, reducedMotion: true);
    expect(tool0.fromFrame, tool1.fromFrame);
    expect(tool0.path, tool1.path);
    expect(tool0.blend, 0);
    final toolPose = _actor(buildMoodPose(PetMood.tool, elapsed: 5.3, toolSeed: 4, reducedMotion: true));
    expect(toolPose.eyes[0].center, const Offset(124, 156.5));

    final spin0 = _actor(buildMoodPose(PetMood.spin, elapsed: 0, reducedMotion: true));
    final spin1 = _actor(buildMoodPose(PetMood.spin, elapsed: 2.1, reducedMotion: true));
    expect(spin1.center, spin0.center);
    expect(spin1.eyes[0].center, spin0.eyes[0].center);
    expect(spin1.eyes[1].center, spin0.eyes[1].center);
    expect(spin1.eyes[0].size, spin0.eyes[0].size);
  });

  test('spin is a single large ball orbiting around the center, distinct from three-ball agents', () {
    final top = _actor(buildMoodPose(PetMood.spin, elapsed: 0));
    final right = _actor(buildMoodPose(PetMood.spin, elapsed: 0.35));
    final bottom = _actor(buildMoodPose(PetMood.spin, elapsed: 0.7));
    final left = _actor(buildMoodPose(PetMood.spin, elapsed: 1.05));
    final looped = _actor(buildMoodPose(PetMood.spin, elapsed: 1.4));

    expect(top.width, 130);
    expect(top.height, 130);
    expect(top.center, const Offset(160, 96));
    expect(right.center.dx, closeTo(224, 0.01));
    expect(right.center.dy, closeTo(160, 0.01));
    expect(bottom.center.dx, closeTo(160, 0.01));
    expect(bottom.center.dy, closeTo(224, 0.01));
    expect(left.center.dx, closeTo(96, 0.01));
    expect(left.center.dy, closeTo(160, 0.01));
    expect(looped.center.dx, closeTo(160, 0.01));
    expect(looped.center.dy, closeTo(96, 0.01));

    // 单球 vs 三球：agents 有 3 个 actor，spin 只有 1 个且尺寸明显更大。
    expect(buildMoodPose(PetMood.spin, elapsed: 0.5).actors.length, 1);
    final agents = buildMoodPose(PetMood.agents, elapsed: 0.6);
    expect(agents.actors.length, 3);
    expect(top.width, greaterThan(agents.actors.first.width));
    // 眼睛跟随球心并按比例缩放。
    expect(top.eyes[0].center, top.center + const Offset(-18, -31.75));
    expect(top.eyes[1].center, top.center + const Offset(17, -31.75));
    expect(PetMood.spin.zh, '转圈');
    expect(PetMood.spin.en, 'SPINNING');
    // loading 仍保留给 Live。
    expect(PetMood.loading.zh, '加载');
  });

  test('agents splits 0.6s then rotates 01 → 4 → 2 → 5 → 3 → 6 → 01 every 500ms LINEAR by ball identity', () {
    final splitMid = buildMoodPose(PetMood.agents, elapsed: 0.3);
    expect(splitMid.actors.length, 3);
    expect(splitMid.actors[0].center, const Offset(55.5, 160));
    expect(splitMid.actors[0].width, closeTo(91, 0.5));
    expect(splitMid.actors[2].center, const Offset(264.5, 160));

    // 分裂在 0.6s 结束，正好落在多子代理 01：
    // Frame46 在上小、Frame47 在右下大、Frame48 在左下大。
    final f01 = buildMoodPose(PetMood.agents, elapsed: 0.6);
    expect(f01.actors.length, 3);
    expect(f01.actors[0].center, const Offset(160, 102));
    expect(f01.actors[0].width, 58.5);
    expect(f01.actors[1].center, const Offset(245, 209));
    expect(f01.actors[1].width, 78);
    expect(f01.actors[2].center, const Offset(75, 209));
    expect(f01.actors[2].width, 78);

    // 多子代理 4（+0.5s）：Frame46 右上中、Frame47 下大、Frame48 左上中。
    final f4 = buildMoodPose(PetMood.agents, elapsed: 1.1);
    expect(f4.actors[0].center, const Offset(245, 138));
    expect(f4.actors[0].width, 68.25);
    expect(f4.actors[1].center, const Offset(160, 245));
    expect(f4.actors[1].width, 78);
    expect(f4.actors[2].center, const Offset(75, 138));
    expect(f4.actors[2].width, 68.25);
    expect(f4.actors[1].eyes[0].center, const Offset(149.2, 233.95));

    // 多子代理 2（+1.0s）：Frame46 右下、Frame47 左下、Frame48 上小。
    final f2 = buildMoodPose(PetMood.agents, elapsed: 1.6);
    expect(f2.actors[0].center, const Offset(245, 209));
    expect(f2.actors[1].center, const Offset(75, 209));
    expect(f2.actors[2].center, const Offset(160, 102));

    // 多子代理 5（+1.5s）：Frame46 下大、Frame47 左上中、Frame48 右上中。
    final f5 = buildMoodPose(PetMood.agents, elapsed: 2.1);
    expect(f5.actors[0].center, const Offset(160, 245));
    expect(f5.actors[1].center, const Offset(75, 138));
    expect(f5.actors[2].center, const Offset(245, 138));

    // 多子代理 3（+2.0s）：Frame46 左下、Frame47 上小、Frame48 右下。
    final f3 = buildMoodPose(PetMood.agents, elapsed: 2.6);
    expect(f3.actors[0].center, const Offset(75, 209));
    expect(f3.actors[1].center, const Offset(160, 102));
    expect(f3.actors[2].center, const Offset(245, 209));

    // 多子代理 6（+2.5s）：Frame46 左上中、Frame47 右上中、Frame48 下大。
    final f6 = buildMoodPose(PetMood.agents, elapsed: 3.1);
    expect(f6.actors[0].center, const Offset(75, 138));
    expect(f6.actors[1].center, const Offset(245, 138));
    expect(f6.actors[2].center, const Offset(160, 245));

    // 回到 01（+3.0s）。
    final looped = buildMoodPose(PetMood.agents, elapsed: 3.6);
    expect(looped.actors[0].center, const Offset(160, 102));
    expect(looped.actors[2].center, const Offset(75, 209));

    // 500ms 段内 LINEAR：0.25s 处各球正好在相邻槽位中点（Frame46/47/48 各自移动）。
    final midway = buildMoodPose(PetMood.agents, elapsed: 0.6 + 0.25);
    expect(midway.actors[0].center.dx, closeTo((160 + 245) / 2, 0.01));
    expect(midway.actors[0].center.dy, closeTo((102 + 138) / 2, 0.01));
    expect(midway.actors[1].center.dx, closeTo((245 + 160) / 2, 0.01));
    expect(midway.actors[1].center.dy, closeTo((209 + 245) / 2, 0.01));
    expect(midway.actors[2].center.dx, closeTo(75, 0.01));
    expect(midway.actors[2].center.dy, closeTo((209 + 138) / 2, 0.01));

    final mergeStart = buildAgentsMergePose(0);
    expect(mergeStart.actors.length, 3);
    final mergeMid = buildAgentsMergePose(0.6);
    expect(mergeMid.actors, isNotEmpty);
    final mergeEnd = buildAgentsMergePose(1);
    expect(mergeEnd.actors.length, 1);
    expect(mergeEnd.actors.single.width, 260);
    expect(mergeEnd.actors.single.opacity, 1);
  });

  test('drag pose stretches along drag direction and offsets body', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.beginDrag(const Offset(160, 160), const Size(320, 320));
    c.dragTo(const Offset(220, 160), const Size(320, 320));
    for (var i = 0; i < 30; i++) {
      c.tick(1 / 60);
    }
    expect(c.dragging, isTrue);
    expect(c.dragOffset.dx, greaterThan(40));
    expect(c.dragStretch, greaterThan(0.5));
    final pose = buildControllerPose(c);
    final actor = pose.actors.single;
    expect(actor.center.dx, greaterThan(200));
    expect(actor.width, lessThan(260));
    expect(actor.height, greaterThan(260));
    expect(actor.eyes[0].size.height, lessThan(30));
    // 拖拽时眼睛被压成横缝并位于身体中部附近。
    expect(actor.eyes[0].center.dy, closeTo(actor.center.dy, 6));
  });

  test('controller pose applies pointer follow offset to idle eyes', () {
    final c = PetController();
    addTearDown(c.dispose);
    c.hover(const Offset(300, 40), const Size(320, 320));
    for (var i = 0; i < 40; i++) {
      c.tick(1 / 60);
    }
    final actor = buildControllerPose(c).actors.single;
    expect(actor.eyes[0].center.dx, greaterThan(124));
    expect(actor.eyes[0].center.dy, lessThan(96.5));
  });

  test('reduced motion returns static key poses', () {
    final a = _actor(buildMoodPose(PetMood.thinking, elapsed: 1.8, reducedMotion: true));
    expect(a.width, 260);
    expect(a.eyes[0].center.dx, 124);
    final b = _actor(buildMoodPose(PetMood.idle, elapsed: 4.5, reducedMotion: true));
    expect(b.width, 260);
    expect(b.eyes[0].size.height, 49);
  });

  testWidgets('PetPainter renders all moods without throwing', (tester) async {
    final c = PetController();
    addTearDown(c.dispose);
    for (final mood in PetMood.values) {
      c.setAmbient(mood);
      for (var i = 0; i < 5; i++) {
        c.tick(1 / 30);
      }
      final painter = PetPainter(controller: c);
      final recorder = ui.PictureRecorder();
      painter.paint(Canvas(recorder), const Size(180, 180));
      recorder.endRecording();
      final other = PetController();
      addTearDown(other.dispose);
      expect(painter.shouldRepaint(PetPainter(controller: other)), isTrue);
    }
    expect(paintPetStill, isA<void Function(Canvas, Size)>());
  });
}
