import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

import 'pet_controller.dart';
import 'pet_painter.dart';

/// 蓝色吉祥物交互视图。
///
/// 父级提供一个正方形（空会话为 222–276dp 自适应尺寸），内部按 320 设计坐标等比居中绘制
/// 260/320 的主体。组件内部负责：
/// - 悬停 / 触摸时眼睛跟随，拖拽时身体拉伸跟随、松手弹簧回弹；
/// - 单击戳一下（压缩回弹），双击开心庆祝；
/// - 待机 20fps、动作 / 手势 60fps；
/// - 路由离开（TickerMode 关闭）、应用退到后台时完全停止动画；
/// - 读取系统「减少动画」偏好并写入控制器。
class PetView extends StatefulWidget {
  const PetView({super.key, required this.controller, this.semanticLabel = 'Hermes 吉祥物'});

  final PetController controller;
  final String semanticLabel;

  @override
  State<PetView> createState() => _PetViewState();
}

class _PetViewState extends State<PetView> with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  late final Ticker _ticker;
  Timer? _idleTimer;
  Timer? _tapTimer;

  bool _fullRate = false;
  bool _routeActive = true;
  bool _appActive = true;
  double _lastTickMs = 0;

  int? _pointerId;
  bool _isTouch = false;
  Offset _downLocal = Offset.zero;
  bool _dragStarted = false;

  bool get _visible => _routeActive && _appActive && mounted;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _ticker = createTicker((elapsed) {
      final ms = elapsed.inMicroseconds / 1000.0;
      final dt = _lastTickMs == 0 ? 0.016 : ((ms - _lastTickMs) / 1000.0).clamp(0.0, 0.04).toDouble();
      _lastTickMs = ms;
      _pump(dt);
    });
    widget.controller.addListener(_syncRate);
    _syncRate();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _routeActive = TickerMode.valuesOf(context).enabled;
    final reduced = MediaQuery.disableAnimationsOf(context);
    widget.controller.setReducedMotion(reduced);
    _syncRate();
  }

  @override
  void didUpdateWidget(covariant PetView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      oldWidget.controller.removeListener(_syncRate);
      widget.controller.addListener(_syncRate);
      widget.controller.setReducedMotion(MediaQuery.disableAnimationsOf(context));
      _syncRate();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final active = state == AppLifecycleState.resumed;
    if (_appActive != active) {
      _appActive = active;
      _syncRate();
    }
  }

  void _pump(double dt) {
    if (dt > 0) widget.controller.tick(dt);
  }

  bool get _needsFullRate {
    final c = widget.controller;
    if (c.reducedMotion) return c.dragActive || c.isTransient;
    return _pointerId != null || _dragStarted || c.needsFullRate;
  }

  void _syncRate() {
    if (!_visible) {
      _fullRate = false;
      _lastTickMs = 0;
      if (_ticker.isActive) _ticker.stop();
      _idleTimer?.cancel();
      _idleTimer = null;
      return;
    }

    final wantFull = _needsFullRate;
    if (wantFull) {
      _idleTimer?.cancel();
      _idleTimer = null;
      if (!_fullRate || !_ticker.isActive) {
        _fullRate = true;
        _lastTickMs = 0;
        if (!_ticker.isActive) _ticker.start();
      }
      return;
    }

    if (_fullRate || _ticker.isActive) {
      _fullRate = false;
      _lastTickMs = 0;
      if (_ticker.isActive) _ticker.stop();
    }

    // 减少动画时待机画面完全静止，不需要 20fps 心跳。
    if (widget.controller.reducedMotion) {
      _idleTimer?.cancel();
      _idleTimer = null;
      return;
    }

    // 空闲待机时用 20fps 绘制呼吸 / 眨眼 / 休眠，足够顺滑又省电。
    _idleTimer ??= Timer.periodic(const Duration(milliseconds: 50), (_) {
      if (!mounted || !_visible) return;
      if (_needsFullRate) {
        _syncRate();
        return;
      }
      _pump(0.05);
    });
  }

  @override
  void dispose() {
    widget.controller.removeListener(_syncRate);
    // 发送或切换会话可能在手指抬起前卸载欢迎页，控制器还会在新会话中复用。
    if (_dragStarted) widget.controller.endDrag();
    widget.controller.pointerExit();
    WidgetsBinding.instance.removeObserver(this);
    _idleTimer?.cancel();
    _tapTimer?.cancel();
    _ticker.dispose();
    super.dispose();
  }

  void _onDown(PointerDownEvent e, Size size) {
    if (_pointerId != null) return;
    _pointerId = e.pointer;
    _isTouch = e.kind == PointerDeviceKind.touch;
    _downLocal = e.localPosition;
    _dragStarted = false;
    widget.controller.hover(e.localPosition, size, touch: _isTouch);
    _syncRate();
  }

  void _onMove(PointerMoveEvent e, Size size) {
    if (e.pointer != _pointerId) return;
    final c = widget.controller;
    c.hover(e.localPosition, size, touch: _isTouch);
    if (!_dragStarted && (e.localPosition - _downLocal).distance > 6) {
      _tapTimer?.cancel();
      _tapTimer = null;
      _dragStarted = true;
      if (_isTouch) HapticFeedback.selectionClick();
      c.beginDrag(_downLocal, size);
    }
    if (_dragStarted) c.dragTo(e.localPosition, size);
    _syncRate();
  }

  void _onUp(PointerUpEvent e, Size size) {
    if (e.pointer != _pointerId) return;
    _pointerId = null;
    if (_dragStarted) {
      _dragStarted = false;
      widget.controller.endDrag();
      HapticFeedback.lightImpact();
      _syncRate();
      return;
    }
    widget.controller.hover(e.localPosition, size, touch: _isTouch);
    _handleTap();
    _syncRate();
  }

  void _onCancel(PointerCancelEvent e) {
    if (e.pointer != _pointerId) return;
    _pointerId = null;
    if (_dragStarted) {
      _dragStarted = false;
      widget.controller.endDrag();
    }
    _syncRate();
  }

  void _handleTap() {
    // 已有一次等待判定的单击 → 这是双击：取消戳一戳，改为庆祝。
    if (_tapTimer != null) {
      _tapTimer!.cancel();
      _tapTimer = null;
      widget.controller.celebrate();
      HapticFeedback.mediumImpact();
      return;
    }
    _tapTimer = Timer(const Duration(milliseconds: 220), () {
      _tapTimer = null;
      if (!mounted) return;
      widget.controller.poke();
      HapticFeedback.lightImpact();
      _syncRate();
    });
  }

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final w = constraints.hasBoundedWidth ? constraints.maxWidth : 180.0;
        final h = constraints.hasBoundedHeight ? constraints.maxHeight : 180.0;
        final size = Size(w, h);
        return SizedBox(
          width: w,
          height: h,
          child: MouseRegion(
            onHover: (e) => widget.controller.hover(e.localPosition, size),
            onExit: (_) {
              if (_pointerId == null) widget.controller.pointerExit();
            },
            child: Listener(
              behavior: HitTestBehavior.opaque,
              onPointerDown: (e) => _onDown(e, size),
              onPointerMove: (e) => _onMove(e, size),
              onPointerUp: (e) => _onUp(e, size),
              onPointerCancel: _onCancel,
              child: RepaintBoundary(
                child: Semantics(
                  label: widget.semanticLabel,
                  image: true,
                  child: CustomPaint(
                    size: size,
                    painter: PetPainter(controller: widget.controller),
                  ),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}
