import 'dart:ui';

import 'package:flutter/animation.dart';
import 'package:flutter/foundation.dart';

import 'pet_tool_shapes.dart';

/// 不同主形状之间（圆 / 圆角方 / 三角 / 波浪星）的过渡时长，取自 Flow 3 的
/// 400ms SMART_ANIMATE。
const double petToolShapeTransitionSeconds = 0.4;

/// 同组膨胀 / 收缩帧之间的形变时长，取自 Flow 3 的 120ms 过渡。
const double petToolInternalMorphSeconds = 0.12;

/// 主形状过渡时沿轮廓重采样的点数；足够密，视觉上与原始贝塞尔路径一致。
const int petToolMorphSamples = 480;

/// 工具动画某一时刻解析出的矢量帧。
@immutable
class PetToolMorphFrame {
  const PetToolMorphFrame({
    required this.path,
    required this.gradientCenter,
    required this.gradientRadius,
    required this.fromFrame,
    required this.toFrame,
    required this.fromKind,
    required this.toKind,
    required this.blend,
    required this.fromSource,
    required this.toSource,
  });

  /// 320×320 画布坐标下的实际路径（完全落帧时直接复用原稿矢量路径）。
  final Path path;

  final Offset gradientCenter;
  final double gradientRadius;

  /// 当前帧来自 / 去往的设计稿 Frame 编号与主形状类别。
  final int fromFrame;
  final int toFrame;
  final PetToolShapeKind fromKind;
  final PetToolShapeKind toKind;

  /// 0 表示停在 [fromFrame]，1 表示到达 [toFrame]。
  final double blend;

  /// 当前帧的补间源（用于再叠加「工具结束收回」到默认圆的形变）。
  final PetToolShapeSource fromSource;
  final PetToolShapeSource toSource;
}

// ───────────────────────────────────────────────────────────────────────────
// Flow 3 形状时间线：每组严格使用原稿的膨胀 / 收缩帧与时序。
// ───────────────────────────────────────────────────────────────────────────

enum _Ease { hold, outCubic, easeIn }

class _Segment {
  const _Segment(this.from, this.to, this.duration, this.ease);

  final PetToolShapeSource from;
  final PetToolShapeSource to;
  final double duration;
  final _Ease ease;
}

List<_Segment> _segmentsFor(PetToolShapeKind kind) {
  switch (kind) {
    case PetToolShapeKind.circle:
      // Frame 25 停 0.5s → 45（收缩到 240）→ 停 0.1s → 44（回到 260）→ 停 0.5s。
      return <_Segment>[
        _Segment(toolCircleNormalSource, toolCircleNormalSource, 0.5, _Ease.hold),
        _Segment(toolCircleNormalSource, toolCircleSmallSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolCircleSmallSource, toolCircleSmallSource, 0.1, _Ease.hold),
        _Segment(toolCircleSmallSource, toolCircleNormalSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolCircleNormalSource, toolCircleNormalSource, 0.5, _Ease.hold),
      ];
    case PetToolShapeKind.square:
      // Frame 22 → 23（膨胀）→ 24 → 39（凹边收缩）→ 38。
      return <_Segment>[
        _Segment(toolSquareNormalSource, toolSquareNormalSource, 0.5, _Ease.hold),
        _Segment(toolSquareNormalSource, toolSquareBulgeSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolSquareBulgeSource, toolSquareBulgeSource, 0.1, _Ease.hold),
        _Segment(toolSquareBulgeSource, toolSquareNormalSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolSquareNormalSource, toolSquareNormalSource, 0.3, _Ease.hold),
        _Segment(toolSquareNormalSource, toolSquarePinchSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolSquarePinchSource, toolSquarePinchSource, 0.1, _Ease.hold),
        _Segment(toolSquarePinchSource, toolSquareNormalSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolSquareNormalSource, toolSquareNormalSource, 0.5, _Ease.hold),
      ];
    case PetToolShapeKind.triangle:
      // Frame 27 停 0.56s → 33 → 29 → 34 → 30 → 41 → 40，停顿 0.06 / 0.16 / 0.06 / 0.3 / 0.1s。
      return <_Segment>[
        _Segment(toolTriangleNormalSource, toolTriangleNormalSource, 0.56, _Ease.hold),
        _Segment(toolTriangleNormalSource, toolTriangleBulgeSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolTriangleBulgeSource, toolTriangleBulgeSource, 0.06, _Ease.hold),
        _Segment(toolTriangleBulgeSource, toolTriangleDeepBulgeSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolTriangleDeepBulgeSource, toolTriangleDeepBulgeSource, 0.16, _Ease.hold),
        _Segment(toolTriangleDeepBulgeSource, toolTriangleBulgeSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolTriangleBulgeSource, toolTriangleBulgeSource, 0.06, _Ease.hold),
        _Segment(toolTriangleBulgeSource, toolTriangleNormalSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolTriangleNormalSource, toolTriangleNormalSource, 0.3, _Ease.hold),
        _Segment(toolTriangleNormalSource, toolTrianglePinchSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolTrianglePinchSource, toolTrianglePinchSource, 0.1, _Ease.hold),
        _Segment(toolTrianglePinchSource, toolTriangleNormalSource, petToolInternalMorphSeconds, _Ease.outCubic),
      ];
    case PetToolShapeKind.star:
      // Frame 28 → 31（膨胀）→ 32 → 43（收缩）→ 42。
      return <_Segment>[
        _Segment(toolStarNormalSource, toolStarNormalSource, 0.5, _Ease.hold),
        _Segment(toolStarNormalSource, toolStarExpandedSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolStarExpandedSource, toolStarExpandedSource, 0.1, _Ease.hold),
        _Segment(toolStarExpandedSource, toolStarNormalSource, petToolInternalMorphSeconds, _Ease.easeIn),
        _Segment(toolStarNormalSource, toolStarNormalSource, 0.3, _Ease.hold),
        _Segment(toolStarNormalSource, toolStarContractedSource, petToolInternalMorphSeconds, _Ease.outCubic),
        _Segment(toolStarContractedSource, toolStarContractedSource, 0.1, _Ease.hold),
        _Segment(toolStarContractedSource, toolStarNormalSource, petToolInternalMorphSeconds, _Ease.outCubic),
      ];
  }
}

PetToolShapeSource _normalSource(PetToolShapeKind kind) => switch (kind) {
  PetToolShapeKind.circle => toolCircleNormalSource,
  PetToolShapeKind.square => toolSquareNormalSource,
  PetToolShapeKind.triangle => toolTriangleNormalSource,
  PetToolShapeKind.star => toolStarNormalSource,
};

final Map<PetToolShapeKind, List<_Segment>> _segments = <PetToolShapeKind, List<_Segment>>{
  for (final kind in PetToolShapeKind.values) kind: _segmentsFor(kind),
};

final Map<PetToolShapeKind, double> _internalDurations = <PetToolShapeKind, double>{
  for (final entry in _segments.entries) entry.key: entry.value.fold(0.0, (sum, segment) => sum + segment.duration),
};

/// 一轮四组（各一次）含 4 次 400ms 主形状过渡的总时长，恒为 8.36s。
final double _cycleSeconds = PetToolShapeKind.values.fold(
  0.0,
  (sum, kind) => sum + _internalDurations[kind]! + petToolShapeTransitionSeconds,
);

// 稳定 32 位混合：同一 toolSeed / 轮次永远得到同一排列，不依赖 Random 实现。
int _mix32(int value) {
  var x = value & 0xffffffff;
  x ^= x >> 16;
  x = (x * 0x7feb352d) & 0xffffffff;
  x ^= x >> 15;
  x = (x * 0x846ca68b) & 0xffffffff;
  x ^= x >> 16;
  return x & 0xffffffff;
}

List<PetToolShapeKind> _baseOrder(int seed, int cycle) {
  final order = List<PetToolShapeKind>.of(PetToolShapeKind.values);
  var state = _mix32((seed & 0xffffffff) ^ _mix32((cycle * 0x9e3779b9 + 0x85ebca6b) & 0xffffffff));
  for (var i = order.length - 1; i > 0; i--) {
    state = _mix32((state + 0x9e3779b9) & 0xffffffff);
    final j = state % (i + 1);
    final tmp = order[i];
    order[i] = order[j];
    order[j] = tmp;
  }
  return order;
}

void _swap(List<PetToolShapeKind> list, int a, int b) {
  final tmp = list[a];
  list[a] = list[b];
  list[b] = tmp;
}

/// 每轮洗牌后修正与前一轮的接缝：只在前 3 个位置交换，保持末位不变，
/// 这样后续轮次只需看基础末位即可 O(1) 计算接缝。
List<PetToolShapeKind> _baseCycleOrder(int seed, int cycle) {
  final order = _baseOrder(seed, cycle);
  if (cycle > 0 && order.first == _baseOrder(seed, cycle - 1).last) {
    _swap(order, 0, 1);
  }
  return order;
}

/// 每轮做一次由 seed 决定的四形状洗牌；避免相邻两段重复，且连续两轮排列不同。
List<PetToolShapeKind> _cycleOrder(int seed, int cycle) {
  final order = _baseCycleOrder(seed, cycle);
  if (cycle > 0) {
    final previous = _baseCycleOrder(seed, cycle - 1);
    var same = true;
    for (var i = 0; i < order.length; i++) {
      if (order[i] != previous[i]) {
        same = false;
        break;
      }
    }
    if (same) {
      final previousLast = _baseOrder(seed, cycle - 1).last;
      if (order[1] != previousLast) {
        _swap(order, 0, 1);
      } else {
        _swap(order, 0, 2);
      }
    }
  }
  return order;
}

/// 按已播放时间与种子解析工具形状帧（纯函数，同一输入永远返回同一帧）。
///
/// - 每轮包含圆 / 圆角方 / 三角 / 波浪星各一次，顺序由 [toolSeed] 洗牌；
/// - 组内按 Flow 3 原稿的膨胀 / 收缩帧与时序播放；
/// - 组间以 400ms 平滑形变到下一主形状；
/// - [reducedMotion] 时停在当前种子对应的首帧，不做动画。
PetToolMorphFrame resolveToolMorphFrame(double elapsed, {int toolSeed = 0, bool reducedMotion = false}) {
  final seconds = reducedMotion || !elapsed.isFinite || elapsed <= 0 ? 0.0 : elapsed;
  final cycle = (seconds / _cycleSeconds).floor();
  final cycleStart = cycle * _cycleSeconds;
  final localCycle = (seconds - cycleStart).clamp(0.0, _cycleSeconds).toDouble();
  final order = _cycleOrder(toolSeed, cycle);

  var cursor = 0.0;
  for (var i = 0; i < order.length; i++) {
    final kind = order[i];
    final total = _internalDurations[kind]! + petToolShapeTransitionSeconds;
    final isLast = i == order.length - 1;
    if (localCycle < cursor + total - 1e-12 || isLast) {
      final local = (localCycle - cursor).clamp(0.0, total).toDouble();
      final internal = _internalDurations[kind]!;
      if (local < internal - 1e-12) {
        return _resolveInternal(kind, local);
      }
      final nextKind = isLast ? _cycleOrder(toolSeed, cycle + 1).first : order[i + 1];
      final u = ((local - internal) / petToolShapeTransitionSeconds).clamp(0.0, 1.0).toDouble();
      return _morphFrame(
        _normalSource(kind),
        _normalSource(nextKind),
        Curves.easeOut.transform(u),
        fromKind: kind,
        toKind: nextKind,
      );
    }
    cursor += total;
  }
  return _holdFrame(_normalSource(order.first), order.first);
}

/// 当前已经开始、必须自然走完的最小工具形变需要播放到的绝对时间。
///
/// Flow 3 中每组形状先停在标准帧，再依次做膨胀 / 收缩并回到标准帧，最后才做
/// 400ms 主形状切换。因此：
/// - 停在标准帧的初始 / 收尾停留里，可以直接过渡（返回 null）；
/// - 一旦开始组内膨胀 / 收缩，返回本轮最后一次回到标准帧的绝对时间，确保
///   膨胀后的收缩回弹完整播完；
/// - 主形状 400ms 切换已经开始时，返回切换完成（下一形状标准帧）的绝对时间。
double? petToolMorphFinishTime(double elapsed, {int toolSeed = 0}) {
  if (!elapsed.isFinite || elapsed <= 0) return null;
  final cycle = (elapsed / _cycleSeconds).floor();
  final cycleStart = cycle * _cycleSeconds;
  final localCycle = (elapsed - cycleStart).clamp(0.0, _cycleSeconds).toDouble();
  final order = _cycleOrder(toolSeed, cycle);

  var cursor = 0.0;
  for (var i = 0; i < order.length; i++) {
    final kind = order[i];
    final internal = _internalDurations[kind]!;
    final total = internal + petToolShapeTransitionSeconds;
    final isLast = i == order.length - 1;
    if (localCycle < cursor + total - 1e-12 || isLast) {
      final local = (localCycle - cursor).clamp(0.0, total).toDouble();
      if (local < internal - 1e-12) {
        final segments = _segments[kind]!;
        var segmentStart = 0.0;
        var firstMorph = -1.0;
        var lastMorphEnd = -1.0;
        for (final segment in segments) {
          final segmentEnd = segmentStart + segment.duration;
          if (!identical(segment.from, segment.to)) {
            if (firstMorph < 0) firstMorph = segmentStart;
            lastMorphEnd = segmentEnd;
          }
          segmentStart = segmentEnd;
        }
        if (firstMorph < 0 || local <= firstMorph + 1e-9 || local >= lastMorphEnd - 1e-9) {
          // 尚未开始形变，或已经回到标准帧的收尾停留：当前就是稳定形状。
          return null;
        }
        return cycleStart + cursor + lastMorphEnd;
      }
      // 组间 400ms 主形状过渡：已经开始就走到下一形状的标准帧。
      if (local < total - 1e-9) return cycleStart + cursor + total;
      return null;
    }
    cursor += total;
  }
  return null;
}

PetToolMorphFrame _resolveInternal(PetToolShapeKind kind, double local) {
  final segments = _segments[kind]!;
  var cursor = 0.0;
  for (var i = 0; i < segments.length; i++) {
    final segment = segments[i];
    final end = cursor + segment.duration;
    if (local < end - 1e-12 || i == segments.length - 1) {
      if (segment.ease == _Ease.hold || identical(segment.from, segment.to)) {
        return _holdFrame(segment.from, kind);
      }
      final u = ((local - cursor) / segment.duration).clamp(0.0, 1.0).toDouble();
      final eased = switch (segment.ease) {
        _Ease.outCubic => Curves.easeOut.transform(u),
        _Ease.easeIn => Curves.easeIn.transform(u),
        _Ease.hold => 0.0,
      };
      return _morphFrame(segment.from, segment.to, eased, fromKind: kind, toKind: kind);
    }
    cursor = end;
  }
  return _holdFrame(_normalSource(kind), kind);
}

PetToolMorphFrame _holdFrame(PetToolShapeSource source, PetToolShapeKind kind) => PetToolMorphFrame(
  path: source.path,
  gradientCenter: source.gradientCenter,
  gradientRadius: source.gradientRadius,
  fromFrame: source.frame,
  toFrame: source.frame,
  fromKind: kind,
  toKind: kind,
  blend: 0,
  fromSource: source,
  toSource: source,
);

PetToolMorphFrame _morphFrame(
  PetToolShapeSource from,
  PetToolShapeSource to,
  double t, {
  required PetToolShapeKind fromKind,
  required PetToolShapeKind toKind,
}) {
  final u = t.clamp(0.0, 1.0).toDouble();
  if (u <= 0) {
    return PetToolMorphFrame(
      path: from.path,
      gradientCenter: from.gradientCenter,
      gradientRadius: from.gradientRadius,
      fromFrame: from.frame,
      toFrame: to.frame,
      fromKind: fromKind,
      toKind: toKind,
      blend: 0,
      fromSource: from,
      toSource: to,
    );
  }
  if (u >= 1) {
    return PetToolMorphFrame(
      path: to.path,
      gradientCenter: to.gradientCenter,
      gradientRadius: to.gradientRadius,
      fromFrame: from.frame,
      toFrame: to.frame,
      fromKind: fromKind,
      toKind: toKind,
      blend: 1,
      fromSource: from,
      toSource: to,
    );
  }
  final a = _samples(from);
  final b = _samples(to);
  final path = Path()..moveTo(_lerp(a[0].dx, b[0].dx, u), _lerp(a[0].dy, b[0].dy, u));
  for (var i = 1; i < petToolMorphSamples; i++) {
    path.lineTo(_lerp(a[i].dx, b[i].dx, u), _lerp(a[i].dy, b[i].dy, u));
  }
  path.close();
  return PetToolMorphFrame(
    path: path,
    gradientCenter: Offset(
      _lerp(from.gradientCenter.dx, to.gradientCenter.dx, u),
      _lerp(from.gradientCenter.dy, to.gradientCenter.dy, u),
    ),
    gradientRadius: _lerp(from.gradientRadius, to.gradientRadius, u),
    fromFrame: from.frame,
    toFrame: to.frame,
    fromKind: fromKind,
    toKind: toKind,
    blend: u,
    fromSource: from,
    toSource: to,
  );
}

/// 工具结束时从当前形状收回默认圆：`retraction` 0..1。
///
/// 当前工具帧仍由原 `elapsed + toolSeed` 决定（不读取 time），本函数只在
/// 该帧上再线性叠加到默认圆（Frame 25 圆）的形变；1 时精确落在默认圆。
PetToolMorphFrame retractToolMorphFrame(PetToolMorphFrame frame, double retraction) {
  final r = retraction.clamp(0.0, 1.0).toDouble();
  if (r <= 0) return frame;
  final circle = toolCircleNormalSource;
  if (r >= 1) {
    return PetToolMorphFrame(
      path: circle.path,
      gradientCenter: circle.gradientCenter,
      gradientRadius: circle.gradientRadius,
      fromFrame: frame.fromFrame,
      toFrame: circle.frame,
      fromKind: frame.fromKind,
      toKind: PetToolShapeKind.circle,
      blend: 1,
      fromSource: frame.fromSource,
      toSource: circle,
    );
  }
  final a = _samples(frame.fromSource);
  final b = _samples(frame.toSource);
  final c = _samples(circle);
  final inner = frame.blend.clamp(0.0, 1.0).toDouble();
  final path = Path();
  for (var i = 0; i < petToolMorphSamples; i++) {
    final bx = _lerp(a[i].dx, b[i].dx, inner);
    final by = _lerp(a[i].dy, b[i].dy, inner);
    final x = _lerp(bx, c[i].dx, r);
    final y = _lerp(by, c[i].dy, r);
    if (i == 0) {
      path.moveTo(x, y);
    } else {
      path.lineTo(x, y);
    }
  }
  path.close();
  return PetToolMorphFrame(
    path: path,
    gradientCenter: Offset(
      _lerp(frame.gradientCenter.dx, circle.gradientCenter.dx, r),
      _lerp(frame.gradientCenter.dy, circle.gradientCenter.dy, r),
    ),
    gradientRadius: _lerp(frame.gradientRadius, circle.gradientRadius, r),
    fromFrame: frame.fromFrame,
    toFrame: circle.frame,
    fromKind: frame.fromKind,
    toKind: PetToolShapeKind.circle,
    blend: r,
    fromSource: frame.fromSource,
    toSource: circle,
  );
}

/// 平滑过渡两个 320×320 画布坐标下的轮廓路径（共用顶部中心对齐的等距采样）。
Path lerpPetContours(Path from, Path to, double t) {
  final u = t.clamp(0.0, 1.0).toDouble();
  if (u <= 0) return from;
  if (u >= 1) return to;
  final a = _sampleContour(from, petToolMorphSamples);
  final b = _sampleContour(to, petToolMorphSamples);
  final path = Path()..moveTo(_lerp(a[0].dx, b[0].dx, u), _lerp(a[0].dy, b[0].dy, u));
  for (var i = 1; i < petToolMorphSamples; i++) {
    path.lineTo(_lerp(a[i].dx, b[i].dx, u), _lerp(a[i].dy, b[i].dy, u));
  }
  return path..close();
}

double _lerp(double a, double b, double t) => a + (b - a) * t;

// ───────────────────────────────────────────────────────────────────────────
// 矢量轮廓重采样：所有形状从顶部中心点顺时针等距采样，保证跨形状补间不扭转。
// ───────────────────────────────────────────────────────────────────────────

final Expando<List<Offset>> _contourCache = Expando<List<Offset>>('petToolContour');

List<Offset> _samples(PetToolShapeSource source) {
  final cached = _contourCache[source];
  if (cached != null) return cached;
  final result = _sampleContour(source.path, petToolMorphSamples);
  _contourCache[source] = result;
  return result;
}

List<Offset> _sampleContour(Path path, int count) {
  PathMetric? metric;
  for (final candidate in path.computeMetrics(forceClosed: true)) {
    if (metric == null || candidate.length > metric.length) metric = candidate;
  }
  if (metric == null || metric.length <= 0) {
    return List<Offset>.filled(count, const Offset(160, 160), growable: false);
  }
  final length = metric.length;
  const coarseCount = 256;
  var minY = double.infinity;
  final coarse = List<Offset>.generate(coarseCount, (i) {
    final p = metric!.getTangentForOffset(length * i / coarseCount)?.position ?? const Offset(160, 160);
    if (p.dy < minY) minY = p.dy;
    return p;
  }, growable: false);
  // 顶部中心作为统一起点：所有原稿帧的轮廓都关于 x=160 对称。
  var bestIndex = 0;
  var bestScore = double.infinity;
  for (var i = 0; i < coarseCount; i++) {
    final p = coarse[i];
    final dx = p.dx - 160;
    final dy = p.dy - minY;
    final score = dx * dx + dy * dy * 4;
    if (score < bestScore) {
      bestScore = score;
      bestIndex = i;
    }
  }
  final step = length / coarseCount;
  var start = bestIndex * step;
  bestScore = double.infinity;
  for (var k = -32; k <= 32; k++) {
    final distance = (start + step * k / 32) % length;
    final p = metric.getTangentForOffset(distance)?.position ?? const Offset(160, 160);
    final dx = p.dx - 160;
    final dy = p.dy - minY;
    final score = dx * dx + dy * dy * 4;
    if (score < bestScore) {
      bestScore = score;
      start = distance;
    }
  }
  return List<Offset>.generate(count, (i) {
    final distance = (start + length * i / count) % length;
    return metric!.getTangentForOffset(distance)?.position ?? const Offset(160, 160);
  }, growable: false);
}

/// 让测试与调试可以确认轮廓采样结果确实来自原稿路径。
double petToolPathPerimeter(Path path) => path.computeMetrics(forceClosed: true).fold(0.0, (sum, m) => sum + m.length);
