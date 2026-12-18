import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:flutter/painting.dart';

import 'pet_theme.dart';

/// 眼睛演出的一步（形态 + 视线方向 + 时长）。
@immutable
class EyeShowStep {
  const EyeShowStep({
    required this.duration,
    this.left = PetEyeShape.capsule,
    this.right = PetEyeShape.capsule,
    this.look,
  });

  final Duration duration;
  final PetEyeShape left;
  final PetEyeShape right;
  final Offset? look;
}

/// 「展示一下你的眼睛」：左、右、上、下、笑眼、左右眨眼、变成 ∞ 的 + / −。
const kEyeShowSteps = <EyeShowStep>[
  EyeShowStep(duration: Duration(milliseconds: 480), look: Offset(-0.85, -0.05)),
  EyeShowStep(duration: Duration(milliseconds: 480), look: Offset(0.85, -0.05)),
  EyeShowStep(duration: Duration(milliseconds: 460), look: Offset(0, -0.82)),
  EyeShowStep(duration: Duration(milliseconds: 460), look: Offset(0, 0.62)),
  EyeShowStep(duration: Duration(milliseconds: 620), left: PetEyeShape.arc, right: PetEyeShape.arc),
  EyeShowStep(
    duration: Duration(milliseconds: 480),
    left: PetEyeShape.arc,
    right: PetEyeShape.capsule,
    look: Offset(0.05, 0),
  ),
  EyeShowStep(
    duration: Duration(milliseconds: 480),
    left: PetEyeShape.capsule,
    right: PetEyeShape.arc,
    look: Offset(-0.05, 0),
  ),
  EyeShowStep(duration: Duration(milliseconds: 1150), left: PetEyeShape.plus, right: PetEyeShape.minus),
  EyeShowStep(duration: Duration(milliseconds: 440)),
];

/// 「来个 ∞」：直接变成左 + 右 −，再弹回。
const kInfinityEyeSteps = <EyeShowStep>[
  EyeShowStep(duration: Duration(milliseconds: 320)),
  EyeShowStep(duration: Duration(milliseconds: 1250), left: PetEyeShape.plus, right: PetEyeShape.minus),
  EyeShowStep(duration: Duration(milliseconds: 380), left: PetEyeShape.arc, right: PetEyeShape.arc),
  EyeShowStep(duration: Duration(milliseconds: 320)),
];

/// 飞扬的粒子：`+` / `−` 字符或小方块（由 painter 用 TextPainter 画）。
class PetParticle {
  PetParticle({
    required this.text,
    required this.pos,
    required this.velocity,
    required this.life,
    required this.size,
    required this.rotation,
    required this.ink,
    required this.isGlyph,
  });

  final String text;
  Offset pos;
  Offset velocity;
  double age = 0;
  final double life;
  final double size;
  final double rotation;
  final bool ink;
  final bool isGlyph;

  double get progress => (age / life).clamp(0.0, 1.0);
}

/// 取景器角落里的等宽读数（8Hz 刷新）。
@immutable
class PetReadout {
  const PetReadout({required this.state, required this.eyes, required this.coords});

  final String state;
  final String eyes;
  final String coords;

  @override
  bool operator ==(Object other) =>
      other is PetReadout && other.state == state && other.eyes == eyes && other.coords == coords;

  @override
  int get hashCode => Object.hash(state, eyes, coords);
}

/// R-01 的全部可动状态：Fourier 软体轮廓所需的相位参数由 [time] 驱动，
/// 物理量（pose / vel / sq / excite / look）用弹簧积分，整个类不依赖 BuildContext，
/// 可以直接在单元测试里 `tick(dt)` 推进。
class PetController extends ChangeNotifier {
  PetController({this.reducedMotion = false});

  bool reducedMotion;

  /// 当前显示的表情（含短暂闪过的态度与聊天的环境态）。
  final ValueNotifier<PetMood> moodNotifier = ValueNotifier<PetMood>(PetMood.idle);

  /// HUD 角落读数。
  final ValueNotifier<PetReadout> readout = ValueNotifier<PetReadout>(
    const PetReadout(state: 'STATE: IDLE', eyes: 'EYES: WANDERING', coords: 'X 000 / Y 000'),
  );

  final math.Random _rng = math.Random();

  // ── 状态机 ────────────────────────────────────────────────────────
  PetMood _baseMood = PetMood.idle;
  PetMood? _transientMood;
  double _transientLeft = 0;
  PetMood? _ambientMood;

  PetMood get baseMood => _baseMood;
  PetMood get mood => _transientMood ?? _ambientMood ?? _baseMood;
  PetMoodSpec get spec => PetMoodSpec.of(mood);

  void setBaseMood(PetMood next) {
    _baseMood = next;
    _transientMood = null;
    _transientLeft = 0;
    _ambientMood = null;
    _clearEyeShow();
    moodNotifier.value = next;
    _enterMood(next);
    _sqVel += 0.7;
    excite = math.max(excite, 0.35);
  }

  void flashMood(PetMood next, double seconds) {
    _transientMood = next;
    _transientLeft = seconds;
    moodNotifier.value = next;
    _enterMood(next);
  }

  /// 聊天忙碌 / 完成等由外部写入的环境态；null 表示回到自己的基础表情。
  void setAmbient(PetMood? next) {
    if (_ambientMood == next) return;
    _ambientMood = next;
    if (next != null) _enterMood(next);
    moodNotifier.value = mood;
  }

  void _enterMood(PetMood next) {
    switch (next) {
      case PetMood.happy:
        spawnBurst(10, 1.05);
        _happyBurstIn = 0.7;
      case PetMood.alert:
        spawnBurst(5, 0.8);
      case PetMood.curious:
      case PetMood.thinking:
      case PetMood.sleepy:
      case PetMood.poked:
      case PetMood.idle:
        break;
    }
  }

  // ── 物理 / 动画量（public：painter 直接读）─────────────────────────
  double time = 0;
  Offset pose = Offset.zero;
  Offset vel = Offset.zero;
  Offset target = Offset.zero;
  double sq = 0;
  double _sqVel = 0;
  double excite = 0;
  double lookX = 0;
  double lookY = 0;
  double near = 0;
  double hudAngle = 0;
  bool dragging = false;
  bool inputFocus = false;
  double blinkFactor = 1;
  final List<PetParticle> particles = <PetParticle>[];

  // ── 指针 / 注视 ───────────────────────────────────────────────────
  Offset? _pointer;
  bool pointerActive = false;
  double _pointerHold = 0;
  Offset _glance = Offset.zero;
  double _glanceIn = 1.4;
  double _blinkIn = 1.5;
  double _blinkT = -1;
  double _happyBurstIn = 0.8;
  double _statusIn = 0;
  Offset _dragGrab = Offset.zero;

  /// 设计坐标系：480×460，宠物中心在 (240, 238)。
  static const Size designSize = Size(480, 460);
  static const double centerYFactor = 0.517;

  static double scaleFor(Size size) => math.min(size.width / designSize.width, size.height / designSize.height);

  /// 把组件内的局部坐标换算成以宠物中心为原点的设计坐标。
  static Offset localToPet(Offset local, Size size) {
    final s = scaleFor(size);
    if (s <= 0) return Offset.zero;
    return Offset((local.dx - size.width / 2) / s, (local.dy - size.height * centerYFactor) / s);
  }

  void hover(Offset local, Size size, {bool touch = false}) {
    final p = localToPet(local, size);
    _pointer = p;
    pointerActive = true;
    _pointerHold = touch ? 2.4 : double.infinity;
  }

  void pointerExit() {
    pointerActive = false;
    _pointer = null;
    _pointerHold = 0;
  }

  void beginDrag(Offset local, Size size) {
    _dragGrab = pose - localToPet(local, size);
  }

  void dragTo(Offset local, Size size) {
    final rel = localToPet(local, size) + _dragGrab;
    target = Offset(rel.dx.clamp(-118.0, 118.0).toDouble(), rel.dy.clamp(-92.0, 82.2).toDouble());
  }

  void endDrag() {
    dragging = false;
    target = Offset.zero;
    excite = math.max(excite, 0.75);
    _sqVel -= 0.9;
  }

  // ── 互动动作 ──────────────────────────────────────────────────────
  void petMe() {
    excite = math.min(1.2, excite + 0.55);
    _sqVel += 1.6;
    spawnBurst(7, 0.9);
    flashMood(PetMood.happy, 1.25);
  }

  void poke() {
    excite = 1.25;
    _sqVel += 2.6;
    flashMood(PetMood.poked, 1.15);
    spawnBurst(5, 0.75);
  }

  // ── 眼睛演出 ──────────────────────────────────────────────────────
  List<EyeShowStep>? _eyeSteps;
  double _eyeElapsed = 0;
  double _eyeTotal = 0;

  void startEyeShow(List<EyeShowStep> steps) {
    _eyeSteps = steps;
    _eyeElapsed = 0;
    _eyeTotal = steps.fold<double>(0, (a, s) => a + s.duration.inMilliseconds / 1000);
  }

  void _clearEyeShow() {
    _eyeSteps = null;
    _eyeElapsed = 0;
    _eyeTotal = 0;
  }

  EyeShowStep? get eyeShowStep {
    final steps = _eyeSteps;
    if (steps == null) return null;
    var acc = 0.0;
    for (final step in steps) {
      final d = step.duration.inMilliseconds / 1000;
      if (_eyeElapsed < acc + d) return step;
      acc += d;
    }
    return steps.last;
  }

  PetEyeShape get shapeLeft => eyeShowStep?.left ?? spec.shapes?.$1 ?? PetEyeShape.capsule;
  PetEyeShape get shapeRight => eyeShowStep?.right ?? spec.shapes?.$2 ?? PetEyeShape.capsule;

  // ── 粒子 ──────────────────────────────────────────────────────────
  void spawnBurst(int count, double power) {
    if (reducedMotion) return;
    const glyphs = ['+', '−', '+', '−', '·', '+'];
    final cx = pose.dx;
    final cy = pose.dy - 14;
    for (var i = 0; i < count; i++) {
      final isGlyph = i % 3 != 2;
      final angle = -math.pi * 0.92 + _rng.nextDouble() * math.pi * 0.84;
      final dist = (52 + _rng.nextDouble() * 62) * power;
      particles.add(
        PetParticle(
          text: isGlyph ? glyphs[i % glyphs.length] : '·',
          pos: Offset(cx + (_rng.nextDouble() * 2 - 1) * 30, cy + (_rng.nextDouble() * 2 - 1) * 16),
          velocity: Offset(math.cos(angle) * dist * 1.5, math.sin(angle) * dist * 1.5),
          life: 1.45,
          size: isGlyph ? 15 + _rng.nextDouble() * 10 : 9 + _rng.nextDouble() * 4,
          rotation: (_rng.nextDouble() * 2 - 1) * 0.6,
          ink: i.isOdd,
          isGlyph: isGlyph,
        ),
      );
    }
  }

  // ── 每帧推进 ──────────────────────────────────────────────────────
  void tick(double dt) {
    dt = dt.clamp(0.0, 0.06).toDouble();
    if (dt <= 0) return;
    time += dt;

    // 短暂态度倒计时
    if (_transientMood != null) {
      _transientLeft -= dt;
      if (_transientLeft <= 0) {
        _transientMood = null;
        _transientLeft = 0;
        moodNotifier.value = mood;
      }
    }
    if (_eyeSteps != null) {
      _eyeElapsed += dt;
      if (_eyeElapsed >= _eyeTotal) _clearEyeShow();
    }

    final s = spec;
    final m = mood;

    // 指针停留倒计时（触摸后看向最后点按处，再自己东张西望）
    if (pointerActive && _pointerHold.isFinite && _pointerHold > 0) {
      _pointerHold -= dt;
      if (_pointerHold <= 0) {
        pointerActive = false;
        _pointer = null;
      }
    }

    // 注视目标
    final step = eyeShowStep;
    double tx;
    double ty;
    var nearTarget = 0.0;
    if (step?.look != null) {
      tx = step!.look!.dx;
      ty = step.look!.dy;
    } else if (s.lockLook != null) {
      tx = s.lockLook!.dx;
      ty = s.lockLook!.dy;
    } else if (inputFocus) {
      tx = 0.08;
      ty = 0.58;
    } else if (pointerActive && _pointer != null) {
      final dx = _pointer!.dx;
      final dy = _pointer!.dy;
      final dist = math.sqrt(dx * dx + dy * dy);
      tx = _tanh(dx / 250);
      ty = _tanh(dy / 205);
      nearTarget = (1 - dist / 285).clamp(0.0, 1.0).toDouble();
    } else {
      _glanceIn -= dt;
      if (_glanceIn <= 0) {
        _glanceIn = 1.3 + _rng.nextDouble() * 1.8;
        _glance = _rng.nextDouble() < 0.35
            ? Offset.zero
            : Offset((_rng.nextDouble() * 2 - 1) * 0.62, (_rng.nextDouble() * 1.2 - 0.8) * 0.5);
      }
      tx = _glance.dx;
      ty = _glance.dy;
    }
    final lookK = 1 - math.exp(-dt * s.lookSpeed);
    lookX += (tx - lookX) * lookK;
    lookY += (ty - lookY) * lookK;
    near += (nearTarget - near) * (1 - math.exp(-dt * 6));

    // 位置弹簧：拖动时紧跟手指，松手后带着一点过冲回到中心
    final k = dragging ? 190.0 : 70.0;
    final dmp = dragging ? 18.0 : 10.5;
    final ax = (target.dx - pose.dx) * k - vel.dx * dmp;
    final ay = (target.dy - pose.dy) * k - vel.dy * dmp;
    vel += Offset(ax, ay) * dt;
    pose += vel * dt;

    // 挤压弹簧 + 兴奋度衰减
    _sqVel += (-sq * 260 - _sqVel * 15) * dt;
    sq += _sqVel * dt;
    excite *= math.exp(-dt * 2.1);
    if (excite < 0.002) excite = 0;

    // 眨眼调度
    blinkFactor = 1;
    if (!s.noBlink && _eyeSteps == null && m != PetMood.happy) {
      if (_blinkT < 0) {
        _blinkIn -= dt;
        if (_blinkIn <= 0) _blinkT = 0;
      } else {
        _blinkT += dt / 0.15;
        if (_blinkT >= 1) {
          _blinkT = -1;
          _blinkIn = _rng.nextDouble() < 0.22 ? 0.24 : 1.9 + _rng.nextDouble() * 2.7;
        } else {
          blinkFactor = 1 - math.sin(_blinkT * math.pi) * 0.92;
        }
      }
    }

    // HUD 弧线旋转
    hudAngle += (s.arcSpeed * (1 + near * 0.6)) * dt;

    // 开心时持续冒一点粒子
    if (m == PetMood.happy) {
      _happyBurstIn -= dt;
      if (_happyBurstIn <= 0) {
        _happyBurstIn = 0.95;
        spawnBurst(4, 0.8);
      }
    }

    // 粒子积分
    if (particles.isNotEmpty) {
      final drag = math.exp(-dt * 1.6);
      for (final p in particles) {
        p.age += dt;
        p.pos += p.velocity * dt;
        p.velocity *= drag;
      }
      particles.removeWhere((p) => p.age >= p.life);
    }

    // 角落读数（约 8Hz）
    _statusIn -= dt;
    if (_statusIn <= 0) {
      _statusIn = 0.125;
      _updateReadout();
    }

    notifyListeners();
  }

  void _updateReadout() {
    final m = mood;
    final step = eyeShowStep;
    final String eyes;
    if (step != null) {
      eyes = (step.left == PetEyeShape.plus || step.right == PetEyeShape.minus) ? 'EYES: + / −' : 'EYES: SHOW';
    } else if (spec.lockLook != null) {
      eyes = m == PetMood.sleepy ? 'EYES: DOZING' : 'EYES: THINKING';
    } else if (dragging) {
      eyes = 'EYES: CARRIED';
    } else if (inputFocus) {
      eyes = 'EYES: LISTENING';
    } else if (pointerActive) {
      eyes = 'EYES: TRACKING';
    } else {
      eyes = 'EYES: WANDERING';
    }
    var coords = 'X 000 / Y 000';
    final p = _pointer;
    if (p != null) {
      final rx = p.dx.round();
      final ry = p.dy.round();
      coords =
          'X ${rx.abs().toString().padLeft(3, '0')}${rx < 0 ? 'W' : 'E'} / Y ${ry.abs().toString().padLeft(3, '0')}${ry < 0 ? 'N' : 'S'}';
    }
    final next = PetReadout(state: 'STATE: ${m.en}', eyes: eyes, coords: coords);
    if (readout.value != next) readout.value = next;
  }

  static double _tanh(double v) {
    if (v > 4) return 1;
    if (v < -4) return -1;
    final e = math.exp(2 * v);
    return (e - 1) / (e + 1);
  }

  @override
  void dispose() {
    moodNotifier.dispose();
    readout.dispose();
    super.dispose();
  }
}
