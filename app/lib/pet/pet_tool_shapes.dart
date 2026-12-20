import 'dart:ui';

import 'package:flutter/foundation.dart';

/// Flow 3 的四组主形状：圆、圆角方、三角、波浪星。
///
/// 每组还带两张膨胀 / 收缩变形帧，路径均取自设计稿 fig.json 的实际矢量
/// 轮廓（已叠加子节点变换并把原点归一到 320×320 画布左上角）。
enum PetToolShapeKind { circle, square, triangle, star }

/// 一张设计稿工具形状帧的源矢量。
@immutable
class PetToolShapeSource {
  const PetToolShapeSource({
    required this.kind,
    required this.frame,
    required this.path,
    required this.gradientCenter,
    required this.gradientRadius,
  });

  final PetToolShapeKind kind;

  /// 对应设计稿的 Frame 编号，便于测试与调试定位。
  final int frame;

  /// 320×320 画布绝对坐标下的实际矢量路径。
  final Path path;

  /// 径向渐变中心（设计稿各形状的渐变中心略有不同）。
  final Offset gradientCenter;

  final double gradientRadius;
}

/// 圆 · 标准帧 Frame 25 / 44。
final PetToolShapeSource toolCircleNormalSource = PetToolShapeSource(
  kind: PetToolShapeKind.circle,
  frame: 25,
  path: _buildCircleNormal(),
  gradientCenter: const Offset(160, 160),
  gradientRadius: 130,
);

/// 圆 · 收缩帧 Frame 45（240 直径）。
final PetToolShapeSource toolCircleSmallSource = PetToolShapeSource(
  kind: PetToolShapeKind.circle,
  frame: 45,
  path: _buildCircleSmall(),
  gradientCenter: const Offset(160, 160),
  gradientRadius: 120,
);

/// 圆角方 · 标准帧 Frame 22 / 24 / 38。
final PetToolShapeSource toolSquareNormalSource = PetToolShapeSource(
  kind: PetToolShapeKind.square,
  frame: 22,
  path: _buildSquareNormal(),
  gradientCenter: const Offset(160, 160),
  gradientRadius: 130,
);

/// 圆角方 · 膨胀帧 Frame 23。
final PetToolShapeSource toolSquareBulgeSource = PetToolShapeSource(
  kind: PetToolShapeKind.square,
  frame: 23,
  path: _buildSquareBulge(),
  gradientCenter: const Offset(160, 160),
  gradientRadius: 130,
);

/// 圆角方 · 收缩 / 凹边帧 Frame 39。
final PetToolShapeSource toolSquarePinchSource = PetToolShapeSource(
  kind: PetToolShapeKind.square,
  frame: 39,
  path: _buildSquarePinch(),
  gradientCenter: const Offset(160, 160),
  gradientRadius: 130,
);

/// 三角 · 标准帧 Frame 27 / 30 / 40。
final PetToolShapeSource toolTriangleNormalSource = PetToolShapeSource(
  kind: PetToolShapeKind.triangle,
  frame: 27,
  path: _buildTriangleNormal(),
  gradientCenter: const Offset(160, 172),
  gradientRadius: 187.5,
);

/// 三角 · 底部膨胀帧 Frame 33 / 34。
final PetToolShapeSource toolTriangleBulgeSource = PetToolShapeSource(
  kind: PetToolShapeKind.triangle,
  frame: 33,
  path: _buildTriangleBulge(),
  gradientCenter: const Offset(160, 172),
  gradientRadius: 187.5,
);

/// 三角 · 深度膨胀帧 Frame 29。
final PetToolShapeSource toolTriangleDeepBulgeSource = PetToolShapeSource(
  kind: PetToolShapeKind.triangle,
  frame: 29,
  path: _buildTriangleDeepBulge(),
  gradientCenter: const Offset(160, 172),
  gradientRadius: 187.5,
);

/// 三角 · 收缩 / 凹底帧 Frame 41。
final PetToolShapeSource toolTrianglePinchSource = PetToolShapeSource(
  kind: PetToolShapeKind.triangle,
  frame: 41,
  path: _buildTrianglePinch(),
  gradientCenter: const Offset(160, 172),
  gradientRadius: 187.5,
);

/// 波浪星 · 标准帧 Frame 28 / 32 / 42。
final PetToolShapeSource toolStarNormalSource = PetToolShapeSource(
  kind: PetToolShapeKind.star,
  frame: 28,
  path: _buildStarNormal(),
  gradientCenter: const Offset(160, 162.5),
  gradientRadius: 148.75,
);

/// 波浪星 · 膨胀帧 Frame 31。
final PetToolShapeSource toolStarExpandedSource = PetToolShapeSource(
  kind: PetToolShapeKind.star,
  frame: 31,
  path: _buildStarExpanded(),
  gradientCenter: const Offset(160, 162.5),
  gradientRadius: 148.75,
);

/// 波浪星 · 收缩帧 Frame 43。
final PetToolShapeSource toolStarContractedSource = PetToolShapeSource(
  kind: PetToolShapeKind.star,
  frame: 43,
  path: _buildStarContracted(),
  gradientCenter: const Offset(160, 162.5),
  gradientRadius: 148.75,
);

// ── 原始矢量路径（Frame 坐标已归一为 320×320 画布坐标）────────────────────

Path _buildCircleNormal() => Path()
  ..moveTo(30, 160)
  ..cubicTo(30, 88.203, 88.203, 30, 160, 30)
  ..lineTo(160, 30)
  ..cubicTo(231.797, 30, 290, 88.203, 290, 160)
  ..lineTo(290, 160)
  ..cubicTo(290, 231.797, 231.797, 290, 160, 290)
  ..lineTo(160, 290)
  ..cubicTo(88.203, 290, 30, 231.797, 30, 160)
  ..lineTo(30, 160)
  ..close();

Path _buildCircleSmall() => Path()
  ..moveTo(40, 160)
  ..cubicTo(40, 93.726, 93.726, 40, 160, 40)
  ..lineTo(160, 40)
  ..cubicTo(226.274, 40, 280, 93.726, 280, 160)
  ..lineTo(280, 160)
  ..cubicTo(280, 226.274, 226.274, 280, 160, 280)
  ..lineTo(160, 280)
  ..cubicTo(93.726, 280, 40, 226.274, 40, 160)
  ..lineTo(40, 160)
  ..close();

Path _buildSquareNormal() => Path()
  ..moveTo(30, 78)
  ..cubicTo(30, 51.49, 51.49, 30, 78, 30)
  ..lineTo(160, 30)
  ..lineTo(242, 30)
  ..cubicTo(268.51, 30, 290, 51.49, 290, 78)
  ..lineTo(290, 160)
  ..lineTo(290, 242)
  ..cubicTo(290, 268.51, 268.51, 290, 242, 290)
  ..lineTo(160, 290)
  ..lineTo(78, 290)
  ..cubicTo(51.49, 290, 30, 268.51, 30, 242)
  ..lineTo(30, 160)
  ..lineTo(30, 78)
  ..close();

Path _buildSquareBulge() => Path()
  ..moveTo(30, 78)
  ..cubicTo(37, 53.5, 53.5, 35, 78, 30)
  ..cubicTo(102.5, 25, 112.5, 11.5, 160, 11.5)
  ..cubicTo(207.5, 11.5, 216.5, 23.5, 242, 30)
  ..cubicTo(267.5, 36.5, 284, 53.5, 290, 78)
  ..cubicTo(296, 102.5, 308, 111.5, 308.5, 160)
  ..cubicTo(309, 208.5, 296, 216, 290, 242)
  ..cubicTo(284, 268, 267.5, 283.5, 242, 290)
  ..cubicTo(216.5, 296.5, 207.5, 308.5, 160, 308.5)
  ..cubicTo(112.5, 308.5, 102.5, 295.5, 78, 290)
  ..cubicTo(53.5, 284.5, 37, 268, 30, 242)
  ..cubicTo(23, 216, 13, 208.5, 11.5, 160.5)
  ..cubicTo(10, 112.5, 23, 102.5, 30, 78)
  ..close();

Path _buildSquarePinch() => Path()
  ..moveTo(30, 78)
  ..cubicTo(37, 53.5, 53.5, 35, 78, 30)
  ..cubicTo(102.5, 25, 112.5, 47.5, 160, 47.5)
  ..cubicTo(207.5, 47.5, 216.5, 23.5, 242, 30)
  ..cubicTo(267.5, 36.5, 284, 53.5, 290, 78)
  ..cubicTo(296, 102.5, 272, 111.5, 272.5, 160)
  ..cubicTo(273, 208.5, 296, 216, 290, 242)
  ..cubicTo(284, 268, 267.5, 283.5, 242, 290)
  ..cubicTo(216.5, 296.5, 207.5, 272.5, 160, 272.5)
  ..cubicTo(112.5, 272.5, 102.5, 295.5, 78, 290)
  ..cubicTo(53.5, 284.5, 37, 268, 30, 242)
  ..cubicTo(23, 216, 49, 208.5, 47.5, 160.5)
  ..cubicTo(46, 112.5, 23, 102.5, 30, 78)
  ..close();

Path _buildTriangleNormal() => Path()
  ..moveTo(144.309, 9.912)
  ..cubicTo(151.19, -2.328, 168.81, -2.328, 175.691, 9.912)
  ..lineTo(305.137, 240.179)
  ..cubicTo(311.883, 252.178, 303.211, 267, 289.447, 267)
  ..lineTo(30.553, 267)
  ..cubicTo(16.789, 267, 8.117, 252.178, 14.863, 240.179)
  ..lineTo(144.309, 9.912)
  ..close();

Path _buildTriangleBulge() => Path()
  ..moveTo(144.309, 9.688)
  ..cubicTo(151.19, -2.253, 168.81, -2.253, 175.691, 9.688)
  ..cubicTo(232.889, 87.433, 260.675, 136.528, 305.137, 234.344)
  ..cubicTo(311.883, 246.051, 303.211, 260.511, 289.447, 260.511)
  ..cubicTo(188.341, 279.131, 131.659, 275.071, 30.553, 260.511)
  ..cubicTo(16.789, 260.511, 8.117, 246.051, 14.863, 234.344)
  ..cubicTo(59.163, 136.62, 86.875, 87.513, 144.309, 9.688)
  ..close();

Path _buildTriangleDeepBulge() => Path()
  ..moveTo(144.309, 9.912)
  ..cubicTo(151.19, -2.328, 168.81, -2.328, 175.691, 9.912)
  ..cubicTo(243.58, 90.319, 272.121, 140.693, 305.137, 240.179)
  ..cubicTo(311.883, 252.178, 303.211, 267, 289.447, 267)
  ..cubicTo(188.341, 286.085, 131.659, 281.923, 30.553, 267)
  ..cubicTo(16.789, 267, 8.117, 252.178, 14.863, 240.179)
  ..cubicTo(47.4, 140.409, 75.885, 90.049, 144.309, 9.912)
  ..close();

Path _buildTrianglePinch() => Path()
  ..moveTo(143.757, 11.575)
  ..cubicTo(144.121, 10.482, 144.573, 9.388, 145.228, 8.439)
  ..cubicTo(152.322, -1.837, 167.677, -1.837, 174.771, 8.438)
  ..cubicTo(175.427, 9.387, 175.879, 10.482, 176.244, 11.576)
  ..cubicTo(208.785, 109.368, 237.025, 159.673, 304.008, 238.847)
  ..cubicTo(304.75, 239.723, 305.446, 240.675, 305.915, 241.724)
  ..cubicTo(310.904, 252.893, 303.355, 265.797, 291.174, 266.921)
  ..cubicTo(290.03, 267.026, 288.86, 266.886, 287.732, 266.669)
  ..cubicTo(188.377, 247.558, 131.616, 247.683, 32.258, 266.673)
  ..cubicTo(31.137, 266.887, 29.973, 267.026, 28.837, 266.922)
  ..cubicTo(16.639, 265.804, 9.081, 252.873, 14.099, 241.693)
  ..cubicTo(14.56, 240.666, 15.241, 239.731, 15.965, 238.868)
  ..cubicTo(82.519, 159.629, 111.217, 109.309, 143.757, 11.575)
  ..close();

Path _buildStarNormal() => Path()
  ..moveTo(127.23, 40.9)
  ..cubicTo(146.037, 24.601, 173.963, 24.601, 192.77, 40.9)
  ..lineTo(192.77, 40.9)
  ..cubicTo(200.818, 47.874, 210.903, 52.101, 221.517, 52.962)
  ..lineTo(221.517, 52.962)
  ..cubicTo(246.134, 54.96, 265.719, 74.541, 267.651, 99.164)
  ..lineTo(267.73, 100.164)
  ..cubicTo(268.568, 110.84, 272.73, 121.008, 279.608, 129.216)
  ..lineTo(279.608, 129.216)
  ..cubicTo(295.721, 148.444, 295.721, 176.556, 279.608, 195.784)
  ..lineTo(279.608, 195.784)
  ..cubicTo(272.73, 203.992, 268.568, 214.16, 267.73, 224.836)
  ..lineTo(267.651, 225.836)
  ..cubicTo(265.719, 250.459, 246.134, 270.04, 221.517, 272.038)
  ..lineTo(221.517, 272.038)
  ..cubicTo(210.903, 272.899, 200.818, 277.126, 192.77, 284.1)
  ..lineTo(192.77, 284.1)
  ..cubicTo(173.963, 300.399, 146.037, 300.399, 127.23, 284.1)
  ..lineTo(127.23, 284.1)
  ..cubicTo(119.182, 277.126, 109.097, 272.899, 98.483, 272.038)
  ..lineTo(98.483, 272.038)
  ..cubicTo(73.866, 270.04, 54.281, 250.459, 52.349, 225.836)
  ..lineTo(52.27, 224.836)
  ..cubicTo(51.432, 214.16, 47.27, 203.992, 40.392, 195.784)
  ..lineTo(40.392, 195.784)
  ..cubicTo(24.279, 176.556, 24.279, 148.444, 40.392, 129.216)
  ..lineTo(40.392, 129.216)
  ..cubicTo(47.27, 121.008, 51.432, 110.84, 52.27, 100.164)
  ..lineTo(52.349, 99.164)
  ..cubicTo(54.281, 74.541, 73.866, 54.96, 98.483, 52.962)
  ..lineTo(98.483, 52.962)
  ..cubicTo(109.097, 52.101, 119.182, 47.874, 127.23, 40.9)
  ..lineTo(127.23, 40.9)
  ..close();

Path _buildStarExpanded() => Path()
  ..moveTo(122.837, 37.445)
  ..cubicTo(145.315, 22.357, 174.685, 22.357, 197.163, 37.445)
  ..lineTo(197.163, 37.445)
  ..cubicTo(204.306, 42.24, 212.334, 45.612, 220.757, 47.366)
  ..lineTo(220.757, 47.366)
  ..cubicTo(247.116, 52.856, 267.746, 73.555, 273.061, 99.95)
  ..lineTo(273.245, 100.866)
  ..cubicTo(274.954, 109.351, 278.265, 117.457, 282.977, 124.718)
  ..lineTo(282.977, 124.718)
  ..cubicTo(297.864, 147.653, 297.864, 177.347, 282.977, 200.283)
  ..lineTo(282.977, 200.283)
  ..cubicTo(278.265, 207.543, 274.954, 215.649, 273.245, 224.134)
  ..lineTo(273.061, 225.05)
  ..cubicTo(267.746, 251.445, 247.116, 272.144, 220.757, 277.634)
  ..lineTo(220.757, 277.634)
  ..cubicTo(212.334, 279.388, 204.306, 282.76, 197.163, 287.555)
  ..lineTo(197.163, 287.555)
  ..cubicTo(174.685, 302.643, 145.315, 302.643, 122.837, 287.555)
  ..lineTo(122.837, 287.555)
  ..cubicTo(115.694, 282.76, 107.666, 279.388, 99.243, 277.634)
  ..lineTo(99.243, 277.634)
  ..cubicTo(72.884, 272.144, 52.254, 251.445, 46.939, 225.05)
  ..lineTo(46.755, 224.134)
  ..cubicTo(45.046, 215.649, 41.735, 207.543, 37.023, 200.283)
  ..lineTo(37.023, 200.283)
  ..cubicTo(22.136, 177.347, 22.136, 147.653, 37.023, 124.718)
  ..lineTo(37.023, 124.718)
  ..cubicTo(41.735, 117.457, 45.046, 109.351, 46.755, 100.866)
  ..lineTo(46.939, 99.95)
  ..cubicTo(52.254, 73.555, 72.884, 52.856, 99.243, 47.366)
  ..lineTo(99.243, 47.366)
  ..cubicTo(107.666, 45.612, 115.694, 42.24, 122.837, 37.445)
  ..lineTo(122.837, 37.445)
  ..close();

Path _buildStarContracted() => Path()
  ..moveTo(130.241, 44.881)
  ..cubicTo(146.254, 27.456, 173.746, 27.456, 189.759, 44.881)
  ..lineTo(189.759, 44.881)
  ..cubicTo(197.741, 53.566, 209.134, 58.33, 220.922, 57.925)
  ..lineTo(220.922, 57.925)
  ..cubicTo(244.37, 57.119, 263.637, 76.327, 262.858, 99.776)
  ..lineTo(262.823, 100.822)
  ..cubicTo(262.429, 112.67, 267.132, 124.132, 275.724, 132.298)
  ..lineTo(275.724, 132.298)
  ..cubicTo(292.991, 148.71, 292.991, 176.29, 275.724, 192.702)
  ..lineTo(275.724, 192.702)
  ..cubicTo(267.132, 200.868, 262.429, 212.33, 262.823, 224.178)
  ..lineTo(262.858, 225.224)
  ..cubicTo(263.637, 248.673, 244.37, 267.881, 220.922, 267.075)
  ..lineTo(220.922, 267.075)
  ..cubicTo(209.134, 266.67, 197.741, 271.434, 189.759, 280.119)
  ..lineTo(189.759, 280.119)
  ..cubicTo(173.746, 297.544, 146.254, 297.544, 130.241, 280.119)
  ..lineTo(130.241, 280.119)
  ..cubicTo(122.259, 271.434, 110.866, 266.67, 99.078, 267.075)
  ..lineTo(99.078, 267.075)
  ..cubicTo(75.63, 267.881, 56.363, 248.673, 57.142, 225.224)
  ..lineTo(57.177, 224.178)
  ..cubicTo(57.571, 212.33, 52.868, 200.868, 44.276, 192.702)
  ..lineTo(44.276, 192.702)
  ..cubicTo(27.009, 176.29, 27.009, 148.71, 44.276, 132.298)
  ..lineTo(44.276, 132.298)
  ..cubicTo(52.868, 124.132, 57.571, 112.67, 57.177, 100.822)
  ..lineTo(57.142, 99.776)
  ..cubicTo(56.363, 76.327, 75.63, 57.119, 99.078, 57.925)
  ..lineTo(99.078, 57.925)
  ..cubicTo(110.866, 58.33, 122.259, 53.566, 130.241, 44.881)
  ..lineTo(130.241, 44.881)
  ..close();
