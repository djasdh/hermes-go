import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'pet_controller.dart';
import 'pet_theme.dart';

/// R-01 的全部绘制：HUD 刻度环、地面阴影、Fourier 软体凝胶、高光、眼睛
/// （竖胶囊 / 弧线 / ＞＜ / + / − / 圆点）与表情粒子。以 [PetController] 为
/// `repaint` 监听，每帧由它触发重绘，不经过 setState。
class PetPainter extends CustomPainter {
  PetPainter({required this.c, required this.palette}) : super(repaint: c);

  final PetController c;
  final PetPalette palette;

  static const Color _ink = Color(0xFF1B202A);

  @override
  void paint(Canvas canvas, Size size) {
    final scale = PetController.scaleFor(size);
    if (scale <= 0) return;
    canvas.save();
    canvas.translate(size.width / 2, size.height * PetController.centerYFactor);
    canvas.scale(scale);

    final t = c.time;
    final spec = c.spec;
    final mood = c.mood;

    _drawHud(canvas, t, spec);
    final pose = _poseFor(t, spec);
    _drawShadow(canvas, pose);
    _drawPet(canvas, t, spec, pose);
    _drawEmotes(canvas, t, mood);
    _drawParticles(canvas);

    canvas.restore();
  }

  @override
  bool shouldRepaint(PetPainter oldDelegate) =>
      oldDelegate.c != c ||
      oldDelegate.palette.isDark != palette.isDark ||
      oldDelegate.palette.accentId != palette.accentId ||
      oldDelegate.palette.accent != palette.accent;

  // ── pose ────────────────────────────────────────────────────────────
  ({double sx, double sy, double tilt, double py}) _poseFor(double t, PetMoodSpec spec) {
    final breathe = math.sin(t * 1.65 * spec.breathe) * 0.012 * (0.6 + spec.energy * 0.4);
    final bob =
        math.sin(t * 1.7) * 2.2 * (spec.energy * 0.6) + (spec.bounce ? -(math.sin(t * 5.4)).abs() * 12 : 0);
    var sx = 1 + breathe + c.sq * 0.11 + (c.vel.dx * 0.00055).clamp(-0.14, 0.14).toDouble();
    var sy = 1 - breathe - c.sq * 0.11 + (c.vel.dy.abs() * -0.00035).clamp(-0.1, 0.0).toDouble();
    if (spec.stretch != null) {
      sx *= spec.stretch!.dx;
      sy *= spec.stretch!.dy;
    }
    if (spec.energySquash != null) {
      sx *= spec.energySquash!.dx;
      sy *= spec.energySquash!.dy;
    }
    if (c.dragging) {
      final st = (c.vel.dx.abs() * 0.0007).clamp(0.0, 0.1).toDouble();
      sx += st;
      sy -= st * 0.8;
    }
    final tilt = spec.tilt + c.vel.dx * 0.03 + (c.inputFocus ? 3.2 : 0) + c.lookX * 2.4;
    return (sx: sx, sy: sy, tilt: tilt, py: c.pose.dy + bob);
  }

  // ── HUD ─────────────────────────────────────────────────────────────
  void _drawHud(Canvas canvas, double t, PetMoodSpec spec) {
    // 刻度：每 30° 一根长刻度，其余短刻度
    canvas.save();
    canvas.rotate(c.hudAngle * 0.18 * math.pi / 180);
    final tickPaint = Paint()
      ..color = palette.ring.withValues(alpha: palette.ring.a * 0.62)
      ..strokeWidth = 1.3
      ..strokeCap = StrokeCap.round;
    for (var i = 0; i < 72; i++) {
      final a = i * 5 * math.pi / 180;
      final long = i % 6 == 0;
      final r2 = long ? 169.0 : 175.0;
      canvas.drawLine(
        Offset(math.cos(a) * 181, math.sin(a) * 181),
        Offset(math.cos(a) * r2, math.sin(a) * r2),
        tickPaint,
      );
    }
    canvas.restore();

    // 四角十字定位点
    canvas.save();
    canvas.rotate(-c.hudAngle * 0.06 * math.pi / 180);
    final crossPaint = Paint()
      ..color = palette.ring.withValues(alpha: palette.ring.a * 0.75)
      ..strokeWidth = 1.5
      ..strokeCap = StrokeCap.round;
    const corners = [Offset(-198, -158), Offset(198, -158), Offset(-198, 158), Offset(198, 158)];
    for (final p in corners) {
      canvas.drawLine(p.translate(-5, 0), p.translate(5, 0), crossPaint);
      canvas.drawLine(p.translate(0, -5), p.translate(0, 5), crossPaint);
    }
    canvas.restore();

    // 弧线 + 端点：思考时飞速旋转，警觉时脉冲
    final rot = (-128 + c.hudAngle * 0.9 - 22) * math.pi / 180;
    final warn = spec.ringWarn;
    final pulse = warn ? 0.72 + math.sin(t * 8) * 0.28 : 1.0;
    final arcPaint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2.6 + (warn ? math.sin(t * 8) * 1.1 + 1.1 : 0)
      ..strokeCap = StrokeCap.round
      ..color = palette.glow.withValues(alpha: pulse.clamp(0.35, 1.0).toDouble());
    canvas.drawArc(Rect.fromCircle(center: Offset.zero, radius: 178), rot, 0.62, false, arcPaint);
    final endAngle = rot + 0.62;
    canvas.drawCircle(
      Offset(math.cos(endAngle) * 178, math.sin(endAngle) * 178),
      5.2,
      Paint()..color = palette.glow.withValues(alpha: pulse.clamp(0.5, 1.0).toDouble()),
    );
  }

  // ── shadow ──────────────────────────────────────────────────────────
  void _drawShadow(Canvas canvas, ({double sx, double sy, double tilt, double py}) pose) {
    final lift = (-c.pose.dy / 80).clamp(0.0, 1.2).toDouble();
    final cx = c.pose.dx * 0.72;
    final rx = 92 * pose.sx * (1 - lift * 0.22);
    final ry = 16 * (1 - lift * 0.2);
    final alpha = (1 - lift * 0.35 - (c.pose.dy / 160).clamp(0.0, 0.3)).clamp(0.0, 1.0).toDouble();
    final rect = Rect.fromCenter(center: Offset(cx, 124), width: rx * 2, height: ry * 2);
    final paint = Paint()
      ..shader = RadialGradient(
        colors: [
          palette.shadow.withValues(alpha: 0.55 * alpha),
          palette.shadow.withValues(alpha: 0),
        ],
      ).createShader(rect);
    canvas.drawOval(rect, paint);
  }

  // ── 宠物本体 ────────────────────────────────────────────────────────
  void _drawPet(Canvas canvas, double t, PetMoodSpec spec, ({double sx, double sy, double tilt, double py}) pose) {
    final amp = spec.wobble * (c.reducedMotion ? 0.35 : 1.128) * (1 + c.excite * 0.5);
    final blob = _blobPath(t, spec, amp);

    canvas.save();
    canvas.translate(c.pose.dx, pose.py);
    canvas.rotate(pose.tilt * math.pi / 180);
    canvas.scale(pose.sx, pose.sy);

    // 凝胶渐变（对齐原片里半透明亚克力的柔和体积感）
    final bounds = Rect.fromCircle(center: Offset.zero, radius: 128);
    final bodyPaint = Paint()
      ..shader = LinearGradient(
        begin: const Alignment(-0.38, -0.5),
        end: const Alignment(0.56, 0.5),
        colors: [palette.a, palette.b, palette.c],
        stops: const [0.0, 0.55, 1.0],
      ).createShader(bounds);
    canvas.drawPath(blob, bodyPaint);

    // 内部：高光、月牙、暗色扫描线
    canvas.save();
    canvas.clipPath(blob);
    final sheenScale = 1 + math.sin(t * 1.2) * 0.04;
    final sheenRect = Rect.fromCircle(center: const Offset(-38, -46), radius: 34 * sheenScale);
    canvas.drawOval(
      sheenRect,
      Paint()
        ..shader = RadialGradient(
          colors: [
            Colors.white.withValues(alpha: 0.62),
            Colors.white.withValues(alpha: 0.16),
            Colors.white.withValues(alpha: 0),
          ],
          stops: const [0, 0.55, 1],
        ).createShader(sheenRect),
    );
    final arcPaint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 7
      ..strokeCap = StrokeCap.round
      ..color = Colors.white.withValues(alpha: palette.isDark ? 0.20 : 0.42);
    canvas.drawPath(_sheenArcPath(), arcPaint);
    if (palette.isDark) {
      const speeds = [90.0, 135.0, 180.0];
      const heights = [10.0, 4.0, 22.0];
      const alphas = [0.16, 0.10, 0.05];
      for (var i = 0; i < 3; i++) {
        final y = (t * speeds[i] + i * 140) % 360 - 180;
        final rect = Rect.fromLTWH(-150, y, 300, heights[i]);
        canvas.drawRect(
          rect,
          Paint()
            ..color = (i == 2 ? Colors.white : palette.glow).withValues(alpha: alphas[i]),
        );
      }
    }
    canvas.restore();

    // 顶缘内发光
    canvas.drawPath(
      blob,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2.4
        ..shader = LinearGradient(
          begin: Alignment.topCenter,
          end: Alignment.bottomCenter,
          colors: [
            Colors.white.withValues(alpha: palette.isDark ? 0.36 : 0.78),
            Colors.white.withValues(alpha: 0.02),
          ],
          stops: const [0.0, 0.62],
        ).createShader(bounds),
    );

    _drawEyes(canvas, spec);
    canvas.restore();
  }

  Path _blobPath(double t, PetMoodSpec spec, double amp) {
    const n = 44;
    const radius = 101.0;
    final e = spec.energy;
    final pts = <Offset>[];
    for (var i = 0; i < n; i++) {
      final th = i / n * 2 * math.pi;
      final w2 = 0.028 * math.cos(2 * th + 0.55 + t * 0.42 * e);
      final w3 = 0.052 * math.cos(3 * th - 1.05 - t * 0.58 * e);
      final w4 = 0.020 * math.cos(4 * th + 1.35 + t * 0.74 * e);
      final w5 = 0.011 * math.cos(5 * th + 0.25 - t * 0.92 * e);
      final ex = c.excite * (0.05 * math.cos(3 * th + t * 11) + 0.028 * math.cos(5 * th - t * 13));
      final r = radius * (1 + (w2 + w3 + w4 + w5) * amp + ex);
      pts.add(Offset(math.cos(th) * r, math.sin(th) * r));
    }
    final path = Path()..moveTo(pts[0].dx, pts[0].dy);
    for (var i = 0; i < n; i++) {
      final p0 = pts[(i - 1 + n) % n];
      final p1 = pts[i];
      final p2 = pts[(i + 1) % n];
      final p3 = pts[(i + 2) % n];
      path.cubicTo(
        p1.dx + (p2.dx - p0.dx) / 6,
        p1.dy + (p2.dy - p0.dy) / 6,
        p2.dx - (p3.dx - p1.dx) / 6,
        p2.dy - (p3.dy - p1.dy) / 6,
        p2.dx,
        p2.dy,
      );
    }
    return path..close();
  }

  Path _sheenArcPath() {
    const n = 14;
    const r = 84.0;
    final pts = <Offset>[];
    for (var i = 0; i <= n; i++) {
      final th = -2.62 + i / n * 0.86;
      final wobble = r * (1 + c.excite * 0.02 * math.cos(3 * th + c.time * 10));
      pts.add(Offset(math.cos(th) * wobble, math.sin(th) * wobble));
    }
    final path = Path()..moveTo(pts[0].dx, pts[0].dy);
    for (var i = 1; i < pts.length - 1; i++) {
      final mx = (pts[i].dx + pts[i + 1].dx) / 2;
      final my = (pts[i].dy + pts[i + 1].dy) / 2;
      path.quadraticBezierTo(pts[i].dx, pts[i].dy, mx, my);
    }
    return path;
  }

  // ── 眼睛 ────────────────────────────────────────────────────────────
  void _drawEyes(Canvas canvas, PetMoodSpec spec) {
    final shapeL = c.shapeLeft;
    final shapeR = c.shapeRight;
    final baseL = spec.eyeScaleLeft ?? spec.eyeScale;
    final baseR = spec.eyeScaleRight ?? spec.eyeScale;
    final nearBoost = 1 + c.near * 0.045;
    final boostL = (shapeL == PetEyeShape.plus || shapeL == PetEyeShape.minus) ? 1.06 : 1.0;
    final boostR = (shapeR == PetEyeShape.plus || shapeR == PetEyeShape.minus) ? 1.06 : 1.0;
    final blinkL = (shapeL == PetEyeShape.capsule || shapeL == PetEyeShape.dot) ? c.blinkFactor : 1.0;
    final blinkR = (shapeR == PetEyeShape.capsule || shapeR == PetEyeShape.dot) ? c.blinkFactor : 1.0;
    final sLX = baseL.dx * nearBoost * boostL;
    final sLY = baseL.dy * nearBoost * blinkL * boostL;
    final sRX = baseR.dx * nearBoost * boostR;
    final sRY = baseR.dy * nearBoost * blinkR * boostR;
    final lx = c.lookX * 11;
    final ly = c.lookY * 9 + spec.eyeDrop;
    final eyeTilt = c.lookX * 3.5 + spec.tilt * 0.25;
    const sep = 39.0;
    const baseY = -2.0;

    void drawOne(double ox, double sx, double sy, PetEyeShape shape, bool mirrored) {
      canvas.save();
      canvas.translate(ox + lx, baseY + ly);
      canvas.rotate(eyeTilt * math.pi / 180);
      canvas.scale(sx, sy);
      if (mirrored && shape == PetEyeShape.chevron) canvas.scale(-1, 1);
      if (palette.isDark) {
        _paintEyeShape(canvas, shape, palette.glow, blur: 8);
      }
      _paintEyeShape(canvas, shape, palette.eye);
      canvas.restore();
    }

    drawOne(-sep, sLX, sLY, shapeL, false);
    drawOne(sep, sRX, sRY, shapeR, true);
  }

  /// 以原点为中心画出一种眼睛形态（坐标与 SVG 版一致）。
  void _paintEyeShape(Canvas canvas, PetEyeShape shape, Color color, {double? blur}) {
    final fill = Paint()
      ..color = color
      ..style = PaintingStyle.fill;
    final stroke = Paint()
      ..color = color
      ..style = PaintingStyle.stroke
      ..strokeWidth = 11.5
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round;
    if (blur != null) {
      final mask = MaskFilter.blur(BlurStyle.normal, blur);
      fill.maskFilter = mask;
      stroke.maskFilter = mask;
    }
    switch (shape) {
      case PetEyeShape.capsule:
        canvas.drawRRect(
          RRect.fromRectAndRadius(
            Rect.fromCenter(center: Offset.zero, width: 23, height: 50),
            const Radius.circular(11.5),
          ),
          fill,
        );
      case PetEyeShape.arc:
        final p = Path()
          ..moveTo(-16, 9)
          ..quadraticBezierTo(0, -19, 16, 9);
        canvas.drawPath(p, stroke);
      case PetEyeShape.chevron:
        final p = Path()
          ..moveTo(12, -16)
          ..lineTo(-9, 0)
          ..lineTo(12, 16);
        canvas.drawPath(p, stroke);
      case PetEyeShape.plus:
        canvas.drawRRect(
          RRect.fromRectAndRadius(Rect.fromCenter(center: Offset.zero, width: 36, height: 12), const Radius.circular(4)),
          fill,
        );
        canvas.drawRRect(
          RRect.fromRectAndRadius(Rect.fromCenter(center: Offset.zero, width: 12, height: 36), const Radius.circular(4)),
          fill,
        );
      case PetEyeShape.minus:
        canvas.drawRRect(
          RRect.fromRectAndRadius(Rect.fromCenter(center: Offset.zero, width: 36, height: 12), const Radius.circular(4)),
          fill,
        );
      case PetEyeShape.dot:
        canvas.drawCircle(Offset.zero, 13, fill);
    }
  }

  // ── 表情符号（? ! … zzz ×）─────────────────────────────────────────
  void _drawEmotes(Canvas canvas, double t, PetMood mood) {
    final rm = c.reducedMotion;
    final settle = rm ? 0.0 : 1.0;
    switch (mood) {
      case PetMood.curious:
        final bob = math.sin(t * 4.2) * 5 * settle;
        _drawText(canvas, '?', Offset(96, -134 + bob), size: 52, color: palette.accent, rotation: -0.1 + math.sin(t * 2.1) * 0.06 * settle);
        _drawText(canvas, '?', Offset(132, -98 - bob * 0.5), size: 24, color: palette.accent.withValues(alpha: 0.56));
      case PetMood.alert:
        final pop = 1 + math.sin(t * 9) * 0.08 * settle;
        _drawText(canvas, '!', Offset(98, -142), size: 58 * pop, color: palette.accent, rotation: 0.08);
      case PetMood.thinking:
        for (var i = 0; i < 3; i++) {
          final phase = (t * 1.2 - i * 0.14) % 1.0;
          final bounce = math.sin(phase * 2 * math.pi) * 4 * settle;
          final alpha = 0.45 + 0.55 * math.sin(((t * 0.9 + i * 0.28) % 1.0) * math.pi).clamp(0.0, 1.0).toDouble();
          canvas.drawCircle(
            Offset(70 + i * 15, -136 - bounce),
            3.4,
            Paint()..color = palette.eye.withValues(alpha: alpha),
          );
        }
      case PetMood.sleepy:
        final zColor = palette.isDark ? Colors.white : _ink;
        for (var i = 0; i < 3; i++) {
          final phase = ((t * 0.36 + i / 3) % 1.0);
          final x = 46 + phase * 34;
          final y = -70 - phase * 74;
          final alpha = math.sin(phase * math.pi).clamp(0.0, 1.0).toDouble() * 0.8;
          _drawText(
            canvas,
            i.isEven ? 'z' : 'Z',
            Offset(x, y),
            size: 18 + phase * 14,
            color: zColor.withValues(alpha: alpha),
            weight: FontWeight.w800,
          );
        }
      case PetMood.poked:
        final wob = math.sin(t * 22) * 3 * settle;
        _drawText(canvas, '×', Offset(-116 + wob, -102), size: 34, color: palette.eye.withValues(alpha: 0.72));
        _drawText(canvas, '×', Offset(108 - wob, -84), size: 24, color: palette.eye.withValues(alpha: 0.55));
      case PetMood.happy:
      case PetMood.idle:
        break;
    }
  }

  // ── 粒子 ────────────────────────────────────────────────────────────
  void _drawParticles(Canvas canvas) {
    for (final p in c.particles) {
      final t = p.progress;
      final alpha = math.sin(t * math.pi).clamp(0.0, 1.0).toDouble();
      if (alpha <= 0.01) continue;
      final scale = 0.6 + 0.55 * math.sin(math.min(1.0, t * 1.6) * math.pi * 0.5) + 0.6 * (1 - t) * 0.2;
      if (p.isGlyph) {
        final color = p.ink ? palette.eye : palette.glow;
        _drawText(
          canvas,
          p.text,
          p.pos,
          size: p.size,
          color: color.withValues(alpha: 0.95 * alpha),
          rotation: p.rotation + t * 0.4,
          scale: scale,
          anchorCenter: true,
        );
      } else {
        canvas.save();
        canvas.translate(p.pos.dx, p.pos.dy);
        canvas.rotate(p.rotation + t * 1.6);
        canvas.drawRRect(
          RRect.fromRectAndRadius(Rect.fromCenter(center: Offset.zero, width: 6.5, height: 6.5), const Radius.circular(2)),
          Paint()..color = (p.ink ? palette.eye : palette.glow).withValues(alpha: 0.85 * alpha),
        );
        canvas.restore();
      }
    }
  }

  // ── 文本辅助 ────────────────────────────────────────────────────────
  void _drawText(
    Canvas canvas,
    String text,
    Offset pos, {
    required double size,
    required Color color,
    double rotation = 0,
    double scale = 1,
    FontWeight weight = FontWeight.w900,
    double alpha = 1,
    bool anchorCenter = false,
  }) {
    final tp = TextPainter(
      text: TextSpan(
        text: text,
        style: TextStyle(
          fontSize: size,
          fontWeight: weight,
          color: color.withValues(alpha: color.a * alpha),
          height: 1,
          leadingDistribution: TextLeadingDistribution.even,
        ),
      ),
      textDirection: TextDirection.ltr,
    )..layout();
    canvas.save();
    canvas.translate(pos.dx, pos.dy);
    if (rotation != 0) canvas.rotate(rotation);
    if (scale != 1) canvas.scale(scale);
    tp.paint(canvas, anchorCenter ? Offset(-tp.width / 2, -tp.height / 2) : Offset.zero);
    canvas.restore();
  }
}
