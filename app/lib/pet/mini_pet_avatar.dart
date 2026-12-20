import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import 'pet_painter.dart';
import 'pet_theme.dart';

const double _miniPetSize = 63;
const double _turnPetSize = 60;

/// 头像组件的共享配置。
///
/// [MiniPetAvatar] 与 [TurnPetAvatar] 是并列的两个公开组件，共用同一套状态机，
/// 只在尺寸、key 前缀和徽标显示上不同。
abstract class _PetAvatarWidget extends StatefulWidget {
  const _PetAvatarWidget({super.key, required this.mood, this.toolName, this.toolSeed = 0});

  final PetMood mood;

  /// 正在运行（或刚刚失败）的工具名，用于决定右上角徽标类别。
  final String? toolName;

  /// 当前工具轮次的随机种子，变化时切到最新的工具动画而不闪跳。
  final int toolSeed;

  /// 本次转为 idle 是否播放一次完成轻跳。
  ///
  /// null 表示沿用旧行为：忙状态回到 idle 时自动庆祝。
  bool? get celebrate;

  /// 是否绘制工具 / 失败徽标；消息轮次头像不绘制徽标。
  bool get showBadges;

  double get size;

  String get keyPrefix;
}

/// 顶栏里 63×63 的蓝色小宠物。
///
/// 它复用统一绘制器（[buildMoodPose] / [lerpPetPose] / [buildAgentsMergePoseFrom]），
/// 状态机保证快速切换时不会闪跳：
/// - 当前状态已经开始的最小动作 / 形变（思考的 900ms 段落、工具 Flow 3 的膨胀 /
///   收缩回弹、完成轻跳、子弹起等）先自然播完；
/// - 然后形变到统一中间姿态（标准 260 圆 + 平视眼睛 y=156.5）；
/// - 最后从中间姿态平滑进入最新目标；期间到达的多个未开始目标只保留最新一个，
///   不会排队积压；
/// - 工具换 seed 时旧工具继续用旧 seed 与旧相位收尾，再经标准圆进入新 seed；
/// - 多子代理（agents）切到其他状态时先播完当前分身，再从当时的三球姿态播放
///   0.6s 合体；成功结束只轻跳一次，失败 / 停止不庆祝；
/// - 减少动画时直接停在目标状态的静帧（完成轻跳仍保留完成 key），后台 / 路由
///   隐藏时暂停计时，恢复后从原相位继续。
///
/// 根节点保持稳定的绘制子树，只用零尺寸标记 key
/// `hermes-mini-pet-${实际显示的情绪名}` 暴露语义状态，避免情绪切换重建
/// RepaintBoundary / CustomPaint 导致闪烁。
class MiniPetAvatar extends _PetAvatarWidget {
  const MiniPetAvatar({super.key, required super.mood, super.toolName, super.toolSeed = 0, this.celebrate});

  @override
  final bool? celebrate;

  @override
  bool get showBadges => true;

  @override
  double get size => _miniPetSize;

  @override
  String get keyPrefix => 'hermes-mini-pet-';

  @override
  State<MiniPetAvatar> createState() => _PetAvatarState<MiniPetAvatar>();
}

/// 消息轮次旁的 60×60 小宠物头像。
///
/// 与 [MiniPetAvatar] 共享 ticker、过渡、合体和生命周期逻辑，但不显示工具 /
/// 失败徽标；默认不自动播放完成轻跳，由消息轮次通过 [celebrate] 显式控制。
/// 根节点使用 `hermes-turn-pet-${实际显示的情绪名}` 暴露语义状态。
class TurnPetAvatar extends _PetAvatarWidget {
  const TurnPetAvatar({super.key, required super.mood, super.toolName, super.toolSeed = 0, this.celebrate = false});

  @override
  final bool celebrate;

  @override
  bool get showBadges => false;

  @override
  double get size => _turnPetSize;

  @override
  String get keyPrefix => 'hermes-turn-pet-';

  @override
  State<TurnPetAvatar> createState() => _PetAvatarState<TurnPetAvatar>();
}

class _AvatarGoal {
  const _AvatarGoal({
    required this.requestedMood,
    required this.playMood,
    required this.toolName,
    required this.toolSeed,
  });

  /// 外层请求的原始情绪（idle / thinking / tool ...）。
  final PetMood requestedMood;

  /// 实际要播放的目标情绪：成功回到 idle 时为一次 [PetMood.completed]。
  final PetMood playMood;

  final String? toolName;
  final int toolSeed;

  bool matches(PetMood mood, String? name, int seed) {
    if (playMood != mood) return false;
    if (mood != PetMood.tool) return true;
    return toolName == name && toolSeed == seed;
  }
}

enum _AvatarStage { playing, finishing, toNeutral, neutral, merge, intro }

class _PetAvatarState<T extends _PetAvatarWidget> extends State<T>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  static const double _mergeSeconds = 0.6;
  static const double _completionSeconds = 0.72;
  static const double _neutralSeconds = 0.15;
  static const double _neutralHoldSeconds = 0.03;
  static const double _introSeconds = 0.15;

  late final Ticker _ticker;
  Timer? _idleTimer;
  Duration? _lastTick;
  bool _routeActive = true;
  bool _appActive = true;
  bool _reduced = false;

  late _AvatarGoal _goal;
  late PetMood _shownMood;
  late PetMood _poseMood;
  late int _poseToolSeed;
  String? _poseToolName;

  _AvatarStage _stage = _AvatarStage.playing;
  double _phase = 0;
  double _stageElapsed = 0;
  double? _finishTarget;
  bool _exitIsTool = false;
  double _exitToolElapsed = 0;
  int _exitToolSeed = 0;
  PetPose? _exitPose;
  PetPose? _mergeStartPose;

  bool _isBusy(PetMood mood) =>
      mood == PetMood.thinking ||
      mood == PetMood.tool ||
      mood == PetMood.spin ||
      mood == PetMood.loading ||
      mood == PetMood.speaking ||
      mood == PetMood.listening;

  bool _shouldCelebrate(PetMood previous) {
    final explicit = widget.celebrate;
    if (explicit != null) return explicit;
    return _isBusy(previous) || previous == PetMood.agents;
  }

  bool get _visible => _routeActive && _appActive && mounted;

  PetPose _poseFor(PetMood mood, double elapsed, int toolSeed, {bool reduced = false}) =>
      buildMoodPose(mood, elapsed: elapsed, time: elapsed, reducedMotion: reduced, toolSeed: toolSeed);

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _shownMood = widget.mood;
    _poseMood = widget.mood;
    _poseToolSeed = widget.toolSeed;
    _poseToolName = widget.toolName;
    _goal = _AvatarGoal(
      requestedMood: widget.mood,
      playMood: widget.mood,
      toolName: widget.toolName,
      toolSeed: widget.toolSeed,
    );
    _ticker = createTicker(_onTick);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _appActive = state == AppLifecycleState.resumed;
    _syncTicker();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _routeActive = TickerMode.valuesOf(context).enabled;
    final reduced = MediaQuery.disableAnimationsOf(context);
    if (reduced != _reduced) {
      _reduced = reduced;
      if (_reduced) _snapToGoal();
    }
    _syncTicker();
  }

  @override
  void didUpdateWidget(covariant T oldWidget) {
    super.didUpdateWidget(oldWidget);
    final moodChanged = oldWidget.mood != widget.mood;
    final toolChanged =
        widget.mood == PetMood.tool &&
        oldWidget.mood == PetMood.tool &&
        (oldWidget.toolName != widget.toolName || oldWidget.toolSeed != widget.toolSeed);
    if (!moodChanged && !toolChanged) return;

    final celebrate = moodChanged && widget.mood == PetMood.idle && _shouldCelebrate(oldWidget.mood);
    final goal = _AvatarGoal(
      requestedMood: widget.mood,
      playMood: celebrate ? PetMood.completed : widget.mood,
      toolName: widget.toolName,
      toolSeed: widget.toolSeed,
    );
    _acceptGoal(goal);
  }

  void _acceptGoal(_AvatarGoal goal) {
    _goal = goal;
    if (_reduced) {
      _snapToGoal();
      return;
    }

    switch (_stage) {
      case _AvatarStage.merge:
        // 合体已经开始，先完整合到中性姿态，再衔接最新目标；期间只更新目标，
        // 不取消合体也不积压旧请求。
        return;
      case _AvatarStage.toNeutral:
      case _AvatarStage.neutral:
        _shownMood = goal.playMood;
        return;
      case _AvatarStage.intro:
        _shownMood = goal.playMood;
        return;
      case _AvatarStage.finishing:
        if (_poseMood != PetMood.agents) _shownMood = goal.playMood;
        return;
      case _AvatarStage.playing:
        break;
    }

    // 当前正在播放某个状态。先判断离开多子代理 / 完成轻跳 / 当前最小动作。
    if (_poseMood == PetMood.agents) {
      _shownMood = PetMood.agents;
      if (_phase < _mergeSeconds - 1e-6) {
        _stage = _AvatarStage.finishing;
        _finishTarget = _mergeSeconds;
        _syncTicker();
      } else {
        _beginMergeFromCurrent();
      }
      return;
    }

    _shownMood = goal.playMood;
    final finish = petMoodFinishTime(_poseMood, _phase, toolSeed: _poseToolSeed);
    if (finish != null && finish > _phase + 1e-6) {
      _stage = _AvatarStage.finishing;
      _finishTarget = finish;
      _syncTicker();
      return;
    }
    _beginNeutralExitFromCurrent();
  }

  void _snapToGoal() {
    _stage = _AvatarStage.playing;
    _stageElapsed = 0;
    _finishTarget = null;
    _exitPose = null;
    _mergeStartPose = null;
    _exitIsTool = false;
    _poseMood = _goal.playMood;
    _poseToolSeed = _goal.toolSeed;
    _poseToolName = _goal.toolName;
    _shownMood = _goal.playMood;
    _phase = 0;
    _syncTicker();
  }

  bool _isNeutralPose(PetPose pose) {
    if (pose.actors.length != 1) return false;
    if (pose.opacity < 0.999) return false;
    if (pose.spots.any((spot) => spot.opacity > 0.001)) return false;
    final actor = pose.actors.single;
    if (actor.bodyPath != null || actor.opacity < 0.999) return false;
    if (actor.wave >= 0 && actor.waveOpacity > 0.001) return false;
    if ((actor.center - const Offset(160, 160)).distance > 0.05) return false;
    if ((actor.width - 260).abs() > 0.05 || (actor.height - 260).abs() > 0.05) return false;
    if (actor.cornerRadius < 129.999 || actor.rotation.abs() > 1e-4) return false;
    if (actor.eyes.length != 2) return false;
    const expected = <Offset>[Offset(124, 156.5), Offset(194, 156.5)];
    for (var i = 0; i < 2; i++) {
      final eye = actor.eyes[i];
      if ((eye.center - expected[i]).distance > 0.05) return false;
      if ((eye.size.width - 30).abs() > 0.05 || (eye.size.height - 49).abs() > 0.05) return false;
      if (eye.rotation.abs() > 1e-4 || eye.smile > 1e-4 || eye.opacity < 0.999) return false;
    }
    return true;
  }

  void _beginNeutralExitFromCurrent() {
    if (_poseMood == PetMood.agents) {
      _beginMergeFromCurrent();
      return;
    }
    if (_poseMood == PetMood.tool) {
      _exitIsTool = true;
      _exitToolElapsed = _phase;
      _exitToolSeed = _poseToolSeed;
      _exitPose = null;
    } else {
      _exitIsTool = false;
      final pose = _poseFor(_poseMood, _phase, _poseToolSeed);
      if (_isNeutralPose(pose)) {
        // 已经处在统一中性姿态：无需重复停留，直接衔接目标。
        _startGoalFromNeutral();
        return;
      }
      _exitPose = pose;
    }
    _stage = _AvatarStage.toNeutral;
    _stageElapsed = 0;
    _syncTicker();
  }

  void _beginMergeFromCurrent() {
    _mergeStartPose = _poseFor(PetMood.agents, _phase, _poseToolSeed);
    _stage = _AvatarStage.merge;
    _stageElapsed = 0;
    _finishTarget = null;
    _shownMood = PetMood.agents;
    _syncTicker();
  }

  void _startGoalFromNeutral() {
    final goal = _goal;
    _poseMood = goal.playMood;
    _poseToolSeed = goal.toolSeed;
    _poseToolName = goal.toolName;
    _phase = 0;
    _stageElapsed = 0;
    _finishTarget = null;
    _exitPose = null;
    _mergeStartPose = null;
    _exitIsTool = false;
    _shownMood = goal.playMood;
    if (_reduced) {
      _stage = _AvatarStage.playing;
    } else if (_needsNeutralIntro(goal.playMood)) {
      _stage = _AvatarStage.intro;
    } else {
      _stage = _AvatarStage.playing;
    }
    _syncTicker();
  }

  bool _needsNeutralIntro(PetMood mood) {
    if (mood == PetMood.tool) return true;
    return petMoodNeedsNeutralIntro(mood);
  }

  void _syncTicker() {
    final visible = _visible;
    final isIdlePlaying = _stage == _AvatarStage.playing && _poseMood == PetMood.idle;
    final isCompletion = _stage == _AvatarStage.playing && _poseMood == PetMood.completed;

    if (visible && isIdlePlaying && !_reduced) {
      _idleTimer ??= Timer.periodic(const Duration(milliseconds: 50), (_) {
        if (!mounted || !_visible) return;
        if (_stage != _AvatarStage.playing || _poseMood != PetMood.idle || _reduced) {
          _syncTicker();
          return;
        }
        setState(() => _advance(0.05));
      });
    } else {
      _idleTimer?.cancel();
      _idleTimer = null;
    }

    final needsTick = visible && (_reduced ? isCompletion : !isIdlePlaying);
    if (needsTick) {
      if (!_ticker.isActive) {
        _lastTick = null;
        _ticker.start();
      }
    } else if (_ticker.isActive) {
      _ticker.stop();
      _lastTick = null;
    }
  }

  void _onTick(Duration elapsed) {
    final last = _lastTick ?? Duration.zero;
    _lastTick = elapsed;
    final dt = (elapsed - last).inMicroseconds / 1e6;
    if (dt <= 0 || !mounted) return;
    setState(() => _advance(dt));
  }

  void _advance(double dt) {
    var remaining = dt;
    var guard = 0;
    while (remaining > 1e-9 && guard++ < 12) {
      switch (_stage) {
        case _AvatarStage.playing:
          _phase += remaining;
          if (_poseMood == PetMood.completed && _phase >= _completionSeconds - 1e-9) {
            final consumed = _completionSeconds - (_phase - remaining);
            remaining -= consumed > 0 ? consumed : remaining;
            _phase = _completionSeconds;
            final settled = _goal.playMood == PetMood.completed ? _goal.requestedMood : _goal.playMood;
            _poseMood = settled;
            _poseToolSeed = _goal.toolSeed;
            _poseToolName = _goal.toolName;
            _shownMood = settled;
            _phase = 0;
            _goal = _AvatarGoal(
              requestedMood: _goal.requestedMood,
              playMood: settled,
              toolName: _goal.toolName,
              toolSeed: _goal.toolSeed,
            );
            _syncTicker();
            continue;
          }
          return;
        case _AvatarStage.finishing:
          final target = _finishTarget;
          if (target == null) return;
          final previous = _phase;
          _phase += remaining;
          if (_phase >= target - 1e-9) {
            final consumed = target - previous;
            _phase = target;
            _finishTarget = null;
            remaining -= consumed > 0 ? consumed : 0;
            if (_poseMood == PetMood.agents) {
              if (_goal.playMood == PetMood.agents) {
                _stage = _AvatarStage.playing;
                _shownMood = PetMood.agents;
                _syncTicker();
                continue;
              }
              _beginMergeFromCurrent();
            } else {
              _beginNeutralExitFromCurrent();
            }
            continue;
          }
          return;
        case _AvatarStage.toNeutral:
          final previous = _stageElapsed;
          _stageElapsed += remaining;
          if (_stageElapsed >= _neutralSeconds - 1e-9) {
            final consumed = _neutralSeconds - previous;
            _stageElapsed = _neutralSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            _poseMood = PetMood.idle;
            _phase = 0;
            _stage = _AvatarStage.neutral;
            _stageElapsed = 0;
            _syncTicker();
            continue;
          }
          return;
        case _AvatarStage.neutral:
          final previous = _stageElapsed;
          _stageElapsed += remaining;
          if (_stageElapsed >= _neutralHoldSeconds - 1e-9) {
            final consumed = _neutralHoldSeconds - previous;
            remaining -= consumed > 0 ? consumed : 0;
            _stageElapsed = 0;
            _startGoalFromNeutral();
            continue;
          }
          return;
        case _AvatarStage.merge:
          final previous = _stageElapsed;
          _stageElapsed += remaining;
          if (_stageElapsed >= _mergeSeconds - 1e-9) {
            final consumed = _mergeSeconds - previous;
            _stageElapsed = _mergeSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            _poseMood = PetMood.idle;
            _phase = 0;
            _startGoalFromNeutral();
            continue;
          }
          return;
        case _AvatarStage.intro:
          final previous = _stageElapsed;
          _stageElapsed += remaining;
          if (_stageElapsed >= _introSeconds - 1e-9) {
            final consumed = _introSeconds - previous;
            _stageElapsed = _introSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            final goal = _goal;
            if (goal.matches(_poseMood, _poseToolName, _poseToolSeed)) {
              _stage = _AvatarStage.playing;
              _phase = 0;
              _shownMood = goal.playMood;
              _syncTicker();
              continue;
            }
            _beginNeutralExitFromCurrent();
            continue;
          }
          return;
      }
    }
  }

  PetPose _currentPose() {
    if (_stage == _AvatarStage.neutral) return buildPetNeutralPose();
    if (_stage == _AvatarStage.merge) {
      final start = _mergeStartPose ?? buildPetNeutralPose();
      final p = (_stageElapsed / _mergeSeconds).clamp(0.0, 1.0).toDouble();
      return buildAgentsMergePoseFrom(start, Curves.easeInOut.transform(p));
    }
    if (_stage == _AvatarStage.toNeutral) {
      final p = (_stageElapsed / _neutralSeconds).clamp(0.0, 1.0).toDouble();
      final eased = Curves.easeInOut.transform(p);
      if (_exitIsTool) {
        return buildMoodPose(PetMood.tool, elapsed: _exitToolElapsed, toolSeed: _exitToolSeed, toolRetraction: eased);
      }
      return lerpPetPose(_exitPose ?? buildPetNeutralPose(), buildPetNeutralPose(), eased);
    }
    if (_stage == _AvatarStage.intro) {
      final p = (_stageElapsed / _introSeconds).clamp(0.0, 1.0).toDouble();
      final eased = Curves.easeInOut.transform(p);
      if (_poseMood == PetMood.tool) {
        return buildMoodPose(PetMood.tool, elapsed: 0, toolSeed: _poseToolSeed, toolRetraction: 1 - eased);
      }
      final target = buildMoodPose(_poseMood, elapsed: 0, time: 0, toolSeed: _poseToolSeed);
      return lerpPetPose(buildPetNeutralPose(), target, eased);
    }
    return buildMoodPose(
      _poseMood,
      elapsed: _reduced ? 0 : _phase,
      time: _reduced ? 0 : _phase,
      reducedMotion: _reduced,
      toolSeed: _poseToolSeed,
    );
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _idleTimer?.cancel();
    _ticker.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final size = widget.size;
    final showTool = widget.showBadges && _shownMood == PetMood.tool;
    final failed = widget.showBadges && _shownMood == PetMood.alert && widget.toolName != null;
    return SizedBox.square(
      dimension: size,
      child: Stack(
        fit: StackFit.expand,
        children: [
          Semantics(
            label: 'Hermes 小助手，${_shownMood.zh}',
            image: true,
            child: RepaintBoundary(
              child: CustomPaint(
                size: Size.square(size),
                painter: MiniPetPainter(
                  pose: _currentPose(),
                  toolKind: miniPetToolKindFor(widget.toolName),
                  showToolBadge: showTool,
                  failedBadge: failed,
                ),
              ),
            ),
          ),
          // 零尺寸语义标记，只用于状态 key；不参与绘制，避免切换状态时重建绘制子树。
          Positioned(
            left: 0,
            top: 0,
            width: 0,
            height: 0,
            child: SizedBox.shrink(key: ValueKey('${widget.keyPrefix}${_shownMood.name}')),
          ),
        ],
      ),
    );
  }
}

/// 顶栏小宠物绘制器：主体直接调用统一姿态绘制，再叠加右上角工具 / 失败徽标。
class MiniPetPainter extends CustomPainter {
  const MiniPetPainter({
    required this.pose,
    required this.toolKind,
    required this.showToolBadge,
    required this.failedBadge,
  });

  final PetPose pose;
  final MiniPetToolKind toolKind;
  final bool showToolBadge;
  final bool failedBadge;

  @override
  void paint(Canvas canvas, Size size) {
    paintPetPoseInSize(canvas, size, pose);
    if (failedBadge || showToolBadge) {
      // 徽标坐标按旧 42dp 基准设计，随头像尺寸等比放大，避免放大后徽标过小。
      final side = size.shortestSide;
      if (side > 0) {
        canvas.save();
        canvas.scale(side / 42.0);
        if (failedBadge) {
          _paintFailedBadge(canvas);
        } else {
          _paintToolBadge(canvas);
        }
        canvas.restore();
      }
    }
  }

  void _paintBadgeBase(Canvas canvas, Color color) {
    final center = const Offset(33, 9);
    canvas.drawCircle(center, 7.0, Paint()..color = Colors.white.withValues(alpha: 0.92));
    canvas.drawCircle(center, 6.0, Paint()..color = color);
  }

  void _paintToolBadge(Canvas canvas) {
    _paintBadgeBase(canvas, PetColors.spark);
    canvas.save();
    canvas.translate(33, 9);
    final stroke = Paint()
      ..color = PetColors.badgeInk
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.35
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round;
    final fill = Paint()..color = PetColors.badgeInk;
    switch (toolKind) {
      case MiniPetToolKind.phone:
        final rect = RRect.fromRectAndRadius(
          Rect.fromCenter(center: Offset.zero, width: 4.2, height: 7.2),
          const Radius.circular(1.3),
        );
        canvas.drawRRect(rect, stroke);
        canvas.drawCircle(const Offset(0, 2.2), 0.55, fill);
      case MiniPetToolKind.search:
        canvas.drawCircle(const Offset(-1.0, -1.0), 2.4, stroke);
        canvas.drawLine(const Offset(0.9, 0.9), const Offset(3.0, 3.0), stroke);
      case MiniPetToolKind.terminal:
        final path = Path()
          ..moveTo(-3.0, -2.0)
          ..lineTo(-1.0, 0)
          ..lineTo(-3.0, 2.0);
        canvas.drawPath(path, stroke);
        canvas.drawLine(const Offset(0.4, 2.2), const Offset(3.0, 2.2), stroke);
      case MiniPetToolKind.generic:
        final bolt = Path()
          ..moveTo(0.8, -3.8)
          ..lineTo(-2.6, 0.6)
          ..lineTo(-0.3, 0.6)
          ..lineTo(-0.8, 3.8)
          ..lineTo(2.6, -0.8)
          ..lineTo(0.3, -0.8)
          ..close();
        canvas.drawPath(bolt, fill);
    }
    canvas.restore();
  }

  void _paintFailedBadge(Canvas canvas) {
    _paintBadgeBase(canvas, PetColors.danger);
    canvas.save();
    canvas.translate(33, 9);
    final stroke = Paint()
      ..color = Colors.white
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.7
      ..strokeCap = StrokeCap.round;
    canvas.drawLine(const Offset(-2.3, -2.3), const Offset(2.3, 2.3), stroke);
    canvas.drawLine(const Offset(2.3, -2.3), const Offset(-2.3, 2.3), stroke);
    canvas.restore();
  }

  @override
  bool shouldRepaint(MiniPetPainter oldDelegate) =>
      oldDelegate.pose != pose ||
      oldDelegate.toolKind != toolKind ||
      oldDelegate.showToolBadge != showToolBadge ||
      oldDelegate.failedBadge != failedBadge;
}
