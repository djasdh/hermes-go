import 'dart:math' as math;

import 'package:flutter/animation.dart';
import 'package:flutter/foundation.dart';

import 'pet_painter.dart';
import 'pet_theme.dart';

enum _ControllerVisualStage { playing, finishing, toNeutral, neutral, intro, merge }

/// 蓝色吉祥物的状态机与交互物理。
///
/// 控制器不依赖 [BuildContext]，所有动画都由 [tick] 推进，方便在测试里逐帧
/// 驱动。绘制器直接读取这里的时间、视线偏移、拖拽拉伸等量，不需要额外拷贝。
///
/// 公开接口保持精简：
/// - [PetController] 无参构造；
/// - [setAmbient] 写入父级环境状态（聊天 / Live），null 表示回到待机；
/// - [flashMood] 短暂播放一个动作；
/// - [dispose] 释放监听。
class PetController extends ChangeNotifier {
  PetController();

  /// 设计画布固定为 320×320 的正方形。
  static const double designSize = 320;

  /// 长时间无交互后进入休眠闭眼。
  static const Duration idleSleepDelay = Duration(seconds: 45);

  /// 从休眠醒来时先播放唤醒动画的时长。
  static const double wakeSeconds = 0.9;

  /// 多子代理合体动画时长（秒）。
  static const double mergeSeconds = 0.6;

  /// 减少动画开关，由 [PetView] 从系统 MediaQuery 写入。
  bool reducedMotion = false;

  // ── 状态机 ────────────────────────────────────────────────────────
  PetMood? _ambient;
  PetMood? _transient;
  double _transientLeft = 0;
  bool _sleeping = false;
  double _idleElapsed = 0;
  double _moodElapsed = 0;

  bool _merging = false;
  double _mergeElapsed = 0;

  /// 环境状态（不含短暂 flash），null 等价于待机。
  PetMood? get ambient => _ambient;

  /// 当前实际显示的情绪：短暂动作优先，其次休眠，最后是环境状态 / 待机。
  PetMood get mood {
    final transient = _transient;
    if (transient != null) return transient;
    if (_sleeping) return PetMood.sleeping;
    return _ambient ?? PetMood.idle;
  }

  /// 当前情绪已经播放的时间（秒），用于 keyframes 循环。
  double get moodElapsed => _moodElapsed;

  /// 短暂动作剩余时间，测试与调试用。
  double get transientRemaining => _transient != null ? math.max(0, _transientLeft) : 0;

  bool get isTransient => _transient != null;
  bool get isSleeping => _sleeping;

  /// 是否正处于「多子代理 → 其他状态」的合体过渡。
  bool get merging => _merging;

  /// 合体进度 0..1。
  double get mergeProgress => (_mergeElapsed / mergeSeconds).clamp(0.0, 1.0).toDouble();

  /// 正向播放的驱动时间（秒）。
  double time = 0;

  // ── 视线跟随 ──────────────────────────────────────────────────────
  double lookX = 0;
  double lookY = 0;
  bool pointerActive = false;
  Offset _lookTarget = Offset.zero;
  double _pointerHold = 0;

  // ── 拖拽 / 拉伸回弹 ───────────────────────────────────────────────
  bool dragging = false;
  Offset dragOffset = Offset.zero;
  Offset dragVelocity = Offset.zero;
  Offset _dragTarget = Offset.zero;
  Offset _dragAnchor = Offset.zero;

  /// 拉伸弹簧：1 为设计稿最大拉伸（230×290），负值表示回弹压缩。
  double dragStretch = 0;
  double _stretchTarget = 0;
  double _stretchVelocity = 0;

  /// 拉伸轴方向（弧度），让身体长轴沿拖拽方向。
  double dragAngle = 0;

  // ── 视觉过渡（经过统一中性姿态）─────────────────────────────────
  PetMood _vMood = PetMood.idle;
  PetMood _vGoal = PetMood.idle;
  double _vPhase = 0;
  _ControllerVisualStage _vStage = _ControllerVisualStage.playing;
  double _vStageElapsed = 0;
  double? _vFinishTarget;
  PetPose? _vExitPose;
  PetPose? _vMergeStartPose;

  static const double _neutralSeconds = 0.15;
  static const double _neutralHoldSeconds = 0.03;
  static const double _introSeconds = 0.15;

  bool get dragActive =>
      dragging || dragOffset.distance > 0.25 || dragVelocity.distance > 1 || dragStretch.abs() > 0.012;

  /// 是否应该用 60fps 驱动（待机 / 休眠用 20fps）。
  bool get needsFullRate =>
      _transient != null ||
      (_ambient != null && _ambient != PetMood.idle) ||
      _merging ||
      dragging ||
      dragActive ||
      _vStage != _ControllerVisualStage.playing ||
      _vMood != PetMood.idle;

  /// 写入父级环境状态；null 或 [PetMood.idle] 表示回到普通待机。
  ///
  /// 环境态一旦变化就立即中断之前的短暂动作（goodbye / wake / completed 等），
  /// 避免重新打开 Live 等场景时仍被上一段淡出或唤醒残影覆盖。首次唤醒由外层按需
  /// 调用 [flashMood]`(PetMood.wake, 0.9)` 来编排。
  void setAmbient(PetMood? next) {
    final normalized = next == PetMood.idle ? null : next;
    final previous = _ambient;
    if (previous == normalized) return;

    final wasAgents = previous == PetMood.agents;
    final visualBefore = visualPose();

    _ambient = normalized;
    _idleElapsed = 0;
    _transient = null;
    _transientLeft = 0;

    if (normalized != null) {
      _sleeping = false;
    }

    if (wasAgents && normalized != PetMood.agents) {
      // 离开多子代理：先播放三球合体，合体完成后再进入目标状态。
      _merging = true;
      _mergeElapsed = 0;
      if (!reducedMotion) {
        _vMergeStartPose = visualBefore;
        _vStage = _ControllerVisualStage.merge;
        _vStageElapsed = 0;
        _vFinishTarget = null;
        _vExitPose = null;
      }
    } else {
      _merging = false;
      _mergeElapsed = 0;
    }

    _moodElapsed = 0;
    _syncVisualTarget();
    notifyListeners();
  }

  /// 短暂播放一个动作，[seconds] 秒后回到环境状态。
  void flashMood(PetMood next, double seconds) {
    if (seconds <= 0) return;
    _transient = next;
    _transientLeft = seconds;
    _sleeping = false;
    _idleElapsed = 0;
    // 显式动作优先于合体过渡，避免聊天页同时调用 setAmbient + flashMood 时被吞掉。
    _merging = false;
    _mergeElapsed = 0;
    _moodElapsed = 0;
    _syncVisualTarget(force: true);
    notifyListeners();
  }

  /// 由 [PetView] 写入系统「减少动画」偏好。
  void setReducedMotion(bool value) {
    if (reducedMotion == value) return;
    reducedMotion = value;
    if (reducedMotion) {
      _snapVisual(mood);
    } else {
      _vGoal = mood;
      _vStage = _ControllerVisualStage.playing;
      _vMood = mood;
      _vPhase = 0;
    }
    notifyListeners();
  }

  void _wakeIfSleeping() {
    _idleElapsed = 0;
    if (!_sleeping) return;
    _sleeping = false;
    _transient = PetMood.wake;
    _transientLeft = wakeSeconds;
    _moodElapsed = 0;
    _syncVisualTarget(force: true);
  }

  // ── 指针跟随 ──────────────────────────────────────────────────────
  /// 把组件局部坐标换算到 320×320 设计坐标（居中缩放）。
  static Offset toDesign(Offset local, Size size) {
    final side = math.min(size.width, size.height);
    if (side <= 0) return const Offset(160, 160);
    final scale = side / designSize;
    final ox = (size.width - side) / 2;
    final oy = (size.height - side) / 2;
    return Offset((local.dx - ox) / scale, (local.dy - oy) / scale);
  }

  /// 鼠标悬停 / 触摸时更新视线目标。
  void hover(Offset local, Size size, {bool touch = false}) {
    final wasSleeping = _sleeping;
    _wakeIfSleeping();
    final p = toDesign(local, size);
    final dx = p.dx - 160;
    final dy = p.dy - 160;
    _lookTarget = Offset((dx / 150).clamp(-1.0, 1.0).toDouble(), (dy / 150).clamp(-1.0, 1.0).toDouble());
    pointerActive = true;
    _pointerHold = touch ? 2.4 : double.infinity;
    if (wasSleeping) notifyListeners();
  }

  void pointerExit() {
    pointerActive = false;
    _lookTarget = Offset.zero;
    _pointerHold = 0;
  }

  // ── 拖拽 ──────────────────────────────────────────────────────────
  void beginDrag(Offset local, Size size) {
    _wakeIfSleeping();
    dragging = true;
    _idleElapsed = 0;
    final p = toDesign(local, size);
    _dragAnchor = p - dragOffset;
    _dragTarget = dragOffset;
    pointerActive = false;
  }

  void dragTo(Offset local, Size size) {
    if (!dragging) return;
    final p = toDesign(local, size);
    final raw = p - _dragAnchor;
    final clamped = Offset(raw.dx.clamp(-62.0, 62.0).toDouble(), raw.dy.clamp(-56.0, 56.0).toDouble());
    _dragTarget = clamped;
    if (raw.distance > 2) {
      dragAngle = math.atan2(raw.dy, raw.dx) - math.pi / 2;
    }
    _stretchTarget = (clamped.distance / 58).clamp(0.0, 1.0).toDouble();
    _idleElapsed = 0;
  }

  void endDrag() {
    if (!dragging) return;
    dragging = false;
    _dragTarget = Offset.zero;
    _stretchTarget = 0;
    _idleElapsed = 0;
    // 松手瞬间带一点回弹速度，形成拉伸后的柔软回弹。
    _stretchVelocity += 1.6;
  }

  // ── 手势动作 ──────────────────────────────────────────────────────
  /// 单击：被戳压缩再回弹。
  void poke() {
    flashMood(PetMood.poked, 1.3);
  }

  /// 双击：开心庆祝（笑眼 + 黄色圆点）。
  void celebrate() {
    flashMood(PetMood.happy, 1.6);
  }

  // ── 每帧推进 ──────────────────────────────────────────────────────
  void tick(double dt) {
    dt = dt.clamp(0.0, 0.06).toDouble();
    if (dt <= 0) return;
    time += dt;

    // 短暂动作倒计时。
    if (_transient != null) {
      _transientLeft -= dt;
      if (_transientLeft <= 0) {
        _transient = null;
        _transientLeft = 0;
        _moodElapsed = 0;
      }
    }

    // 合体过渡。
    if (_merging) {
      _mergeElapsed += dt;
      if (_mergeElapsed >= mergeSeconds) {
        _merging = false;
        _mergeElapsed = mergeSeconds;
        _moodElapsed = 0;
      }
    }

    _moodElapsed += dt;

    // 长闲置进入休眠：只在真正待机、无短暂动作、无拖拽 / 合体时累计。
    final idleLike = (_ambient == null || _ambient == PetMood.idle) && _transient == null && !_merging && !dragging;
    if (idleLike && !_sleeping) {
      _idleElapsed += dt;
      if (_idleElapsed >= idleSleepDelay.inMilliseconds / 1000.0) {
        _sleeping = true;
        _idleElapsed = 0;
        _moodElapsed = 0;
      }
    } else if (!idleLike) {
      _idleElapsed = 0;
    }

    // 触摸后视线保持 2.4s，然后自己收回。
    if (pointerActive && _pointerHold.isFinite) {
      _pointerHold -= dt;
      if (_pointerHold <= 0) {
        pointerActive = false;
        _lookTarget = Offset.zero;
        _pointerHold = 0;
      }
    }
    final lk = 1 - math.exp(-dt * 9);
    lookX += ((pointerActive ? _lookTarget.dx : 0) - lookX) * lk;
    lookY += ((pointerActive ? _lookTarget.dy : 0) - lookY) * lk;

    _stepDrag(dt);
    _syncVisualTarget();
    _advanceVisual(dt);
    notifyListeners();
  }

  PetPose visualPose() => _visualPose();

  void _snapVisual(PetMood target) {
    _vStage = _ControllerVisualStage.playing;
    _vMood = target;
    _vGoal = target;
    _vPhase = 0;
    _vStageElapsed = 0;
    _vFinishTarget = null;
    _vExitPose = null;
    _vMergeStartPose = null;
  }

  void _syncVisualTarget({bool force = false}) {
    final target = mood;
    if (reducedMotion) {
      if (force || _vStage != _ControllerVisualStage.playing || _vMood != target) _snapVisual(target);
      return;
    }
    if (_vStage == _ControllerVisualStage.merge) {
      _vGoal = target;
      return;
    }
    if (!force && _vGoal == target) return;
    _vGoal = target;
    if (_vStage != _ControllerVisualStage.playing) return;
    if (_vMood == target && !force) return;
    if (force && _vMood == target) {
      _vPhase = 0;
      return;
    }
    if (_vMood == PetMood.agents) {
      final start = _visualPose();
      _vMergeStartPose = start;
      _vStage = _ControllerVisualStage.merge;
      _vStageElapsed = 0;
      _vFinishTarget = null;
      _vExitPose = null;
      return;
    }
    final finish = petMoodFinishTime(_vMood, _vPhase);
    if (finish != null && finish > _vPhase + 1e-6) {
      _vStage = _ControllerVisualStage.finishing;
      _vFinishTarget = finish;
      return;
    }
    _beginVisualExit();
  }

  void _beginVisualExit() {
    final pose = _visualPose();
    if (_isNeutralPose(pose)) {
      _startVisualFromNeutral();
      return;
    }
    _vExitPose = pose;
    _vStage = _ControllerVisualStage.toNeutral;
    _vStageElapsed = 0;
  }

  bool _isNeutralPose(PetPose pose) {
    if (pose.actors.length != 1 || pose.opacity < 0.999 || pose.spots.any((s) => s.opacity > 0.001)) return false;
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

  void _startVisualFromNeutral() {
    final target = mood;
    _vGoal = target;
    _vMood = target;
    _vPhase = 0;
    _vStageElapsed = 0;
    _vFinishTarget = null;
    _vExitPose = null;
    _vMergeStartPose = null;
    if (!reducedMotion && (target == PetMood.tool || petMoodNeedsNeutralIntro(target))) {
      _vStage = _ControllerVisualStage.intro;
    } else {
      _vStage = _ControllerVisualStage.playing;
    }
  }

  void _advanceVisual(double dt) {
    var remaining = dt;
    var guard = 0;
    while (remaining > 1e-9 && guard++ < 12) {
      switch (_vStage) {
        case _ControllerVisualStage.playing:
          _vPhase += remaining;
          return;
        case _ControllerVisualStage.finishing:
          final target = _vFinishTarget;
          if (target == null) return;
          final previous = _vPhase;
          _vPhase += remaining;
          if (_vPhase >= target - 1e-9) {
            final consumed = target - previous;
            _vPhase = target;
            _vFinishTarget = null;
            remaining -= consumed > 0 ? consumed : 0;
            _beginVisualExit();
            continue;
          }
          return;
        case _ControllerVisualStage.toNeutral:
          final previous = _vStageElapsed;
          _vStageElapsed += remaining;
          if (_vStageElapsed >= _neutralSeconds - 1e-9) {
            final consumed = _neutralSeconds - previous;
            _vStageElapsed = _neutralSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            _vMood = PetMood.idle;
            _vPhase = 0;
            _vStage = _ControllerVisualStage.neutral;
            _vStageElapsed = 0;
            continue;
          }
          return;
        case _ControllerVisualStage.neutral:
          final previous = _vStageElapsed;
          _vStageElapsed += remaining;
          if (_vStageElapsed >= _neutralHoldSeconds - 1e-9) {
            final consumed = _neutralHoldSeconds - previous;
            remaining -= consumed > 0 ? consumed : 0;
            _vStageElapsed = 0;
            _startVisualFromNeutral();
            continue;
          }
          return;
        case _ControllerVisualStage.intro:
          final previous = _vStageElapsed;
          _vStageElapsed += remaining;
          if (_vStageElapsed >= _introSeconds - 1e-9) {
            final consumed = _introSeconds - previous;
            _vStageElapsed = _introSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            final goal = mood;
            if (goal == _vMood) {
              _vStage = _ControllerVisualStage.playing;
              _vPhase = 0;
              _vGoal = goal;
              continue;
            }
            _vGoal = goal;
            _beginVisualExit();
            continue;
          }
          return;
        case _ControllerVisualStage.merge:
          final previous = _vStageElapsed;
          _vStageElapsed += remaining;
          if (_vStageElapsed >= mergeSeconds - 1e-9) {
            final consumed = mergeSeconds - previous;
            _vStageElapsed = mergeSeconds;
            remaining -= consumed > 0 ? consumed : 0;
            _vMood = PetMood.idle;
            _vPhase = 0;
            _vStage = _ControllerVisualStage.playing;
            _vMergeStartPose = null;
            _vGoal = mood;
            _startVisualFromNeutral();
            continue;
          }
          return;
      }
    }
  }

  PetPose _visualPose() {
    if (_vStage == _ControllerVisualStage.neutral) return buildPetNeutralPose();
    if (_vStage == _ControllerVisualStage.merge) {
      final start = _vMergeStartPose ?? buildPetNeutralPose();
      final p = (_vStageElapsed / mergeSeconds).clamp(0.0, 1.0).toDouble();
      return buildAgentsMergePoseFrom(start, Curves.easeInOut.transform(p));
    }
    if (_vStage == _ControllerVisualStage.toNeutral) {
      final p = (_vStageElapsed / _neutralSeconds).clamp(0.0, 1.0).toDouble();
      final eased = Curves.easeInOut.transform(p);
      if (_vMood == PetMood.tool) {
        return buildMoodPose(PetMood.tool, elapsed: _vPhase, toolSeed: 0, toolRetraction: eased);
      }
      return lerpPetPose(_vExitPose ?? buildPetNeutralPose(), buildPetNeutralPose(), eased);
    }
    if (_vStage == _ControllerVisualStage.intro) {
      final p = (_vStageElapsed / _introSeconds).clamp(0.0, 1.0).toDouble();
      final eased = Curves.easeInOut.transform(p);
      if (_vMood == PetMood.tool) {
        return buildMoodPose(PetMood.tool, elapsed: 0, toolSeed: 0, toolRetraction: 1 - eased);
      }
      final target = buildMoodPose(_vMood, elapsed: 0, time: 0);
      return lerpPetPose(buildPetNeutralPose(), target, eased);
    }
    final looking = _vMood == PetMood.idle && !pointerActive && !reducedMotion && _vPhase >= 12.5 && _vPhase < 17.9;
    return buildMoodPose(
      looking ? PetMood.lookAround : _vMood,
      elapsed: reducedMotion ? 0 : (looking ? _vPhase - 12.5 : _vPhase),
      time: time,
      reducedMotion: reducedMotion,
      toolSeed: 0,
    );
  }

  void _stepDrag(double dt) {
    // 拖拽弹簧拆成小步积分，保证大 dt 下也稳定。
    final steps = math.max(1, (dt / 0.016).ceil());
    final h = dt / steps;
    for (var i = 0; i < steps; i++) {
      final k = dragging ? 220.0 : 150.0;
      final damp = dragging ? 20.0 : 11.0;
      final ax = (_dragTarget.dx - dragOffset.dx) * k - dragVelocity.dx * damp;
      final ay = (_dragTarget.dy - dragOffset.dy) * k - dragVelocity.dy * damp;
      dragVelocity += Offset(ax, ay) * h;
      dragOffset += dragVelocity * h;

      final sk = 240.0;
      final sd = dragging ? 18.0 : 10.0;
      final sa = (_stretchTarget - dragStretch) * sk - _stretchVelocity * sd;
      _stretchVelocity += sa * h;
      dragStretch += _stretchVelocity * h;
    }

    if (!dragging &&
        dragOffset.distance < 0.02 &&
        dragVelocity.distance < 0.25 &&
        dragStretch.abs() < 0.002 &&
        _stretchVelocity.abs() < 0.03) {
      dragOffset = Offset.zero;
      dragVelocity = Offset.zero;
      dragStretch = 0;
      _stretchVelocity = 0;
    }
  }
}
