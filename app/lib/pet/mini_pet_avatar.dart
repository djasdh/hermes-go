import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'pet_theme.dart';

/// 左上角小宠物的对话状态。
///
/// [completed] 不是输入态：当 [thinking] / [tool] 回到 [idle] 时，组件会自己
/// 短暂播放完成表情，再平滑收回方形。
enum MiniPetActivity { idle, thinking, tool, toolFailed }

/// 小宠物内部演出阶段（含短暂播放的 [completed]）。
enum MiniPetVisualPhase { idle, thinking, thinkingExhausted, tool, toolFailed, completed }

/// 工具调用的视觉分组，用来决定专注表情与右上角的小徽标。
enum MiniPetToolKind { generic, phone, search, terminal }

/// 把工具名归入少量可绘制的视觉类别；未知工具回退到通用的闪电徽标。
MiniPetToolKind miniPetToolKindFor(String? toolName) {
  final name = (toolName ?? '').trim().toLowerCase();
  if (name.isEmpty) return MiniPetToolKind.generic;
  if (name.contains('phone') || name.contains('android')) return MiniPetToolKind.phone;
  if (name.contains('search') ||
      name.contains('web') ||
      name.contains('browser') ||
      name.contains('fetch') ||
      name.contains('http') ||
      name.contains('url')) {
    return MiniPetToolKind.search;
  }
  if (name.contains('terminal') ||
      name.contains('shell') ||
      name.contains('bash') ||
      name.contains('command') ||
      name.contains('exec') ||
      name.contains('code')) {
    return MiniPetToolKind.terminal;
  }
  return MiniPetToolKind.generic;
}

MiniPetVisualPhase _visualPhaseFor(MiniPetActivity activity) => switch (activity) {
  MiniPetActivity.idle => MiniPetVisualPhase.idle,
  MiniPetActivity.thinking => MiniPetVisualPhase.thinking,
  MiniPetActivity.tool => MiniPetVisualPhase.tool,
  MiniPetActivity.toolFailed => MiniPetVisualPhase.toolFailed,
};

bool _isActivePhase(MiniPetVisualPhase phase) =>
    phase == MiniPetVisualPhase.thinking ||
    phase == MiniPetVisualPhase.thinkingExhausted ||
    phase == MiniPetVisualPhase.tool ||
    phase == MiniPetVisualPhase.toolFailed;

/// 顶栏里那只 42×42 的 R-01 小宠物。
///
/// - 待机：圆角方形、普通胶囊眼、轻微呼吸和偶尔眨眼；
/// - 思考：方形平滑收成圆球，眼睛向上 / 左右寻找，外圈有一段慢慢转动的弧光；
/// - 调用工具：保持圆球，眼睛收成专注的横胶囊并左右扫视，球面有扫描光，右上角出现工具徽标；
/// - 思考完成：变成弯弯的笑眼、轻弹一下并冒出小星光，随后圆角收拢回到方形。
///
/// 所有变化都先经过 [MiniPetActivity] 驱动，再在组件内部用连续插值衔接，不依赖图片资源。
class MiniPetAvatar extends StatefulWidget {
  const MiniPetAvatar({
    super.key,
    required this.palette,
    this.activity = MiniPetActivity.idle,
    this.toolName,
    this.size = 42,
    this.semanticLabel,
  });

  final PetPalette palette;
  final MiniPetActivity activity;

  /// 正在运行（或刚刚失败）的工具名，用于选择徽标与扫视方式。
  final String? toolName;

  final double size;

  /// 覆盖默认的无障碍描述；为空时根据当前演出阶段自动生成。
  final String? semanticLabel;

  @override
  State<MiniPetAvatar> createState() => _MiniPetAvatarState();
}

class _MiniPetAvatarState extends State<MiniPetAvatar> with TickerProviderStateMixin {
  static const Duration _completionHold = Duration(milliseconds: 620);
  static const Duration _failureHold = Duration(milliseconds: 720);
  static const Duration _morphRoundDuration = Duration(milliseconds: 360);
  static const Duration _morphSquareDuration = Duration(milliseconds: 460);
  static const Duration _expressionDuration = Duration(milliseconds: 220);
  static const Duration _exhaustionDelay = Duration(seconds: 4);
  static const Duration _clockPeriod = Duration(seconds: 210);

  late final AnimationController _morph;
  late final AnimationController _expression;
  late final AnimationController _reaction;
  late final AnimationController _clock;

  late MiniPetVisualPhase _phase;
  late MiniPetVisualPhase _fromPhase;
  late MiniPetToolKind _toolKind;
  late MiniPetToolKind _fromToolKind;
  Timer? _completionTimer;
  Timer? _failureTimer;
  Timer? _exhaustionTimer;
  bool _reducedMotion = false;

  @override
  void initState() {
    super.initState();
    final initial = _visualPhaseFor(widget.activity);
    _phase = initial;
    _fromPhase = initial;
    _toolKind = miniPetToolKindFor(widget.toolName);
    _fromToolKind = _toolKind;
    _morph = AnimationController(
      vsync: this,
      duration: _morphRoundDuration,
      reverseDuration: _morphSquareDuration,
      value: initial == MiniPetVisualPhase.idle ? 0 : 1,
    );
    _expression = AnimationController(vsync: this, duration: _expressionDuration, value: 1);
    _reaction = AnimationController(vsync: this, duration: _completionHold, value: 0);
    _clock = AnimationController(vsync: this, duration: _clockPeriod)..repeat();
    if (initial == MiniPetVisualPhase.thinking) _scheduleExhaustion();
    if (initial == MiniPetVisualPhase.toolFailed) {
      _failureTimer = Timer(_failureHold, _settleToolFailure);
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final reduced = MediaQuery.disableAnimationsOf(context);
    if (reduced == _reducedMotion) return;
    _reducedMotion = reduced;
    if (reduced) {
      if (_clock.isAnimating) _clock.stop();
    } else if (!_clock.isAnimating) {
      _clock.repeat();
    }
  }

  @override
  void didUpdateWidget(MiniPetAvatar oldWidget) {
    super.didUpdateWidget(oldWidget);
    final activityChanged = oldWidget.activity != widget.activity;
    final toolNameChanged = oldWidget.toolName != widget.toolName;
    if (!activityChanged && !toolNameChanged) return;

    final desired = _visualPhaseFor(widget.activity);
    final nextKind = miniPetToolKindFor(widget.toolName);

    if (!activityChanged) {
      // 活动态没变，只是换了一个工具名。
      if (desired == MiniPetVisualPhase.tool) {
        if (_phase == MiniPetVisualPhase.tool) {
          _rekeyTool(nextKind);
        } else if (_phase != MiniPetVisualPhase.toolFailed) {
          _transitionTo(MiniPetVisualPhase.tool, nextKind);
        }
      } else if (desired == MiniPetVisualPhase.toolFailed) {
        // 上一个失败表情已经收成了思考态，又出现新的失败工具：重新播放一次。
        _transitionTo(MiniPetVisualPhase.toolFailed, nextKind);
      }
      return;
    }

    if (desired == _phase) {
      if (desired == MiniPetVisualPhase.tool) _rekeyTool(nextKind);
      return;
    }

    if (desired == MiniPetVisualPhase.idle && _isActivePhase(_phase)) {
      _startCompletion(nextKind);
      return;
    }
    _transitionTo(desired, nextKind);
  }

  @override
  void dispose() {
    _completionTimer?.cancel();
    _failureTimer?.cancel();
    _exhaustionTimer?.cancel();
    _morph.dispose();
    _expression.dispose();
    _reaction.dispose();
    _clock.dispose();
    super.dispose();
  }

  void _rekeyTool(MiniPetToolKind nextKind) {
    if (_toolKind == nextKind) return;
    setState(() {
      _fromPhase = MiniPetVisualPhase.tool;
      _fromToolKind = _toolKind;
      _phase = MiniPetVisualPhase.tool;
      _toolKind = nextKind;
    });
    _expression.forward(from: 0);
  }

  void _transitionTo(MiniPetVisualPhase next, MiniPetToolKind nextKind) {
    _completionTimer?.cancel();
    _completionTimer = null;
    _failureTimer?.cancel();
    _failureTimer = null;
    final enteringThinking = next == MiniPetVisualPhase.thinking;
    if (!enteringThinking) {
      _exhaustionTimer?.cancel();
      _exhaustionTimer = null;
    }
    _reaction.stop();
    _reaction.value = 0;

    setState(() {
      _fromPhase = _phase;
      _fromToolKind = _toolKind;
      _phase = next;
      _toolKind = nextKind;
    });
    _animateMorph(next == MiniPetVisualPhase.idle ? 0 : 1);
    _expression.forward(from: 0);
    if (enteringThinking) _scheduleExhaustion();
    if (next == MiniPetVisualPhase.toolFailed) {
      _failureTimer = Timer(_failureHold, _settleToolFailure);
    }
  }

  void _scheduleExhaustion() {
    _exhaustionTimer?.cancel();
    _exhaustionTimer = Timer(_exhaustionDelay, _becomeExhausted);
  }

  void _becomeExhausted() {
    _exhaustionTimer = null;
    if (!mounted || _phase != MiniPetVisualPhase.thinking || widget.activity != MiniPetActivity.thinking) return;
    if (_phase == MiniPetVisualPhase.thinking) {
      setState(() {
        _fromPhase = _phase;
        _fromToolKind = _toolKind;
        _phase = MiniPetVisualPhase.thinkingExhausted;
      });
      _expression.forward(from: 0);
    }
  }

  void _startCompletion(MiniPetToolKind nextKind) {
    _completionTimer?.cancel();
    _failureTimer?.cancel();
    _failureTimer = null;
    _exhaustionTimer?.cancel();
    _exhaustionTimer = null;
    _reaction.stop();
    _reaction.value = 0;

    setState(() {
      _fromPhase = _phase;
      _fromToolKind = _toolKind;
      _phase = MiniPetVisualPhase.completed;
      _toolKind = nextKind;
    });
    _animateMorph(1);
    _expression.forward(from: 0);
    _reaction.forward(from: 0);
    _completionTimer = Timer(_completionHold, _settleCompletion);
  }

  void _settleCompletion() {
    if (!mounted || _phase != MiniPetVisualPhase.completed) return;
    _completionTimer = null;
    _reaction.stop();
    _reaction.value = 1;

    setState(() {
      _fromPhase = MiniPetVisualPhase.completed;
      _fromToolKind = _toolKind;
      _phase = MiniPetVisualPhase.idle;
      _toolKind = MiniPetToolKind.generic;
    });
    _animateMorph(0);
    _expression.forward(from: 0);
  }

  void _settleToolFailure() {
    if (!mounted || _phase != MiniPetVisualPhase.toolFailed || widget.activity != MiniPetActivity.toolFailed) return;
    _failureTimer = null;
    _exhaustionTimer?.cancel();
    _exhaustionTimer = null;
    setState(() {
      _fromPhase = MiniPetVisualPhase.toolFailed;
      _fromToolKind = _toolKind;
      _phase = MiniPetVisualPhase.thinking;
      _toolKind = miniPetToolKindFor(widget.toolName);
    });
    _expression.forward(from: 0);
    _scheduleExhaustion();
  }

  void _animateMorph(double target) {
    if (_reducedMotion) {
      _morph.stop();
      _morph.value = target;
      return;
    }
    if ((_morph.value - target).abs() < 0.001) {
      _morph.value = target;
      return;
    }
    final Duration duration;
    final Curve curve;
    if (target > _morph.value) {
      duration = _morphRoundDuration;
      curve = Curves.easeOutCubic;
    } else {
      duration = _morphSquareDuration;
      curve = Curves.easeInOutCubic;
    }
    _morph.animateTo(target, duration: duration, curve: curve);
  }

  String get _semanticLabel {
    final override = widget.semanticLabel?.trim();
    if (override != null && override.isNotEmpty) return override;
    return switch (_phase) {
      MiniPetVisualPhase.idle => 'R-01 小宠物，待机',
      MiniPetVisualPhase.thinking => 'R-01 小宠物，思考中',
      MiniPetVisualPhase.thinkingExhausted => 'R-01 小宠物，思考时间较长，略显疲惫',
      MiniPetVisualPhase.tool => 'R-01 小宠物，正在调用工具${widget.toolName == null ? '' : ' ${widget.toolName}'}',
      MiniPetVisualPhase.toolFailed => 'R-01 小宠物，工具调用遇到问题',
      MiniPetVisualPhase.completed => 'R-01 小宠物，思考完成',
    };
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final outline = scheme.outlineVariant.withValues(alpha: 0.6);
    final danger = Theme.of(context).brightness == Brightness.dark ? const Color(0xFFFF7A7A) : const Color(0xFFD64545);
    return RepaintBoundary(
      child: Semantics(
        key: ValueKey('hermes-mini-pet-${_phase.name}'),
        image: true,
        label: _semanticLabel,
        child: SizedBox.square(
          dimension: widget.size,
          child: CustomPaint(
            painter: MiniPetPainter(
              palette: widget.palette,
              fromPhase: _fromPhase,
              phase: _phase,
              fromToolKind: _fromToolKind,
              toolKind: _toolKind,
              morph: _morph,
              expression: _expression,
              reaction: _reaction,
              clock: _clock,
              reducedMotion: _reducedMotion,
              outlineColor: outline,
              dangerColor: danger,
            ),
          ),
        ),
      ),
    );
  }
}

double _clamp01(double value) => value.clamp(0.0, 1.0).toDouble();

/// 一帧的表情参数；阶段切换时由 [MiniPetPainter] 在两份参数之间连续插值。
@immutable
class _MiniPetFace {
  const _MiniPetFace({
    required this.gaze,
    required this.eyeWidth,
    required this.eyeHeight,
    this.smile = 0,
    this.worry = 0,
    this.floatY = 0,
    this.scale = 1,
    this.tilt = 0,
    this.orbit = 0,
    this.scan = 0,
    this.toolBadge = 0,
    this.errorBadge = 0,
    this.sparkle = 0,
    this.flash = 0,
  });

  final Offset gaze;
  final double eyeWidth;
  final double eyeHeight;
  final double smile;
  final double worry;
  final double floatY;
  final double scale;
  final double tilt;
  final double orbit;
  final double scan;
  final double toolBadge;
  final double errorBadge;
  final double sparkle;
  final double flash;

  static _MiniPetFace lerp(_MiniPetFace a, _MiniPetFace b, double t) {
    return _MiniPetFace(
      gaze: Offset.lerp(a.gaze, b.gaze, t)!,
      eyeWidth: a.eyeWidth + (b.eyeWidth - a.eyeWidth) * t,
      eyeHeight: a.eyeHeight + (b.eyeHeight - a.eyeHeight) * t,
      smile: a.smile + (b.smile - a.smile) * t,
      worry: a.worry + (b.worry - a.worry) * t,
      floatY: a.floatY + (b.floatY - a.floatY) * t,
      scale: a.scale + (b.scale - a.scale) * t,
      tilt: a.tilt + (b.tilt - a.tilt) * t,
      orbit: a.orbit + (b.orbit - a.orbit) * t,
      scan: a.scan + (b.scan - a.scan) * t,
      toolBadge: a.toolBadge + (b.toolBadge - a.toolBadge) * t,
      errorBadge: a.errorBadge + (b.errorBadge - a.errorBadge) * t,
      sparkle: a.sparkle + (b.sparkle - a.sparkle) * t,
      flash: a.flash + (b.flash - a.flash) * t,
    );
  }
}

/// 顶栏小宠物的绘制器：圆角方形 ↔ 圆球的形变、凝胶高光、三套眼睛、
/// 思考弧光、工具扫描光和完成星光都在一个画布里完成，不经过图片资源。
class MiniPetPainter extends CustomPainter {
  MiniPetPainter({
    required this.palette,
    required this.fromPhase,
    required this.phase,
    required this.fromToolKind,
    required this.toolKind,
    required this.morph,
    required this.expression,
    required this.reaction,
    required this.clock,
    this.reducedMotion = false,
    this.outlineColor = const Color(0x992E2E2E),
    this.dangerColor = const Color(0xFFD64545),
  }) : super(repaint: Listenable.merge([morph, expression, reaction, clock]));

  final PetPalette palette;
  final MiniPetVisualPhase fromPhase;
  final MiniPetVisualPhase phase;
  final MiniPetToolKind fromToolKind;
  final MiniPetToolKind toolKind;
  final Animation<double> morph;
  final Animation<double> expression;
  final Animation<double> reaction;
  final Animation<double> clock;
  final bool reducedMotion;
  final Color outlineColor;
  final Color dangerColor;

  static const double _tau = math.pi * 2;
  static const double _designSize = 42;
  static const double _bodyHalf = 18.25;
  static const double _clockPeriodSeconds = 210;
  static const Offset _bodyCenter = Offset(21, 21);

  static const List<({double at, Offset look})> _thinkingKeys = [
    (at: 0.00, look: Offset(0.05, 0.05)),
    (at: 0.16, look: Offset(0.62, -0.62)),
    (at: 0.36, look: Offset(0.55, -0.50)),
    (at: 0.48, look: Offset(0.08, -0.78)),
    (at: 0.64, look: Offset(-0.62, -0.56)),
    (at: 0.82, look: Offset(-0.52, -0.42)),
    (at: 0.93, look: Offset(0.00, 0.12)),
    (at: 1.00, look: Offset(0.05, 0.05)),
  ];

  @override
  void paint(Canvas canvas, Size size) {
    final unit = size.shortestSide / _designSize;
    if (unit <= 0) return;
    canvas.save();
    canvas.scale(unit);

    final t = clock.value * _clockPeriodSeconds;
    final blend = Curves.easeOutCubic.transform(_clamp01(expression.value));
    final shape = _clamp01(morph.value);
    final fromFace = _faceFor(fromPhase, t, fromToolKind);
    final toFace = _faceFor(phase, t, toolKind);
    final face = _MiniPetFace.lerp(fromFace, toFace, blend);

    _drawFlash(canvas, face);
    _drawShadow(canvas, face);
    _drawBody(canvas, t, face, shape);
    _drawBadges(canvas, face, blend);
    _drawSparkles(canvas, face);

    canvas.restore();
  }

  @override
  bool shouldRepaint(MiniPetPainter oldDelegate) {
    return oldDelegate.palette.isDark != palette.isDark ||
        oldDelegate.palette.accentId != palette.accentId ||
        oldDelegate.palette.accent != palette.accent ||
        oldDelegate.fromPhase != fromPhase ||
        oldDelegate.phase != phase ||
        oldDelegate.fromToolKind != fromToolKind ||
        oldDelegate.toolKind != toolKind ||
        oldDelegate.morph != morph ||
        oldDelegate.expression != expression ||
        oldDelegate.reaction != reaction ||
        oldDelegate.clock != clock ||
        oldDelegate.reducedMotion != reducedMotion ||
        oldDelegate.outlineColor != outlineColor ||
        oldDelegate.dangerColor != dangerColor;
  }

  // ── 表情曲线 ────────────────────────────────────────────────────────
  _MiniPetFace _faceFor(MiniPetVisualPhase p, double t, MiniPetToolKind kind) {
    final rm = reducedMotion;
    switch (p) {
      case MiniPetVisualPhase.idle:
        final blink = _blinkAt(t, period: 4.2);
        final float = rm ? 0.0 : math.sin(t * _tau / 3.5);
        return _MiniPetFace(
          gaze: Offset(0.24 * math.sin(t * _tau / 4.2), 0.10 + 0.04 * math.sin(t * _tau / 3.5)),
          eyeWidth: 3.8,
          eyeHeight: 9.6 * blink,
          floatY: 0.45 * float,
          scale: rm ? 1.0 : 1.0 + 0.012 * math.sin(t * _tau / 2.1),
          tilt: -0.095 + (rm ? 0.0 : 0.012 * math.sin(t * _tau / 4.2)),
        );
      case MiniPetVisualPhase.thinking:
        final cycle = (t % 2.8) / 2.8;
        final gaze = _thinkingGaze(cycle);
        final blink = cycle < 0.9 ? 1.0 : 1.0 - 0.88 * math.sin(math.pi * (cycle - 0.9) / 0.1);
        return _MiniPetFace(
          gaze: gaze,
          eyeWidth: 3.9,
          eyeHeight: 10.0 * blink,
          orbit: 1.0,
          floatY: rm ? 0.0 : 0.85 * math.sin(t * _tau / 2.8),
          scale: rm ? 1.0 : 1.0 + 0.018 * math.sin(t * _tau / 1.4),
          tilt: rm ? 0.0 : -0.025 * math.sin(t * _tau / 2.8),
        );
      case MiniPetVisualPhase.thinkingExhausted:
        final cycle = (t % 3.8) / 3.8;
        final blink = _blinkAt(t + 0.7, period: 5.2);
        return _MiniPetFace(
          gaze: Offset(0.10 * math.sin(cycle * _tau), 0.52),
          eyeWidth: 4.4,
          eyeHeight: 4.2 * blink,
          floatY: rm ? 0.7 : 1.2 + 0.22 * math.sin(t * _tau / 3.8),
          scale: rm ? 1.0 : 0.985 + 0.006 * math.sin(t * _tau / 3.8),
          tilt: rm ? 0.055 : 0.055 + 0.018 * math.sin(t * _tau / 3.8),
        );
      case MiniPetVisualPhase.tool:
        final cycle = t * _tau / 1.4;
        final gaze = switch (kind) {
          MiniPetToolKind.phone => Offset(0.08 * math.sin(cycle), 0.56),
          MiniPetToolKind.search => Offset(0.58 * math.sin(cycle), 0.18),
          MiniPetToolKind.terminal => Offset(0.28 * math.sin(cycle * 2), 0.42),
          MiniPetToolKind.generic => Offset(0.18 * math.sin(cycle), 0.44),
        };
        return _MiniPetFace(
          gaze: gaze,
          eyeWidth: 5.2,
          eyeHeight: 4.4,
          scan: 1.0,
          toolBadge: 1.0,
          floatY: rm ? 0.0 : 0.28 * math.sin(cycle),
          scale: rm ? 1.0 : 1.0 + 0.008 * math.sin(cycle + 0.4),
          tilt: rm ? 0.0 : 0.03,
        );
      case MiniPetVisualPhase.toolFailed:
        final wobble = rm ? 0.0 : math.sin(t * _tau / 0.35);
        return _MiniPetFace(
          gaze: Offset.zero,
          eyeWidth: 3.8,
          eyeHeight: 9.0,
          worry: 1.0,
          errorBadge: 1.0,
          floatY: 0.45 * wobble,
          tilt: 0.035 * wobble,
        );
      case MiniPetVisualPhase.completed:
        final pop = math.sin(math.pi * _clamp01(reaction.value));
        return _MiniPetFace(
          gaze: const Offset(0.0, -0.05),
          eyeWidth: 3.8,
          eyeHeight: 9.6,
          smile: 1.0,
          sparkle: pop,
          flash: pop,
          floatY: rm ? 0.0 : -1.8 * pop,
          scale: rm ? 1.0 : 1.0 + 0.085 * pop,
          tilt: rm ? 0.0 : 0.03 * pop,
        );
    }
  }

  double _blinkAt(double seconds, {required double period}) {
    final cycle = (seconds % period) / period;
    const start = 0.955;
    if (cycle < start) return 1.0;
    final p = (cycle - start) / (1 - start);
    return 1.0 - 0.88 * math.sin(math.pi * p);
  }

  Offset _thinkingGaze(double cycle) {
    for (var i = 0; i < _thinkingKeys.length - 1; i++) {
      final a = _thinkingKeys[i];
      final b = _thinkingKeys[i + 1];
      if (cycle <= b.at) {
        final raw = ((cycle - a.at) / (b.at - a.at)).clamp(0.0, 1.0).toDouble();
        final eased = raw * raw * (3 - 2 * raw);
        return Offset.lerp(a.look, b.look, eased)!;
      }
    }
    return _thinkingKeys.last.look;
  }

  void _drawFlash(Canvas canvas, _MiniPetFace face) {
    final alpha = _clamp01(face.flash);
    if (alpha <= 0.01) return;
    final p = _clamp01(reaction.value);
    final radius = 18.8 + 1.4 * Curves.easeOutCubic.transform(p);
    canvas.drawCircle(
      _bodyCenter,
      radius,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.3
        ..color = palette.accent.withValues(alpha: 0.55 * alpha),
    );
  }

  // ── 本体：阴影、凝胶、高光、眼睛 ────────────────────────────────────
  void _drawShadow(Canvas canvas, _MiniPetFace face) {
    final lift = _clamp01(-face.floatY / 2.0);
    final width = (30.0 - 2.4 * lift) * face.scale;
    final rect = Rect.fromCenter(center: const Offset(21, 40.0), width: width, height: 3.6 - lift * 0.35);
    canvas.drawOval(
      rect,
      Paint()
        ..color = palette.shadow.withValues(alpha: (palette.isDark ? 0.46 : 0.28) * (1.0 - 0.28 * lift))
        ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 1.8),
    );
  }

  void _drawBody(Canvas canvas, double t, _MiniPetFace face, double shape) {
    final radius = _bodyHalf * (0.63 + 0.37 * shape);
    final bodyRect = Rect.fromCircle(center: Offset.zero, radius: _bodyHalf);
    final path = Path()..addRRect(RRect.fromRectAndRadius(bodyRect, Radius.circular(radius)));

    canvas.save();
    canvas.translate(_bodyCenter.dx, _bodyCenter.dy + face.floatY);
    canvas.rotate(face.tilt);
    canvas.scale(face.scale);

    canvas.drawPath(
      path,
      Paint()
        ..shader = LinearGradient(
          begin: const Alignment(-0.42, -0.52),
          end: const Alignment(0.55, 0.55),
          colors: [palette.a, palette.b, palette.c],
          stops: const [0.0, 0.55, 1.0],
        ).createShader(bodyRect),
    );

    canvas.save();
    canvas.clipPath(path);
    canvas.restore();

    canvas.drawPath(
      path,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 0.7
        ..color = outlineColor,
    );
    _drawEyes(canvas, face);
    canvas.restore();
  }

  void _drawEyes(Canvas canvas, _MiniPetFace face) {
    const sep = 6.0;
    const baseY = 0.4;
    final gx = face.gaze.dx * 2.5;
    final gy = face.gaze.dy * 2.1;

    final capsule = _clamp01(1.0 - math.max(face.smile, face.worry));
    if (capsule > 0.01) {
      final width = face.eyeWidth;
      final height = math.max(1.0, face.eyeHeight);
      final radius = Radius.circular(math.min(width, height) / 2);
      for (final ox in const [-sep, sep]) {
        final rrect = RRect.fromRectAndRadius(
          Rect.fromCenter(center: Offset(ox + gx, baseY + gy), width: width, height: height),
          radius,
        );
        if (palette.isDark) {
          canvas.drawRRect(
            rrect,
            Paint()
              ..color = palette.glow.withValues(alpha: 0.72 * capsule)
              ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 2.6),
          );
        }
        canvas.drawRRect(rrect, Paint()..color = palette.eye.withValues(alpha: capsule));
      }
    }

    if (face.smile > 0.01) {
      final alpha = _clamp01(face.smile);
      final path = Path()
        ..moveTo(-3.15, 1.3)
        ..quadraticBezierTo(0.0, -2.35, 3.15, 1.3);
      for (final ox in const [-sep, sep]) {
        canvas.save();
        canvas.translate(ox + gx * 0.35, baseY + gy * 0.25 + 0.2);
        if (palette.isDark) {
          canvas.drawPath(
            path,
            Paint()
              ..style = PaintingStyle.stroke
              ..strokeWidth = 2.0
              ..strokeCap = StrokeCap.round
              ..color = palette.glow.withValues(alpha: 0.7 * alpha)
              ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 2.6),
          );
        }
        canvas.drawPath(
          path,
          Paint()
            ..style = PaintingStyle.stroke
            ..strokeWidth = 2.0
            ..strokeCap = StrokeCap.round
            ..color = palette.eye.withValues(alpha: alpha),
        );
        canvas.restore();
      }
    }

    if (face.worry > 0.01) {
      final alpha = _clamp01(face.worry);
      final left = Path()
        ..moveTo(-2.25, -2.6)
        ..lineTo(1.85, 0.0)
        ..lineTo(-2.25, 2.6);
      final right = Path()
        ..moveTo(2.25, -2.6)
        ..lineTo(-1.85, 0.0)
        ..lineTo(2.25, 2.6);
      for (final entry in [(left, -sep), (right, sep)]) {
        canvas.save();
        canvas.translate(entry.$2 + gx * 0.2, baseY + gy * 0.2);
        canvas.drawPath(
          entry.$1,
          Paint()
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1.9
            ..strokeCap = StrokeCap.round
            ..strokeJoin = StrokeJoin.round
            ..color = palette.eye.withValues(alpha: alpha),
        );
        canvas.restore();
      }
    }
  }

  // ── 工具 / 错误徽标与完成星光 ───────────────────────────────────────
  void _drawBadges(Canvas canvas, _MiniPetFace face, double blend) {
    final badgeCenter = Offset(_bodyCenter.dx + 12.8, _bodyCenter.dy + face.floatY - 12.8);
    final toolAlpha = _clamp01(face.toolBadge);
    if (toolAlpha > 0.01) {
      final kindChanging =
          fromPhase == MiniPetVisualPhase.tool && phase == MiniPetVisualPhase.tool && fromToolKind != toolKind;
      if (kindChanging) {
        _drawToolBadge(canvas, badgeCenter, toolAlpha * (1.0 - blend), fromToolKind, scale: 0.82 + 0.18 * blend);
        _drawToolBadge(canvas, badgeCenter, toolAlpha * blend, toolKind, scale: 1.0 - 0.18 * (1.0 - blend));
      } else {
        final kind = fromPhase == MiniPetVisualPhase.tool && phase != MiniPetVisualPhase.tool ? fromToolKind : toolKind;
        _drawToolBadge(canvas, badgeCenter, toolAlpha, kind, scale: 0.72 + 0.28 * toolAlpha);
      }
    }
    final errorAlpha = _clamp01(face.errorBadge);
    if (errorAlpha > 0.01) {
      _drawErrorBadge(canvas, badgeCenter, errorAlpha);
    }
  }

  void _drawToolBadge(Canvas canvas, Offset center, double opacity, MiniPetToolKind kind, {double scale = 1.0}) {
    final alpha = _clamp01(opacity);
    if (alpha <= 0.01) return;
    canvas.save();
    canvas.translate(center.dx, center.dy);
    canvas.scale(scale);
    const radius = 5.35;
    canvas.drawCircle(Offset.zero, radius, Paint()..color = palette.eye.withValues(alpha: alpha));
    final ring = palette.isDark
        ? const Color(0xFF171B23).withValues(alpha: 0.7 * alpha)
        : Colors.white.withValues(alpha: 0.92 * alpha);
    canvas.drawCircle(
      Offset.zero,
      radius,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.1
        ..color = ring,
    );
    final foreground = (palette.isDark ? const Color(0xFF171B23) : Colors.white).withValues(alpha: alpha);
    final stroke = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.3
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round
      ..color = foreground;
    final fill = Paint()..color = foreground;
    switch (kind) {
      case MiniPetToolKind.phone:
        canvas.drawRRect(
          RRect.fromRectAndRadius(
            Rect.fromCenter(center: const Offset(0, -0.25), width: 4.1, height: 6.3),
            const Radius.circular(1.25),
          ),
          stroke,
        );
        canvas.drawCircle(const Offset(0, 1.95), 0.55, fill);
      case MiniPetToolKind.search:
        canvas.drawCircle(const Offset(-0.75, -0.75), 1.95, stroke);
        canvas.drawLine(
          const Offset(0.72, 0.72),
          const Offset(2.35, 2.35),
          Paint()
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1.55
            ..strokeCap = StrokeCap.round
            ..color = foreground,
        );
      case MiniPetToolKind.terminal:
        final chevron = Path()
          ..moveTo(-2.1, -1.6)
          ..lineTo(-0.35, 0.0)
          ..lineTo(-2.1, 1.6);
        canvas.drawPath(chevron, stroke);
        canvas.drawLine(const Offset(0.55, 1.55), const Offset(2.15, 1.55), stroke);
      case MiniPetToolKind.generic:
        final bolt = Path()
          ..moveTo(0.85, -3.55)
          ..lineTo(-1.95, 0.25)
          ..lineTo(-0.2, 0.25)
          ..lineTo(-0.85, 3.55)
          ..lineTo(1.95, -0.45)
          ..lineTo(0.2, -0.45)
          ..close();
        canvas.drawPath(bolt, fill);
    }
    canvas.restore();
  }

  void _drawErrorBadge(Canvas canvas, Offset center, double opacity) {
    final alpha = _clamp01(opacity);
    if (alpha <= 0.01) return;
    canvas.save();
    canvas.translate(center.dx, center.dy);
    canvas.scale(0.76 + 0.24 * alpha);
    const radius = 5.35;
    canvas.drawCircle(Offset.zero, radius, Paint()..color = dangerColor.withValues(alpha: alpha));
    final ring = palette.isDark
        ? const Color(0xFF171B23).withValues(alpha: 0.7 * alpha)
        : Colors.white.withValues(alpha: 0.92 * alpha);
    canvas.drawCircle(
      Offset.zero,
      radius,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.1
        ..color = ring,
    );
    final foreground = Colors.white.withValues(alpha: alpha);
    canvas.drawLine(
      const Offset(0.0, -2.5),
      const Offset(0.0, 0.45),
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.7
        ..strokeCap = StrokeCap.round
        ..color = foreground,
    );
    canvas.drawCircle(const Offset(0.0, 2.1), 0.86, Paint()..color = foreground);
    canvas.restore();
  }

  void _drawSparkles(Canvas canvas, _MiniPetFace face) {
    final strength = _clamp01(face.sparkle);
    if (strength <= 0.01) return;
    final color = palette.isDark ? Colors.white : palette.accent;
    final main = Offset(_bodyCenter.dx + 13.3, _bodyCenter.dy + face.floatY - 13.2);
    _drawStar(
      canvas,
      main,
      4.6 * strength,
      color.withValues(alpha: strength),
      rotation: -0.15 + 0.25 * (1.0 - strength),
    );
    _drawStar(canvas, main, 2.2 * strength, Colors.white.withValues(alpha: 0.85 * strength), rotation: 0.2);
    if (strength > 0.25) {
      final secondary = strength * strength;
      _drawStar(
        canvas,
        Offset(_bodyCenter.dx - 14.0, _bodyCenter.dy + face.floatY - 9.2),
        2.6 * secondary,
        color.withValues(alpha: secondary),
        rotation: 0.3,
      );
    }
  }

  void _drawStar(Canvas canvas, Offset center, double radius, Color color, {double rotation = 0.2}) {
    if (radius <= 0.05) return;
    final path = Path();
    for (var i = 0; i < 8; i++) {
      final angle = rotation + i * math.pi / 4;
      final r = i.isEven ? radius : radius * 0.28;
      final point = Offset(center.dx + math.cos(angle) * r, center.dy + math.sin(angle) * r);
      if (i == 0) {
        path.moveTo(point.dx, point.dy);
      } else {
        path.lineTo(point.dx, point.dy);
      }
    }
    path.close();
    canvas.drawPath(
      path,
      Paint()
        ..color = color
        ..isAntiAlias = true,
    );
  }
}
