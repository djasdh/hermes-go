import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'pet_controller.dart';
import 'pet_theme.dart';
import 'pet_tool_morph.dart';

// ───────────────────────────────────────────────────────────────────────────
// 设计画布：320×320，主体 260，圆心 (160,160)，眼睛左上角 (109,72)/(179,72)。
// 以设计稿的矢量图层和原型连线为基准，交互时叠加指针和弹簧偏移。
// ───────────────────────────────────────────────────────────────────────────

const double _kCanvas = 320;
const Offset _kCenter = Offset(160, 160);

/// 相对身体中心的两眼位置（左上角坐标换算后的中心）。
const Offset _kEyeLeft = Offset(-36, -63.5);
const Offset _kEyeRight = Offset(34, -63.5);
const Size _kEyeSize = Size(30, 49);

/// 思考 / 倾听 / 张望等关键帧的节奏。
const double _frameSeconds = 0.9;

/// 工具态眼睛固定中心（x 124 / 194，y 156.5），形状变形时保持不动。
const Offset _kToolEyeLeft = Offset(124, 156.5);
const Offset _kToolEyeRight = Offset(194, 156.5);

/// Chat 初始化单球转圈：一个 130 直径的大球沿半径 64 的圆轨道公转。
const double _spinPeriod = 1.4;
const double _spinBallDiameter = 130;
const double _spinOrbitRadius = 64;

double _lerp(double a, double b, double t) => a + (b - a) * t;
double _clamp01(double v) => v.clamp(0.0, 1.0).toDouble();
double _snap01(double v) {
  final x = _clamp01(v);
  if (x < 1e-6) return 0;
  if (x > 1 - 1e-6) return 1;
  return x;
}

double _smooth(double t) => _easeInOut(_clamp01(t));

/// 设计稿 prototypeInteractions 的 INOUT_CUBIC 对应 cubic-bezier(.42, 0, .58, 1)。
double _easeInOut(double t) => Curves.easeInOut.transform(_clamp01(t));

double _easeOutCubic(double t) {
  final x = _clamp01(t);
  return 1 - math.pow(1 - x, 3).toDouble();
}

Offset _lerpOffset(Offset a, Offset b, double t) => Offset(_lerp(a.dx, b.dx, t), _lerp(a.dy, b.dy, t));
Size _lerpSize(Size a, Size b, double t) => Size(_lerp(a.width, b.width, t), _lerp(a.height, b.height, t));

// ───────────────────────────────────────────────────────────────────────────
// 场景模型：由关键帧函数生成，绘制器只负责按模型落笔。
// ───────────────────────────────────────────────────────────────────────────

@immutable
class PetEye {
  const PetEye({required this.center, required this.size, this.rotation = 0, this.smile = 0, this.opacity = 1});

  /// 眼睛中心（320 设计坐标）。
  final Offset center;

  /// 眼睛尺寸；[smile] > 0 时按 40×18 的笑眼弧线缩放。
  final Size size;

  /// 旋转弧度（正值为顺时针）。
  final double rotation;

  /// 0 = 普通椭圆眼睛，1 = 笑眼弧线，中间为交叉淡入。
  final double smile;

  final double opacity;

  PetEye copyWith({Offset? center, Size? size, double? rotation, double? smile, double? opacity}) => PetEye(
    center: center ?? this.center,
    size: size ?? this.size,
    rotation: rotation ?? this.rotation,
    smile: smile ?? this.smile,
    opacity: opacity ?? this.opacity,
  );
}

@immutable
class PetActor {
  const PetActor({
    required this.center,
    required this.width,
    required this.height,
    required this.eyes,
    this.rotation = 0,
    this.cornerRadius = 130,
    this.wave = -1,
    this.bodyPath,
    this.bodyGradientCenter,
    this.bodyGradientRadius,
    this.opacity = 1,
  });

  final Offset center;

  /// 主体外接矩形宽高；默认圆角 130 会收成圆形 / 竖向胶囊。
  final double width;
  final double height;
  final double rotation;
  final double cornerRadius;

  /// 说话状态的波浪星形相位：0 轻 → 1 强 → 2 中 → 3 回到轻，可线性插值。
  final double wave;

  /// 工具态自定义矢量轮廓（320×320 画布绝对坐标）；非 null 时忽略圆角主体参数。
  final Path? bodyPath;

  /// 自定义轮廓的径向渐变中心与半径。
  final Offset? bodyGradientCenter;
  final double? bodyGradientRadius;

  final List<PetEye> eyes;
  final double opacity;
}

@immutable
class PetSpot {
  const PetSpot({required this.center, required this.radius, required this.color, this.opacity = 1});

  final Offset center;
  final double radius;
  final Color color;
  final double opacity;
}

@immutable
class PetPose {
  const PetPose({this.actors = const <PetActor>[], this.spots = const <PetSpot>[], this.opacity = 1});

  final List<PetActor> actors;
  final List<PetSpot> spots;
  final double opacity;
}

// ───────────────────────────────────────────────────────────────────────────
// 原始矢量几何：说话星形（blobs 41/42/43）与笑眼弧线（blob 44）。
// 坐标已经平移到 320 画布中心为原点，可直接居中绘制。
// ───────────────────────────────────────────────────────────────────────────

const List<Offset> _waveLightPoints = <Offset>[
  Offset(-19.56, -118.79),
  Offset(-7.39, -126.80),
  Offset(8.39, -126.80),
  Offset(20.56, -118.79),
  Offset(27.13, -114.46),
  Offset(34.92, -112.38),
  Offset(42.77, -112.84),
  Offset(57.32, -113.69),
  Offset(70.98, -105.80),
  Offset(77.52, -92.77),
  Offset(81.04, -85.75),
  Offset(86.75, -80.04),
  Offset(93.77, -76.52),
  Offset(106.80, -69.98),
  Offset(114.69, -56.32),
  Offset(113.84, -41.77),
  Offset(113.38, -33.92),
  Offset(115.46, -26.13),
  Offset(119.79, -19.56),
  Offset(127.80, -7.39),
  Offset(127.80, 8.39),
  Offset(119.79, 20.56),
  Offset(115.46, 27.13),
  Offset(113.38, 34.92),
  Offset(113.84, 42.77),
  Offset(114.69, 57.32),
  Offset(106.80, 70.98),
  Offset(93.77, 77.52),
  Offset(86.75, 81.04),
  Offset(81.04, 86.75),
  Offset(77.52, 93.77),
  Offset(70.98, 106.80),
  Offset(57.32, 114.69),
  Offset(42.77, 113.84),
  Offset(34.92, 113.38),
  Offset(27.13, 115.46),
  Offset(20.56, 119.79),
  Offset(8.39, 127.80),
  Offset(-7.39, 127.80),
  Offset(-19.56, 119.79),
  Offset(-26.13, 115.46),
  Offset(-33.92, 113.38),
  Offset(-41.77, 113.84),
  Offset(-56.32, 114.69),
  Offset(-69.98, 106.80),
  Offset(-76.52, 93.77),
  Offset(-80.04, 86.75),
  Offset(-85.75, 81.04),
  Offset(-92.77, 77.52),
  Offset(-105.80, 70.98),
  Offset(-113.69, 57.32),
  Offset(-112.84, 42.77),
  Offset(-112.38, 34.92),
  Offset(-114.46, 27.13),
  Offset(-118.79, 20.56),
  Offset(-126.80, 8.39),
  Offset(-126.80, -7.39),
  Offset(-118.79, -19.56),
  Offset(-114.46, -26.13),
  Offset(-112.38, -33.92),
  Offset(-112.84, -41.77),
  Offset(-113.69, -56.32),
  Offset(-105.80, -69.98),
  Offset(-92.77, -76.52),
  Offset(-85.75, -80.04),
  Offset(-80.04, -85.75),
  Offset(-76.52, -92.77),
  Offset(-69.98, -105.80),
  Offset(-56.32, -113.69),
  Offset(-41.77, -112.84),
  Offset(-33.92, -112.38),
  Offset(-26.13, -114.46),
  Offset(-19.56, -118.79),
];

const List<Offset> _waveMediumPoints = <Offset>[
  Offset(-21.32, -124.29),
  Offset(-8.69, -132.61),
  Offset(7.69, -132.61),
  Offset(20.32, -124.29),
  Offset(27.14, -119.80),
  Offset(35.22, -117.64),
  Offset(43.36, -118.11),
  Offset(58.46, -119.00),
  Offset(72.64, -110.82),
  Offset(79.43, -97.29),
  Offset(83.08, -90.00),
  Offset(89.00, -84.08),
  Offset(96.29, -80.43),
  Offset(109.82, -73.64),
  Offset(118.00, -59.46),
  Offset(117.11, -44.36),
  Offset(116.64, -36.22),
  Offset(118.80, -28.14),
  Offset(123.29, -21.32),
  Offset(131.61, -8.69),
  Offset(131.61, 7.69),
  Offset(123.29, 20.32),
  Offset(118.80, 27.14),
  Offset(116.64, 35.22),
  Offset(117.11, 43.36),
  Offset(118.00, 58.46),
  Offset(109.82, 72.64),
  Offset(96.29, 79.43),
  Offset(89.00, 83.08),
  Offset(83.08, 89.00),
  Offset(79.43, 96.29),
  Offset(72.64, 109.82),
  Offset(58.46, 118.00),
  Offset(43.36, 117.11),
  Offset(35.22, 116.64),
  Offset(27.14, 118.80),
  Offset(20.32, 123.29),
  Offset(7.69, 131.61),
  Offset(-8.69, 131.61),
  Offset(-21.32, 123.29),
  Offset(-28.14, 118.80),
  Offset(-36.22, 116.64),
  Offset(-44.36, 117.11),
  Offset(-59.46, 118.00),
  Offset(-73.64, 109.82),
  Offset(-80.43, 96.29),
  Offset(-84.08, 89.00),
  Offset(-90.00, 83.08),
  Offset(-97.29, 79.43),
  Offset(-110.82, 72.64),
  Offset(-119.00, 58.46),
  Offset(-118.11, 43.36),
  Offset(-117.64, 35.22),
  Offset(-119.80, 27.14),
  Offset(-124.29, 20.32),
  Offset(-132.61, 7.69),
  Offset(-132.61, -8.69),
  Offset(-124.29, -21.32),
  Offset(-119.80, -28.14),
  Offset(-117.64, -36.22),
  Offset(-118.11, -44.36),
  Offset(-119.00, -59.46),
  Offset(-110.82, -73.64),
  Offset(-97.29, -80.43),
  Offset(-90.00, -84.08),
  Offset(-84.08, -90.00),
  Offset(-80.43, -97.29),
  Offset(-73.64, -110.82),
  Offset(-59.46, -119.00),
  Offset(-44.36, -118.11),
  Offset(-36.22, -117.64),
  Offset(-28.14, -119.80),
  Offset(-21.32, -124.29),
];

const List<Offset> _waveStrongPoints = <Offset>[
  Offset(-22.08, -133.84),
  Offset(-8.98, -142.44),
  Offset(7.98, -142.44),
  Offset(21.08, -133.84),
  Offset(28.14, -129.21),
  Offset(36.54, -126.97),
  Offset(44.98, -127.47),
  Offset(60.58, -128.38),
  Offset(75.30, -119.93),
  Offset(82.33, -105.97),
  Offset(86.12, -98.43),
  Offset(92.28, -92.31),
  Offset(99.83, -88.53),
  Offset(113.79, -81.55),
  Offset(122.31, -66.89),
  Offset(121.39, -51.31),
  Offset(120.90, -42.89),
  Offset(123.14, -34.54),
  Offset(127.79, -27.51),
  Offset(136.41, -14.46),
  Offset(136.41, 2.46),
  Offset(127.79, 15.51),
  Offset(123.14, 22.54),
  Offset(120.90, 30.89),
  Offset(121.39, 39.31),
  Offset(122.31, 54.89),
  Offset(113.79, 69.55),
  Offset(99.83, 76.53),
  Offset(92.28, 80.31),
  Offset(86.12, 86.43),
  Offset(82.33, 93.97),
  Offset(75.30, 107.93),
  Offset(60.58, 116.38),
  Offset(44.98, 115.47),
  Offset(36.54, 114.97),
  Offset(28.14, 117.21),
  Offset(21.08, 121.84),
  Offset(7.98, 130.44),
  Offset(-8.98, 130.44),
  Offset(-22.08, 121.84),
  Offset(-29.14, 117.21),
  Offset(-37.54, 114.97),
  Offset(-45.98, 115.47),
  Offset(-61.58, 116.38),
  Offset(-76.30, 107.93),
  Offset(-83.33, 93.97),
  Offset(-87.12, 86.43),
  Offset(-93.28, 80.31),
  Offset(-100.83, 76.53),
  Offset(-114.79, 69.55),
  Offset(-123.31, 54.89),
  Offset(-122.39, 39.31),
  Offset(-121.90, 30.89),
  Offset(-124.14, 22.54),
  Offset(-128.79, 15.51),
  Offset(-137.41, 2.46),
  Offset(-137.41, -14.46),
  Offset(-128.79, -27.51),
  Offset(-124.14, -34.54),
  Offset(-121.90, -42.89),
  Offset(-122.39, -51.31),
  Offset(-123.31, -66.89),
  Offset(-114.79, -81.55),
  Offset(-100.83, -88.53),
  Offset(-93.28, -92.31),
  Offset(-87.12, -98.43),
  Offset(-83.33, -105.97),
  Offset(-76.30, -119.93),
  Offset(-61.58, -128.38),
  Offset(-45.98, -127.47),
  Offset(-37.54, -126.97),
  Offset(-29.14, -129.21),
  Offset(-22.08, -133.84),
];

/// 说话波浪三张 keyframe 的直接插值：0 轻 → 1 强 → 2 中 → 3 回到轻。
List<Offset> _blendWavePoints(double wave) {
  if (wave <= 1) {
    final t = _clamp01(wave);
    return [
      for (var i = 0; i < _waveLightPoints.length; i++) _lerpOffset(_waveLightPoints[i], _waveStrongPoints[i], t),
    ];
  }
  if (wave <= 2) {
    final t = _clamp01(wave - 1);
    return [
      for (var i = 0; i < _waveStrongPoints.length; i++) _lerpOffset(_waveStrongPoints[i], _waveMediumPoints[i], t),
    ];
  }
  final t = _clamp01(wave - 2);
  return [for (var i = 0; i < _waveMediumPoints.length; i++) _lerpOffset(_waveMediumPoints[i], _waveLightPoints[i], t)];
}

Path _wavyPath(List<Offset> pts) {
  final path = Path()..moveTo(pts[0].dx, pts[0].dy);
  var index = 1;
  while (index + 2 < pts.length) {
    final c1 = pts[index++];
    final c2 = pts[index++];
    final end = pts[index++];
    path.cubicTo(c1.dx, c1.dy, c2.dx, c2.dy, end.dx, end.dy);
  }
  return path..close();
}

Path _buildWavePath(double wave) => _wavyPath(_blendWavePoints(wave));

/// 笑眼弧线（1:1 取自设计稿 blob 44，外框 40×18）。
Path _buildSmilePath() {
  final p = Path()
    ..moveTo(0, 18)
    ..cubicTo(0, 15.64, 0.52, 13.3, 1.52, 11.11)
    ..cubicTo(2.53, 8.93, 4, 6.94, 5.86, 5.27)
    ..cubicTo(7.72, 3.6, 9.92, 2.27, 12.35, 1.37)
    ..cubicTo(14.77, 0.47, 17.37, 0, 20, 0)
    ..cubicTo(22.63, 0, 25.23, 0.47, 27.65, 1.37)
    ..cubicTo(30.08, 2.27, 32.28, 3.6, 34.14, 5.27)
    ..cubicTo(36, 6.94, 37.47, 8.93, 38.48, 11.11)
    ..cubicTo(39.48, 13.3, 40, 15.64, 40, 18)
    ..lineTo(33, 18)
    ..cubicTo(33, 16.46, 32.66, 14.94, 32.01, 13.52)
    ..cubicTo(31.36, 12.1, 30.4, 10.81, 29.19, 9.73)
    ..cubicTo(27.99, 8.64, 26.55, 7.78, 24.97, 7.19)
    ..cubicTo(23.4, 6.6, 21.71, 6.3, 20, 6.3)
    ..cubicTo(18.29, 6.3, 16.6, 6.6, 15.03, 7.19)
    ..cubicTo(13.45, 7.78, 12.01, 8.64, 10.81, 9.73)
    ..cubicTo(9.6, 10.81, 8.64, 12.1, 7.99, 13.52)
    ..cubicTo(7.34, 14.94, 7, 16.46, 7, 18)
    ..lineTo(0, 18)
    ..close();
  return p;
}

final Path _smilePath = _buildSmilePath();

// ───────────────────────────────────────────────────────────────────────────
// 关键帧姿态生成
// ───────────────────────────────────────────────────────────────────────────

List<PetEye> _eyes({
  Offset bodyCenter = _kCenter,
  double dxL = 0,
  double dxR = 0,
  double dy = 0,
  Size size = _kEyeSize,
  double opacity = 1,
}) => <PetEye>[
  PetEye(center: bodyCenter + _kEyeLeft + Offset(dxL, dy), size: size, opacity: opacity),
  PetEye(center: bodyCenter + _kEyeRight + Offset(dxR, dy), size: size, opacity: opacity),
];

PetPose _single({
  Offset center = _kCenter,
  double width = 260,
  double height = 260,
  double rotation = 0,
  double cornerRadius = 130,
  double wave = -1,
  Path? bodyPath,
  Offset? bodyGradientCenter,
  double? bodyGradientRadius,
  required List<PetEye> eyes,
  List<PetSpot> spots = const <PetSpot>[],
  double opacity = 1,
}) => PetPose(
  actors: <PetActor>[
    PetActor(
      center: center,
      width: width,
      height: height,
      rotation: rotation,
      cornerRadius: cornerRadius,
      wave: wave,
      bodyPath: bodyPath,
      bodyGradientCenter: bodyGradientCenter,
      bodyGradientRadius: bodyGradientRadius,
      eyes: eyes,
      opacity: opacity,
    ),
  ],
  spots: spots,
  opacity: opacity,
);

/// 待机：3s 静置 → 1s 呼吸到 272 → 1.8s 保持 → 150ms 闭眼 → 100ms 保持 →
/// 200ms 恢复，6.25s 一个循环。
PetPose _idlePose(double elapsed, bool reduced) {
  const loop = 6.25;
  final t = reduced ? 0.0 : elapsed % loop;
  var body = 260.0;
  var eyeH = 49.0;
  var eyeCenterY = 96.5;
  if (t < 3.0) {
    // 初始静置
  } else if (t < 4.0) {
    body = _lerp(260, 272, _easeInOut((t - 3.0) / 1.0));
  } else if (t < 5.8) {
    body = 272;
  } else if (t < 5.95) {
    final p = _easeInOut((t - 5.8) / 0.15);
    body = _lerp(272, 260, p);
    eyeH = _lerp(49, 4, p);
    eyeCenterY = _lerp(96.5, 96, p);
  } else if (t < 6.05) {
    body = 260;
    eyeH = 4;
    eyeCenterY = 96;
  } else {
    final p = _easeInOut((t - 6.05) / 0.2);
    body = 260;
    eyeH = _lerp(4, 49, p);
    eyeCenterY = _lerp(96, 96.5, p);
  }
  return _single(
    width: body,
    height: body,
    eyes: <PetEye>[
      PetEye(center: Offset(124, eyeCenterY), size: Size(30, eyeH)),
      PetEye(center: Offset(194, eyeCenterY), size: Size(30, eyeH)),
    ],
  );
}

/// 思考：prototypeInteractions 顺序为 思考01 → 2 → 4 → 3 → 01，
/// 每段 900ms、INOUT_CUBIC。01/4 是 260 回中，2 是 280 看左，3 是 280 看右。
PetPose _thinkingPose(double elapsed, bool reduced) {
  const loop = 4 * _frameSeconds;
  final t = reduced ? 0.0 : elapsed % loop;
  const keys = <(double body, double dx)>[(260, 0), (280, -20), (260, 0), (280, 20)];
  final seg = ((t + 1e-9) / _frameSeconds).floor().clamp(0, 3);
  final local = _easeInOut(_snap01(t / _frameSeconds - seg));
  final a = keys[seg];
  final b = keys[(seg + 1) % 4];
  final body = _lerp(a.$1, b.$1, local);
  final dx = _lerp(a.$2, b.$2, local);
  return _single(
    width: body,
    height: body,
    eyes: <PetEye>[
      PetEye(center: Offset(124 + dx, 96.5), size: _kEyeSize),
      PetEye(center: Offset(194 + dx, 96.5), size: _kEyeSize),
    ],
  );
}

/// 倾听：2 帧、每段 900ms。身体放大到 280，两眼向中间聚焦。
PetPose _listeningPose(double elapsed, bool reduced) {
  const loop = 2 * _frameSeconds;
  final t = reduced ? 0.0 : elapsed % loop;
  final bool second = t >= _frameSeconds;
  final local = _easeInOut((second ? t - _frameSeconds : t) / _frameSeconds);
  // 第一段：初始 → 聚焦；第二段：聚焦 → 初始。
  final body = second ? _lerp(280, 260, local) : _lerp(260, 280, local);
  final inward = second ? _lerp(10, 0, local) : _lerp(0, 10, local);
  return _single(
    width: body,
    height: body,
    eyes: <PetEye>[
      PetEye(center: Offset(124 + inward, 96.5), size: _kEyeSize),
      PetEye(center: Offset(194 - inward, 96.5), size: _kEyeSize),
    ],
  );
}

/// 说话：prototypeInteractions 顺序为 轻 → 强 → 中 → 轻。
/// 每帧停留 100ms，过渡时长依次是 300ms / 220ms / 300ms，缓动 INOUT_CUBIC。
PetPose _speakingPose(double elapsed, bool reduced) {
  const loop = 0.1 + 0.3 + 0.1 + 0.22 + 0.1 + 0.3; // 1.12s
  final t = reduced ? 0.0 : elapsed % loop;
  // wave：0 轻、1 强、2 中；3 等价回到轻。dy：强 / 中整体上移 6。
  late double wave;
  late double dy;
  if (t < 0.1) {
    wave = 0;
    dy = 0;
  } else if (t < 0.4) {
    final u = _easeInOut((t - 0.1) / 0.3);
    wave = u;
    dy = _lerp(0, -6, u);
  } else if (t < 0.5) {
    wave = 1;
    dy = -6;
  } else if (t < 0.72) {
    final u = _easeInOut((t - 0.5) / 0.22);
    wave = 1 + u;
    dy = -6;
  } else if (t < 0.82) {
    wave = 2;
    dy = -6;
  } else {
    final u = _easeInOut((t - 0.82) / 0.3);
    wave = 2 + u;
    dy = _lerp(-6, 0, u);
  }
  return _single(
    center: Offset(160, 160 + dy),
    wave: wave,
    eyes: <PetEye>[
      PetEye(center: Offset(124, 96.5 + dy), size: _kEyeSize),
      PetEye(center: Offset(194, 96.5 + dy), size: _kEyeSize),
    ],
  );
}

/// 加载：加载-左 / 加载-右 各停留 100ms，过渡 600ms INOUT_CUBIC，1.4s 循环。
PetPose _loadingPose(double elapsed, bool reduced) {
  const loop = 0.1 + 0.6 + 0.1 + 0.6; // 1.4s
  final t = reduced ? 0.0 : elapsed % loop;
  late double p; // p = 1 为「加载-左」，p = 0 为「加载-右」。
  if (t < 0.1) {
    p = 1;
  } else if (t < 0.7) {
    p = 1 - _easeInOut((t - 0.1) / 0.6);
  } else if (t < 0.8) {
    p = 0;
  } else {
    p = _easeInOut((t - 0.8) / 0.6);
  }
  final centerY = _lerp(140, 160, p);
  final eyeL = _lerpOffset(const Offset(149, 122), const Offset(104, 156.5), p);
  final eyeR = _lerpOffset(const Offset(219, 122), const Offset(174, 156.5), p);
  final eyeSize = _lerpSize(const Size(40, 60), const Size(30, 49), p);
  return _single(
    center: Offset(160, centerY),
    eyes: <PetEye>[
      PetEye(center: eyeL, size: eyeSize),
      PetEye(center: eyeR, size: eyeSize),
    ],
  );
}

/// 张望：prototypeInteractions 顺序为 下 → 左下 → 左 → 上 → 右 → 右下，
/// 每段 900ms INOUT_CUBIC，6 段 5.4s 循环。
PetPose _lookAroundPose(double elapsed, bool reduced) {
  const keys = <(double body, double dxL, double dxR, double dy)>[
    (260, 0, 0, 110), // 下
    (260, -30, -30, 110), // 左下
    (280, -20, -20, 0), // 左
    (260, 0, 0, -20), // 上
    (280, 20, 20, 0), // 右
    (260, 30, 30, 110), // 右下
  ];
  const loop = 6 * _frameSeconds;
  final t = reduced ? 0.0 : elapsed % loop;
  final seg = ((t + 1e-9) / _frameSeconds).floor().clamp(0, 5);
  final local = _easeInOut(_snap01(t / _frameSeconds - seg));
  final a = keys[seg];
  final b = keys[(seg + 1) % 6];
  final body = _lerp(a.$1, b.$1, local);
  final dxL = _lerp(a.$2, b.$2, local);
  final dxR = _lerp(a.$3, b.$3, local);
  final dy = _lerp(a.$4, b.$4, local);
  return _single(
    width: body,
    height: body,
    eyes: <PetEye>[
      PetEye(center: Offset(124 + dxL, 96.5 + dy), size: _kEyeSize),
      PetEye(center: Offset(194 + dxR, 96.5 + dy), size: _kEyeSize),
    ],
  );
}

/// 疑惑歪头（curious）：初始 → 歪头 15°（两眼旋转并错落），停留后再回正。
PetPose _curiousPose(double elapsed, bool reduced) {
  const loop = 3.6;
  final t = reduced ? 1.0 : elapsed % loop;
  double p;
  if (!reduced && t < 0.9) {
    p = _easeInOut(t / 0.9);
  } else if (!reduced && t < 2.7) {
    p = 1;
  } else if (!reduced) {
    p = 1 - _easeInOut((t - 2.7) / 0.9);
  } else {
    p = 1;
  }
  const angle = 15 * math.pi / 180;
  final eyeLLeft = _lerpOffset(const Offset(124, 96.5), const Offset(124, 86.5), p);
  final eyeRLeft = _lerpOffset(const Offset(194, 96.5), const Offset(194, 116.5), p);
  return _single(
    eyes: <PetEye>[
      PetEye(center: eyeLLeft, size: _kEyeSize, rotation: angle * p),
      PetEye(center: eyeRLeft, size: _kEyeSize, rotation: angle * p),
    ],
  );
}

/// 出错：惊缩瞪眼（两只 30×15 椭圆向内倾斜 ±25°），随后恢复。
PetPose _errorPose(double elapsed, bool reduced) {
  const loop = 2.4;
  final t = reduced ? 0.4 : elapsed % loop;
  double p;
  if (t < 0.22) {
    p = _easeOutCubic(t / 0.22);
  } else if (t < 1.5) {
    p = 1;
  } else if (t < 1.85) {
    p = 1 - _easeInOut((t - 1.5) / 0.35);
  } else {
    p = 0;
  }
  const angle = 25 * math.pi / 180;
  final cL = _lerpOffset(const Offset(124, 96.5), const Offset(124, 79.5), p);
  final cR = _lerpOffset(const Offset(194, 96.5), const Offset(194, 79.5), p);
  final size = _lerpSize(_kEyeSize, const Size(30, 15), p);
  return _single(
    eyes: <PetEye>[
      PetEye(center: cL, size: size, rotation: angle * p),
      PetEye(center: cR, size: size, rotation: -angle * p),
    ],
  );
}

/// 开心庆祝：笑眼跃起 + 四角 13×13 黄色圆点。
PetPose _happyPose(double elapsed, bool reduced) {
  const loop = 1.8;
  final t = reduced ? 0.3 : elapsed % loop;
  double jump;
  if (t < 0.22) {
    jump = _easeOutCubic(t / 0.22);
  } else if (t < 0.34) {
    jump = 1;
  } else if (t < 0.56) {
    jump = 1 - _easeInOut((t - 0.34) / 0.22);
  } else {
    jump = 0;
  }
  final bodyCenter = Offset(160 + 10 * jump, 160 - 20 * jump);
  final dots = <Offset>[
    const Offset(25.5, 35.5),
    const Offset(306.5, 48.5),
    const Offset(293.5, 286.5),
    const Offset(28.5, 286.5),
  ];
  return _single(
    center: bodyCenter,
    eyes: <PetEye>[
      PetEye(center: bodyCenter + const Offset(-31, 2), size: const Size(40, 18), smile: 1),
      PetEye(center: bodyCenter + const Offset(39, 2), size: const Size(40, 18), smile: 1),
    ],
    spots: <PetSpot>[
      for (final d in dots) PetSpot(center: d, radius: 6.5, color: PetColors.spark, opacity: 0.65 + 0.35 * jump),
    ],
  );
}

/// 完成：向上轻跳 20 并眨眼，再落定。
PetPose _completedPose(double elapsed, bool reduced) {
  const loop = 1.8;
  final t = reduced ? 0.28 : elapsed % loop;
  double jump;
  double blink;
  if (t < 0.22) {
    jump = _easeOutCubic(t / 0.22);
    blink = _easeInOut((t / 0.14).clamp(0.0, 1.0));
  } else if (t < 0.34) {
    jump = 1;
    blink = 1;
  } else if (t < 0.56) {
    final u = (t - 0.34) / 0.22;
    jump = 1 - _easeInOut(u);
    blink = 1 - _easeInOut((u / 0.7).clamp(0.0, 1.0));
  } else {
    jump = 0;
    blink = 0;
  }
  final bodyCenter = Offset(160, 160 - 20 * jump);
  final eyeSize = Size(30, _lerp(49, 4, blink));
  return _single(
    center: bodyCenter,
    eyes: <PetEye>[
      PetEye(center: bodyCenter + Offset(_kEyeLeft.dx, _kEyeLeft.dy - 0.5 * blink), size: eyeSize),
      PetEye(center: bodyCenter + Offset(_kEyeRight.dx, _kEyeRight.dy - 0.5 * blink), size: eyeSize),
    ],
  );
}

/// 告别：闭眼 → 缩到 78 并淡出，一次播完保持透明。
PetPose _goodbyePose(double elapsed, bool reduced) {
  if (reduced) {
    return _single(
      eyes: <PetEye>[
        PetEye(center: const Offset(124, 96.5), size: const Size(30, 5)),
        PetEye(center: const Offset(194, 96.5), size: const Size(30, 5)),
      ],
    );
  }
  if (elapsed < 2.1) {
    final p = _easeInOut((elapsed - 0.7) / 0.7);
    final eye = Size(30, _lerp(49, 5, p));
    return _single(
      eyes: <PetEye>[
        PetEye(center: const Offset(124, 96.5), size: eye),
        PetEye(center: const Offset(194, 96.5), size: eye),
      ],
    );
  }
  final p = _easeInOut((elapsed - 2.1) / 1.2);
  final body = _lerp(260, 78, p);
  final opacity = 1 - _easeInOut(((p - 0.35) / 0.65).clamp(0.0, 1.0));
  final eyeSize = Size(_lerp(30, 9, p), _lerp(5, 1.5, p));
  return _single(
    width: body,
    height: body,
    opacity: opacity,
    eyes: <PetEye>[
      PetEye(
        center: _lerpOffset(const Offset(124, 96.5), const Offset(149.2, 140.95), p),
        size: eyeSize,
        opacity: opacity,
      ),
      PetEye(
        center: _lerpOffset(const Offset(194, 96.5), const Offset(170.2, 140.95), p),
        size: eyeSize,
        opacity: opacity,
      ),
    ],
  );
}

/// 唤醒：闭眼缩到 240 → 睁眼弹回 260。
PetPose _wakePose(double elapsed, bool reduced) {
  if (reduced) {
    return _single(eyes: _eyes());
  }
  if (elapsed < PetController.wakeSeconds) {
    final q = _easeInOut(elapsed / PetController.wakeSeconds);
    final body = 240 + 20 * q;
    final eyeH = _lerp(4, 49, q);
    final eyeY = _lerp(96, 96.5, q);
    return _single(
      width: body,
      height: body,
      eyes: <PetEye>[
        PetEye(center: Offset(124, eyeY), size: Size(30, eyeH)),
        PetEye(center: Offset(194, eyeY), size: Size(30, eyeH)),
      ],
    );
  }
  return _single(eyes: _eyes());
}

/// 被戳：快速压成 230×260 并闭眼，再带回弹恢复。
PetPose _pokedPose(double elapsed, bool reduced) {
  double c;
  if (reduced) {
    c = 1;
  } else if (elapsed < 0.15) {
    c = _easeInOut(elapsed / 0.15);
  } else if (elapsed < 0.85) {
    c = 1;
  } else {
    c = 1 - _easeOutCubic((elapsed - 0.85) / 0.45);
  }
  final e = _clamp01(c);
  final bodyCenter = Offset(160, 160 + 10 * c);
  final width = 260 - 30 * c;
  final eyeL = _lerpOffset(const Offset(124, 96.5), const Offset(129, 160), e);
  final eyeR = _lerpOffset(const Offset(194, 96.5), const Offset(199, 160), e);
  final eyeSize = _lerpSize(_kEyeSize, const Size(28, 10), e);
  return _single(
    center: bodyCenter,
    width: width,
    height: 260,
    eyes: <PetEye>[
      PetEye(center: eyeL, size: eyeSize),
      PetEye(center: eyeR, size: eyeSize),
    ],
  );
}

/// 睡觉：身体下沉 14，闭眼。
PetPose _sleepingPose() => _single(
  center: const Offset(160, 174),
  eyes: const <PetEye>[
    PetEye(center: Offset(124, 112), size: Size(30, 4)),
    PetEye(center: Offset(194, 112), size: Size(30, 4)),
  ],
);

/// 工具调用：Flow 3 圆 / 圆角方 / 三角 / 波浪星四组随机变换。
///
/// 同一 [toolSeed] 与 [elapsed] 永远解析出同一帧；工具眼睛始终固定在
/// (124, 156.5) / (194, 156.5)。减少动画时停在当前种子对应的首帧。
PetPose _toolPose(double elapsed, bool reducedMotion, int toolSeed, double toolRetraction) {
  final retraction = toolRetraction.isFinite ? toolRetraction.clamp(0.0, 1.0).toDouble() : 0.0;
  if (retraction >= 1) {
    // 完全收回：默认圆形 + 待机眼睛位置，与 idle 初始帧一致。
    return _single(eyes: _eyes());
  }
  final base = resolveToolMorphFrame(elapsed, toolSeed: toolSeed, reducedMotion: reducedMotion);
  final frame = retraction <= 0 ? base : retractToolMorphFrame(base, retraction);
  final bounds = frame.path.getBounds();
  final eyeY = _lerp(_kToolEyeLeft.dy, _kCenter.dy + _kEyeLeft.dy, retraction);
  return PetPose(
    actors: <PetActor>[
      PetActor(
        center: bounds.center,
        width: bounds.width,
        height: bounds.height,
        bodyPath: frame.path,
        bodyGradientCenter: frame.gradientCenter,
        bodyGradientRadius: frame.gradientRadius,
        eyes: <PetEye>[
          PetEye(center: Offset(_kToolEyeLeft.dx, eyeY), size: _kEyeSize),
          PetEye(center: Offset(_kToolEyeRight.dx, eyeY), size: _kEyeSize),
        ],
      ),
    ],
  );
}

/// Chat 初始化：单球转圈。一个大球（直径 130）沿半径 64 的圆轨道公转，
/// 与三球分身的 agents 明显区分；[loading] 仍保留给 Live 的左右加载。
PetPose _spinPose(double elapsed, bool reducedMotion) {
  final t = reducedMotion || !elapsed.isFinite || elapsed <= 0 ? 0.0 : elapsed % _spinPeriod;
  final angle = -math.pi / 2 + t / _spinPeriod * 2 * math.pi;
  final center = Offset(
    _kCenter.dx + math.cos(angle) * _spinOrbitRadius,
    _kCenter.dy + math.sin(angle) * _spinOrbitRadius,
  );
  final scale = _spinBallDiameter / 260;
  final eyeSize = Size(_kEyeSize.width * scale, _kEyeSize.height * scale);
  return _single(
    center: center,
    width: _spinBallDiameter,
    height: _spinBallDiameter,
    eyes: <PetEye>[
      PetEye(center: center + Offset(_kEyeLeft.dx * scale, _kEyeLeft.dy * scale), size: eyeSize),
      PetEye(center: center + Offset(_kEyeRight.dx * scale, _kEyeRight.dy * scale), size: eyeSize),
    ],
  );
}

// ── 多子代理三球 ──────────────────────────────────────────────────────────

class _AgentBall {
  const _AgentBall({
    required this.center,
    required this.diameter,
    required this.eyeL,
    required this.eyeR,
    required this.eyeSize,
  });

  final Offset center;
  final double diameter;
  final Offset eyeL;
  final Offset eyeR;
  final Size eyeSize;

  _AgentBall lerpTo(_AgentBall other, double t) => _AgentBall(
    center: _lerpOffset(center, other.center, t),
    diameter: _lerp(diameter, other.diameter, t),
    eyeL: _lerpOffset(eyeL, other.eyeL, t),
    eyeR: _lerpOffset(eyeR, other.eyeR, t),
    eyeSize: _lerpSize(eyeSize, other.eyeSize, t),
  );

  PetActor toActor({double eyeOpacity = 1, double bodyOpacity = 1}) => PetActor(
    center: center,
    width: diameter,
    height: diameter,
    opacity: bodyOpacity,
    eyes: <PetEye>[
      PetEye(center: eyeL, size: eyeSize, opacity: eyeOpacity),
      PetEye(center: eyeR, size: eyeSize, opacity: eyeOpacity),
    ],
  );
}

// 三球在六个槽位之间循环转动：上小(P0) → 右上中(P1) → 右下大(P2) → 下大(P3) →
// 左下大(P4) → 左上中(P5)，数值取自设计稿 Frame46 / 47 / 48 的身份轨迹。
const _AgentBall _agentsTop = _AgentBall(
  center: Offset(160, 102),
  diameter: 58.5,
  eyeL: Offset(151.9, 111.213),
  eyeR: Offset(167.65, 111.213),
  eyeSize: Size(6.75, 11.025),
);
const _AgentBall _agentsRightTop = _AgentBall(
  center: Offset(245, 138),
  diameter: 68.25,
  eyeL: Offset(225.551, 148.748),
  eyeR: Offset(243.926, 148.748),
  eyeSize: Size(7.875, 12.8625),
);
const _AgentBall _agentsRight = _AgentBall(
  center: Offset(245, 209),
  diameter: 78,
  eyeL: Offset(224.2, 197.95),
  eyeR: Offset(245.2, 197.95),
  eyeSize: Size(9, 14.7),
);
const _AgentBall _agentsBottom = _AgentBall(
  center: Offset(160, 245),
  diameter: 78,
  eyeL: Offset(149.2, 233.95),
  eyeR: Offset(170.2, 233.95),
  eyeSize: Size(9, 14.7),
);
const _AgentBall _agentsLeft = _AgentBall(
  center: Offset(75, 209),
  diameter: 78,
  eyeL: Offset(74.2, 197.95),
  eyeR: Offset(95.2, 197.95),
  eyeSize: Size(9, 14.7),
);
const _AgentBall _agentsLeftTop = _AgentBall(
  center: Offset(75, 138),
  diameter: 68.25,
  eyeL: Offset(74.3, 143.331),
  eyeR: Offset(92.675, 143.331),
  eyeSize: Size(7.875, 12.8625),
);

/// 六个槽位：Frame46 每步 +1，Frame47 每步 +2，Frame48 每步 +4。
const List<_AgentBall> _agentSlots = <_AgentBall>[
  _agentsTop,
  _agentsRightTop,
  _agentsRight,
  _agentsBottom,
  _agentsLeft,
  _agentsLeftTop,
];

/// 三球循环：prototypeInteractions 顺序为 01 → 4 → 2 → 5 → 3 → 6 → 01，
/// 每段 500ms、LINEAR；三球按 Frame46 / 47 / 48 各自身份逐槽位插值，持续转圈。
PetPose _agentsLoopPose(double elapsed, bool reduced) {
  const segment = 0.5;
  const loop = 6 * segment; // 3.0s
  if (reduced) {
    return PetPose(actors: <PetActor>[_agentSlots[0].toActor(), _agentSlots[2].toActor(), _agentSlots[4].toActor()]);
  }
  final t = elapsed % loop;
  // 容差避免 0.6 + 0.5 这类浮点边界落到上一段末尾。
  final seg = ((t + 1e-9) / segment).floor().clamp(0, 5);
  final local = _snap01((t - seg * segment) / segment); // LINEAR
  return PetPose(
    actors: <PetActor>[
      for (final identityOffset in <int>[0, 2, 4])
        _agentSlots[(seg + identityOffset) % 6].lerpTo(_agentSlots[(seg + identityOffset + 1) % 6], local).toActor(),
    ],
  );
}

const _AgentBall _splitLeft = _AgentBall(
  center: Offset(55.5, 160),
  diameter: 91,
  eyeL: Offset(42.9, 158.75),
  eyeR: Offset(67.4, 158.75),
  eyeSize: Size(10.5, 17.1),
);
const _AgentBall _splitCenter = _AgentBall(
  center: Offset(160, 160),
  diameter: 91,
  eyeL: Offset(147.4, 158.75),
  eyeR: Offset(171.9, 158.75),
  eyeSize: Size(10.5, 17.1),
);
const _AgentBall _splitRight = _AgentBall(
  center: Offset(264.5, 160),
  diameter: 91,
  eyeL: Offset(251.9, 158.75),
  eyeR: Offset(276.4, 158.75),
  eyeSize: Size(10.5, 17.1),
);

_AgentBall _baseAsBall() => const _AgentBall(
  center: Offset(160, 160),
  diameter: 260,
  eyeL: Offset(124, 96.5),
  eyeR: Offset(194, 96.5),
  eyeSize: Size(30, 49),
);

/// 进入多子代理：0-0.3s 分身成横排三球，0.3-0.6s 散成正三角。
PetPose _agentsEnterPose(double p) {
  final e = _easeInOut(_clamp01(p));
  final base = _baseAsBall();
  final horizontal = <_AgentBall>[_splitLeft, _splitCenter, _splitRight];
  if (e < 0.5) {
    final t = _easeInOut(e / 0.5);
    return PetPose(actors: <PetActor>[for (final ball in horizontal) base.lerpTo(ball, t).toActor()]);
  }
  final t = _easeInOut((e - 0.5) / 0.5);
  final target = <_AgentBall>[_agentsLeft, _agentsTop, _agentsRight];
  return PetPose(actors: <PetActor>[for (var i = 0; i < 3; i++) horizontal[i].lerpTo(target[i], t).toActor()]);
}

/// 合体：三球向中心聚拢并放大，最后合成一个完整主体（供 controllers / mini 复用）。
PetPose buildAgentsMergePose(double progress) {
  final p = _clamp01(progress);
  final e = _easeInOut(p);
  final balls = <_AgentBall>[_agentsLeft, _agentsTop, _agentsRight];
  final mainCenter = _kCenter;
  final mainOpacity = _smooth(((p - 0.35) / 0.5).clamp(0.0, 1.0));
  final ballOpacity = 1 - _smooth(((p - 0.55) / 0.35).clamp(0.0, 1.0));
  final actors = <PetActor>[];
  if (ballOpacity > 0.001) {
    for (final ball in balls) {
      final center = _lerpOffset(ball.center, mainCenter, e);
      final diameter = _lerp(ball.diameter, 260, e);
      final eyeL = _lerpOffset(ball.eyeL, const Offset(124, 96.5), e);
      final eyeR = _lerpOffset(ball.eyeR, const Offset(194, 96.5), e);
      final eyeSize = _lerpSize(ball.eyeSize, _kEyeSize, e);
      final eyeOpacity = ballOpacity * (1 - _smooth(((p - 0.22) / 0.35).clamp(0.0, 1.0)));
      actors.add(
        PetActor(
          center: center,
          width: diameter,
          height: diameter,
          opacity: ballOpacity,
          eyes: <PetEye>[
            PetEye(center: eyeL, size: eyeSize, opacity: eyeOpacity),
            PetEye(center: eyeR, size: eyeSize, opacity: eyeOpacity),
          ],
        ),
      );
    }
  }
  if (mainOpacity > 0.001) {
    actors.add(
      PetActor(
        center: mainCenter,
        width: 260,
        height: 260,
        opacity: mainOpacity,
        eyes: <PetEye>[
          PetEye(center: const Offset(124, 96.5), size: _kEyeSize, opacity: mainOpacity),
          PetEye(center: const Offset(194, 96.5), size: _kEyeSize, opacity: mainOpacity),
        ],
      ),
    );
  }
  return PetPose(actors: actors);
}

/// 拖拽姿态：身体沿拖拽方向拉伸，眼睛压成横缝；回弹时反向挤压。
PetPose _dragPose(PetController c) {
  final s = c.dragStretch.clamp(-0.6, 1.25).toDouble();
  final width = 260 * (1 - 0.115 * s);
  final height = 260 * (1 + 0.115 * s);
  final center = _kCenter + c.dragOffset;
  final k = _clamp01(s);
  final eyeSize = _lerpSize(_kEyeSize, const Size(28, 10), k);
  final offL = _lerpOffset(_kEyeLeft, const Offset(-31, 0), k);
  final offR = _lerpOffset(_kEyeRight, const Offset(39, 0), k);
  return _single(
    center: center,
    width: width,
    height: height,
    rotation: c.dragAngle,
    eyes: <PetEye>[
      PetEye(center: center + offL, size: eyeSize),
      PetEye(center: center + offR, size: eyeSize),
    ],
  );
}

// ───────────────────────────────────────────────────────────────────────────
// 统一姿态入口
// ───────────────────────────────────────────────────────────────────────────

/// 按情绪与已播放时间生成姿态；[reducedMotion] 时停在静帧或关键表情帧。
///
/// [toolSeed] 供上层传入，用于决定工具 Flow 3 随机形状序列；纯函数按
/// `elapsed + toolSeed` 决定帧，不逐帧随机。
///
/// [toolRetraction] 仅在 [PetMood.tool] 生效：0..1 将当前工具帧（其原始
/// 相位仍只由 `elapsed + toolSeed` 决定，不动 [time]）平滑收回到默认圆形，
/// 1 时眼睛回到待机位置。
PetPose buildMoodPose(
  PetMood mood, {
  double elapsed = 0,
  double time = 0,
  bool reducedMotion = false,
  int toolSeed = 0,
  double toolRetraction = 0,
}) {
  switch (mood) {
    case PetMood.idle:
      return _idlePose(elapsed, reducedMotion);
    case PetMood.thinking:
      return _thinkingPose(elapsed, reducedMotion);
    case PetMood.listening:
      return _listeningPose(elapsed, reducedMotion);
    case PetMood.speaking:
      return _speakingPose(elapsed, reducedMotion);
    case PetMood.loading:
      return _loadingPose(elapsed, reducedMotion);
    case PetMood.spin:
      return _spinPose(elapsed, reducedMotion);
    case PetMood.happy:
      return _happyPose(elapsed, reducedMotion);
    case PetMood.curious:
      return _curiousPose(elapsed, reducedMotion);
    case PetMood.alert:
      return _errorPose(elapsed, reducedMotion);
    case PetMood.completed:
      return _completedPose(elapsed, reducedMotion);
    case PetMood.goodbye:
      return _goodbyePose(elapsed, reducedMotion);
    case PetMood.wake:
      return _wakePose(elapsed, reducedMotion);
    case PetMood.tool:
      return _toolPose(elapsed, reducedMotion, toolSeed, toolRetraction);
    case PetMood.agents:
      if (reducedMotion || elapsed >= 0.6) {
        return _agentsLoopPose(elapsed - 0.6, reducedMotion);
      }
      return _agentsEnterPose(elapsed / 0.6);
    case PetMood.sleeping:
      return _sleepingPose();
    case PetMood.poked:
      return _pokedPose(elapsed, reducedMotion);
    case PetMood.lookAround:
      return _lookAroundPose(elapsed, reducedMotion);
  }
}

PetPose _shiftEyes(PetPose pose, Offset delta) => PetPose(
  opacity: pose.opacity,
  spots: pose.spots,
  actors: <PetActor>[
    for (final actor in pose.actors)
      PetActor(
        center: actor.center,
        width: actor.width,
        height: actor.height,
        rotation: actor.rotation,
        cornerRadius: actor.cornerRadius,
        wave: actor.wave,
        bodyPath: actor.bodyPath,
        bodyGradientCenter: actor.bodyGradientCenter,
        bodyGradientRadius: actor.bodyGradientRadius,
        opacity: actor.opacity,
        eyes: <PetEye>[for (final eye in actor.eyes) eye.copyWith(center: eye.center + delta)],
      ),
  ],
);

/// 由控制器当前状态生成完整姿态（包含拖拽覆盖、合体过渡与视线跟随）。
PetPose buildControllerPose(PetController controller) {
  if (controller.dragActive) {
    return _dragPose(controller);
  }
  if (controller.merging && !controller.reducedMotion) {
    return buildAgentsMergePose(controller.mergeProgress);
  }
  final mood = controller.mood;
  final elapsed = controller.moodElapsed;
  final looking =
      mood == PetMood.idle &&
      !controller.pointerActive &&
      !controller.reducedMotion &&
      elapsed >= 12.5 &&
      elapsed < 17.9;
  final pose = buildMoodPose(
    looking ? PetMood.lookAround : mood,
    elapsed: looking ? elapsed - 12.5 : elapsed,
    time: controller.time,
    reducedMotion: controller.reducedMotion,
  );
  final canFollow = switch (mood) {
    PetMood.idle ||
    PetMood.wake ||
    PetMood.listening ||
    PetMood.speaking ||
    PetMood.thinking ||
    PetMood.loading ||
    PetMood.lookAround ||
    PetMood.curious ||
    PetMood.happy => true,
    _ => false,
  };
  if (!canFollow || (controller.lookX.abs() < 0.001 && controller.lookY.abs() < 0.001)) return pose;
  return _shiftEyes(pose, Offset(controller.lookX * 8, controller.lookY * 10));
}

// ───────────────────────────────────────────────────────────────────────────
// 绘制
// ───────────────────────────────────────────────────────────────────────────

Paint _bodyPaint(double opacity, double radius) => _bodyPaintAt(opacity, Offset.zero, radius);

Paint _bodyPaintAt(double opacity, Offset center, double radius) {
  final rect = Rect.fromCircle(center: center, radius: radius);
  return Paint()
    ..shader = RadialGradient(
      colors: <Color>[
        PetColors.bodyCore.withValues(alpha: opacity),
        PetColors.bodyEdge.withValues(alpha: opacity),
      ],
      stops: const <double>[0, 1],
    ).createShader(rect);
}

void _paintActor(Canvas canvas, PetActor actor) {
  if (actor.opacity <= 0) return;

  // 说话波浪星形画在主体后方，圆心固定在画布中心，和主体共用同款径向渐变。
  if (actor.wave >= 0) {
    canvas.save();
    canvas.translate(_kCenter.dx, _kCenter.dy);
    final wavePaint = _bodyPaint(actor.opacity, 145);
    canvas.drawPath(_buildWavePath(actor.wave), wavePaint);
    canvas.restore();
  }

  if (actor.bodyPath != null) {
    // 工具 Flow 3：直接绘制 320×320 画布坐标下的原稿矢量轮廓。
    final center = actor.bodyGradientCenter ?? _kCenter;
    final radius = actor.bodyGradientRadius ?? 130;
    canvas.drawPath(actor.bodyPath!, _bodyPaintAt(actor.opacity, center, radius));
  } else {
    // 主体：默认圆角 130（圆 / 竖向胶囊 / 圆角方）。
    canvas.save();
    canvas.translate(actor.center.dx, actor.center.dy);
    if (actor.rotation != 0) canvas.rotate(actor.rotation);
    canvas.scale(actor.width / 260, actor.height / 260);
    final paint = _bodyPaint(actor.opacity, 130);
    final radius = math.min(actor.cornerRadius, 130.0);
    if (radius >= 130) {
      canvas.drawCircle(Offset.zero, 130, paint);
    } else {
      final rect = Rect.fromCircle(center: Offset.zero, radius: 130);
      canvas.drawRRect(RRect.fromRectAndRadius(rect, Radius.circular(radius)), paint);
    }
    canvas.restore();
  }

  // 眼睛
  for (final eye in actor.eyes) {
    if (eye.opacity <= 0) continue;
    if (eye.smile > 0) {
      canvas.save();
      canvas.translate(eye.center.dx, eye.center.dy);
      if (eye.rotation != 0) canvas.rotate(eye.rotation);
      canvas.scale(eye.size.width / 40, eye.size.height / 18);
      canvas.translate(-20, -9);
      final smilePaint = Paint()..color = PetColors.eye.withValues(alpha: eye.opacity * eye.smile);
      canvas.drawPath(_smilePath, smilePaint);
      canvas.restore();
    }
    if (eye.smile < 1) {
      canvas.save();
      canvas.translate(eye.center.dx, eye.center.dy);
      if (eye.rotation != 0) canvas.rotate(eye.rotation);
      final oval = Rect.fromCenter(center: Offset.zero, width: eye.size.width, height: eye.size.height);
      final eyePaint = Paint()..color = PetColors.eye.withValues(alpha: eye.opacity * (1 - eye.smile));
      canvas.drawOval(oval, eyePaint);
      canvas.restore();
    }
  }
}

void _paintPose(Canvas canvas, PetPose pose) {
  for (final actor in pose.actors) {
    _paintActor(canvas, actor);
  }
  for (final spot in pose.spots) {
    final alpha = (spot.opacity * pose.opacity).clamp(0.0, 1.0).toDouble();
    if (alpha <= 0) continue;
    canvas.drawCircle(spot.center, spot.radius, Paint()..color = spot.color.withValues(alpha: alpha));
  }
}

/// 把 320×320 姿态居中绘制到任意尺寸（保持比例，不拉伸变形）。
void paintPetPoseInSize(Canvas canvas, Size size, PetPose pose) {
  final side = math.min(size.width, size.height);
  if (side <= 0) return;
  final scale = side / _kCanvas;
  canvas.save();
  canvas.translate((size.width - side) / 2, (size.height - side) / 2);
  canvas.scale(scale);
  _paintPose(canvas, pose);
  canvas.restore();
}

/// 居中绘制静态待机形象，供消息飞行过渡（pet_flight）复用。
void paintPetStill(Canvas canvas, Size size) {
  paintPetPoseInSize(canvas, size, buildMoodPose(PetMood.idle, elapsed: 0, reducedMotion: true));
}

/// [PetView] 使用的统一绘制器：监听控制器重绘，按当前状态生成姿态。
class PetPainter extends CustomPainter {
  PetPainter({required this.controller}) : super(repaint: controller);

  final PetController controller;

  @override
  void paint(Canvas canvas, Size size) {
    paintPetPoseInSize(canvas, size, buildControllerPose(controller));
  }

  @override
  bool shouldRepaint(PetPainter oldDelegate) => oldDelegate.controller != controller;
}
