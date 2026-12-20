import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import 'pet_painter.dart';
import 'pet_theme.dart';

const double _miniPetSize = 42;
const double _turnPetSize = 40;

/// 头像组件的共享配置。
///
/// [MiniPetAvatar] 与 [TurnPetAvatar] 是并列的两个公开组件，共用同一套状态机，
/// 只在尺寸、key 前缀和徽标显示上不同。
abstract class _PetAvatarWidget extends StatefulWidget {
  const _PetAvatarWidget({super.key, required this.mood, this.toolName, this.toolSeed = 0});

  final PetMood mood;

  /// 正在运行（或刚刚失败）的工具名，用于决定右上角徽标类别。
  final String? toolName;

  /// 当前工具轮次的随机种子，变化时重置工具动画。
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

/// 顶栏里 42×42 的蓝色小宠物。
///
/// 它复用统一绘制器（[buildMoodPose] / [buildAgentsMergePose]），只在状态机层面
/// 多做几件事：
/// - 忙（思考 / 工具 / 加载 / 说话 / 倾听）转回 idle 时，默认自动播放一次完成轻跳；
///   显式传入 [celebrate] 时以外部判断为准，后续重建传 false 不会取消已开始的轻跳；
/// - 出错（alert）回到 idle 默认不庆祝，失败工具显示红色失败徽标；
/// - 多子代理（agents）切到其他状态时先播放三球合体，合体结束后再切到目标状态；
/// - 工具结束先用约 150ms 平滑收回圆形，再进入目标状态（进入 agents 优先）。
///
/// 根节点使用 `ValueKey('hermes-mini-pet-${实际显示的情绪名}')`，完成动画期间为
/// `hermes-mini-pet-completed`，合体动画期间保持 `hermes-mini-pet-agents`。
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

/// 消息轮次旁的 40×40 小宠物头像。
///
/// 与 [MiniPetAvatar] 共享 ticker、合体、工具收回和生命周期逻辑，但不显示工具 /
/// 失败徽标；默认不自动播放完成轻跳，由消息轮次通过 [celebrate] 显式控制。
/// 根节点使用 `ValueKey('hermes-turn-pet-${实际显示的情绪名}')`。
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

class _PetAvatarState<T extends _PetAvatarWidget> extends State<T>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  static const double _mergeSeconds = 0.6;
  static const double _completionSeconds = 0.72;
  static const double _toolExitSeconds = 0.15;

  late final Ticker _ticker;
  Timer? _idleTimer;
  Duration _lastTick = Duration.zero;
  bool _routeActive = true;
  bool _appActive = true;
  bool _reduced = false;

  late PetMood _shownMood;
  double _phaseClock = 0;

  bool _inMerge = false;
  bool _mergeCelebrate = false;
  bool _inCompletion = false;
  ({double elapsed, int seed})? _toolExit;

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

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _shownMood = widget.mood;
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
    _reduced = MediaQuery.disableAnimationsOf(context);
    if (_reduced) _toolExit = null;
    _syncTicker();
  }

  @override
  void didUpdateWidget(covariant T oldWidget) {
    super.didUpdateWidget(oldWidget);
    final previous = oldWidget.mood;
    final next = widget.mood;
    if (previous == next) {
      // 同一工具状态换了工具名或 seed：重置工具动画，但不打断已开始的完成轻跳。
      if (!_inMerge &&
          !_inCompletion &&
          _shownMood == PetMood.tool &&
          (oldWidget.toolName != widget.toolName || oldWidget.toolSeed != widget.toolSeed)) {
        _phaseClock = 0;
        _syncTicker();
      }
      return;
    }

    // 合体期间只更新目标；新一批子代理出现时立即取消合体。
    if (_inMerge && next != PetMood.agents) {
      _mergeCelebrate = next == PetMood.idle && _shouldCelebrate(previous);
      return;
    }

    final leavingAgents = previous == PetMood.agents && next != PetMood.agents;
    if (leavingAgents && !_reduced) {
      _inMerge = true;
      _mergeCelebrate = next == PetMood.idle && _shouldCelebrate(previous);
      _inCompletion = false;
      _toolExit = null;
      _phaseClock = 0;
      _syncTicker();
      return;
    }
    if (_inMerge) _inMerge = false;

    // 工具结束时先捕捉当前工具姿态，接下来 150ms 向目标姿态收回圆形。
    // 目标是 agents 时让位给子代理进入动画，不播放工具收回过渡。
    _toolExit = previous == PetMood.tool && next != PetMood.agents && !_reduced
        ? (elapsed: _phaseClock, seed: oldWidget.toolSeed)
        : null;

    final celebrate = next == PetMood.idle && _shouldCelebrate(previous);
    _inCompletion = celebrate;
    _shownMood = celebrate ? PetMood.completed : next;
    _mergeCelebrate = false;
    _phaseClock = 0;
    _syncTicker();
  }

  void _syncTicker() {
    // 待机只在需要重绘时唤醒，避免在高刷屏上持续请求每一帧。
    final visible = _routeActive && _appActive;
    final idle = _shownMood == PetMood.idle && _toolExit == null;
    if (visible && idle && !_reduced) {
      _idleTimer ??= Timer.periodic(const Duration(milliseconds: 50), (_) {
        setState(() => _phaseClock += 0.05);
      });
    } else {
      _idleTimer?.cancel();
      _idleTimer = null;
    }
    final needsTick = visible && (_inMerge || _inCompletion || (!idle && !_reduced));
    if (needsTick) {
      if (!_ticker.isActive) {
        _lastTick = Duration.zero;
        _ticker.start();
      }
    } else if (_ticker.isActive) {
      _ticker.stop();
      _lastTick = Duration.zero;
    }
  }

  void _onTick(Duration elapsed) {
    final dt = (elapsed - _lastTick).inMicroseconds / 1e6;
    _lastTick = elapsed;
    if (dt <= 0) return;

    _phaseClock += dt;
    if (_inMerge && _phaseClock >= _mergeSeconds) {
      _inMerge = false;
      final target = widget.mood;
      final celebrate = target == PetMood.idle && _mergeCelebrate;
      _mergeCelebrate = false;
      _inCompletion = celebrate;
      _shownMood = celebrate ? PetMood.completed : target;
      _toolExit = null;
      _phaseClock = 0;
      _syncTicker();
    } else if (_inCompletion && _phaseClock >= _completionSeconds) {
      _inCompletion = false;
      _shownMood = widget.mood;
      _toolExit = null;
      _phaseClock = 0;
      _syncTicker();
    } else {
      if (_toolExit != null && _phaseClock >= _toolExitSeconds) {
        _toolExit = null;
        _phaseClock -= _toolExitSeconds;
        _syncTicker();
      }
      if (_reduced) return;
    }
    setState(() {});
  }

  PetPose _currentPose() {
    if (_inMerge) {
      return buildAgentsMergePose(_reduced ? 1 : (_phaseClock / _mergeSeconds).clamp(0.0, 1.0));
    }
    if (_toolExit case final exit?) {
      return buildMoodPose(
        PetMood.tool,
        elapsed: exit.elapsed,
        toolSeed: exit.seed,
        toolRetraction: Curves.easeInOut.transform(_phaseClock / _toolExitSeconds),
      );
    }
    return buildMoodPose(
      _shownMood,
      elapsed: _reduced ? 0 : _phaseClock,
      time: _phaseClock,
      reducedMotion: _reduced,
      toolSeed: widget.toolSeed,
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
      key: ValueKey('${widget.keyPrefix}${_shownMood.name}'),
      dimension: size,
      child: Semantics(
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
    if (failedBadge) {
      _paintFailedBadge(canvas);
    } else if (showToolBadge) {
      _paintToolBadge(canvas);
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
