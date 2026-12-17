import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

import 'pet_controller.dart';
import 'pet_painter.dart';
import 'pet_theme.dart';

/// 把 [PetController] + [PetPainter] 包成可交互的组件：
///
/// - 鼠标悬停 / 触摸点按：眼睛平滑追向指针，靠近时眼睛略微放大；
/// - 单击：弹一下并撒出 `+ −` 粒子（[onPet]）；
/// - 双击：挤成 ＞＜ 并抖动（[onPoke]）；
/// - 按住拖动：果冻被拉长跟着指针走，松手带回弹归位（[onDragStart] / [onDragEnd]）。
class PetView extends StatefulWidget {
  const PetView({
    super.key,
    required this.controller,
    required this.palette,
    this.semanticLabel = 'R-01 宠物，眼睛会跟着你移动',
    this.onPet,
    this.onPoke,
    this.onDragStart,
    this.onDragEnd,
  });

  final PetController controller;
  final PetPalette palette;
  final String semanticLabel;
  final VoidCallback? onPet;
  final VoidCallback? onPoke;
  final VoidCallback? onDragStart;
  final VoidCallback? onDragEnd;

  @override
  State<PetView> createState() => _PetViewState();
}

class _PetViewState extends State<PetView> with SingleTickerProviderStateMixin {
  late final Ticker _ticker;
  double _lastTickMs = 0;

  int? _pointerId;
  bool _isTouch = false;
  Offset _downLocal = Offset.zero;
  bool _dragStarted = false;
  Timer? _tapTimer;
  double _lastTapAt = 0;

  @override
  void initState() {
    super.initState();
    _ticker = createTicker((elapsed) {
      final ms = elapsed.inMicroseconds / 1000.0;
      final dt = _lastTickMs == 0 ? 0.016 : ((ms - _lastTickMs) / 1000.0).clamp(0.0, 0.04).toDouble();
      _lastTickMs = ms;
      if (dt > 0) widget.controller.tick(dt);
    })..start();
  }

  @override
  void dispose() {
    _ticker.dispose();
    _tapTimer?.cancel();
    super.dispose();
  }

  void _onDown(PointerDownEvent e, Size size) {
    _pointerId = e.pointer;
    _isTouch = e.kind == PointerDeviceKind.touch;
    _downLocal = e.localPosition;
    _dragStarted = false;
    widget.controller.hover(e.localPosition, size, touch: _isTouch);
  }

  void _onMove(PointerMoveEvent e, Size size) {
    if (e.pointer != _pointerId) return;
    final c = widget.controller;
    c.hover(e.localPosition, size, touch: _isTouch);
    if (!_dragStarted && (e.localPosition - _downLocal).distance > 6) {
      _dragStarted = true;
      c.dragging = true;
      c.beginDrag(_downLocal, size);
      c.flashMood(PetMood.curious, 1.6);
      if (_isTouch) HapticFeedback.selectionClick();
      widget.onDragStart?.call();
    }
    if (_dragStarted) c.dragTo(e.localPosition, size);
  }

  void _onUp(PointerUpEvent e, Size size) {
    if (e.pointer != _pointerId) return;
    _pointerId = null;
    if (_dragStarted) {
      _dragStarted = false;
      widget.controller.endDrag();
      HapticFeedback.lightImpact();
      widget.onDragEnd?.call();
      return;
    }
    widget.controller.hover(e.localPosition, size, touch: _isTouch);
    _handleTap();
  }

  void _onCancel(PointerCancelEvent e) {
    if (e.pointer != _pointerId) return;
    _pointerId = null;
    if (_dragStarted) {
      _dragStarted = false;
      widget.controller.endDrag();
    }
  }

  void _handleTap() {
    final now = DateTime.now().millisecondsSinceEpoch.toDouble();
    if (now - _lastTapAt < 330) {
      _tapTimer?.cancel();
      _lastTapAt = 0;
      widget.controller.poke();
      HapticFeedback.mediumImpact();
      widget.onPoke?.call();
      return;
    }
    _lastTapAt = now;
    _tapTimer?.cancel();
    _tapTimer = Timer(const Duration(milliseconds: 235), () {
      if (!mounted) return;
      widget.controller.petMe();
      HapticFeedback.lightImpact();
      widget.onPet?.call();
    });
  }

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final size = Size(constraints.maxWidth, constraints.maxHeight);
        return MouseRegion(
          onExit: (_) {
            if (_pointerId == null) widget.controller.pointerExit();
          },
          child: Listener(
            behavior: HitTestBehavior.opaque,
            onPointerHover: (e) => widget.controller.hover(e.localPosition, size),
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
                  painter: PetPainter(c: widget.controller, palette: widget.palette),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}
