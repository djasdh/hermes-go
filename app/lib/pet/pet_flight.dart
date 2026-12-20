import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'pet_painter.dart';

/// 消息列表切换时，先记住旧位置，等新布局完成再向目标飞行。
/// 两端实际尺寸由布局决定，键盘弹出、横屏或分屏时也不需要硬编码坐标。
class PetFlight {
  PetFlight(TickerProvider vsync)
    : _progress = AnimationController(vsync: vsync, duration: const Duration(milliseconds: 450), value: 1);

  final AnimationController _progress;
  final _center = GlobalKey();
  final _header = GlobalKey();
  final _layer = GlobalKey();
  Rect? _from;
  Rect? _to;
  int _revision = 0;

  Rect? _bounds(GlobalKey key) {
    final box = key.currentContext?.findRenderObject();
    final layer = _layer.currentContext?.findRenderObject();
    if (box is! RenderBox || !box.hasSize || !box.attached || layer is! RenderBox || !layer.attached) return null;
    final origin = layer.globalToLocal(box.localToGlobal(Offset.zero));
    return origin.isFinite ? origin & box.size : null;
  }

  void move({required bool toHeader}) {
    final revision = ++_revision;
    _from = _bounds(toHeader ? _center : _header);
    _to = null;
    if (_from == null) {
      finish();
      return;
    }
    _progress.forward(from: 0);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (revision != _revision) return;
      _to = _bounds(toHeader ? _header : _center);
      if (_to == null) finish();
    });
  }

  void finish() {
    _revision++;
    if (_progress.value != 1) _progress.value = 1;
  }

  void dispose() {
    _revision++;
    _progress.dispose();
  }

  Widget slot({required bool header, required Widget child}) => AnimatedBuilder(
    key: header ? _header : _center,
    animation: _progress,
    child: child,
    builder: (_, child) => IgnorePointer(
      ignoring: _progress.isAnimating,
      child: Opacity(opacity: _arrival, child: child),
    ),
  );

  double get _arrival => const Interval(0.84, 1).transform(_progress.value);

  Widget layer() => IgnorePointer(
    key: _layer,
    child: AnimatedBuilder(
      animation: _progress,
      builder: (_, _) {
        final from = _from;
        if (from == null || _progress.value == 1) return const SizedBox.expand();
        final t = Curves.easeInOutCubic.transform(_progress.value);
        final rect = Rect.lerp(from, _to ?? from, t)!;
        final arc = math.sin(t * math.pi);
        return Stack(
          children: [
            Positioned.fromRect(
              rect: rect.shift(Offset(-18 * arc, -24 * arc)),
              child: Opacity(
                opacity: 1 - _arrival,
                child: Transform.scale(
                  scaleX: 1 + 0.1 * arc,
                  scaleY: 1 - 0.1 * arc,
                  child: const CustomPaint(key: ValueKey('pet-flight'), painter: _FlyingPetPainter()),
                ),
              ),
            ),
          ],
        );
      },
    ),
  );
}

class _FlyingPetPainter extends CustomPainter {
  const _FlyingPetPainter();

  @override
  void paint(Canvas canvas, Size size) => paintPetStill(canvas, size);

  @override
  bool shouldRepaint(_FlyingPetPainter oldDelegate) => false;
}
