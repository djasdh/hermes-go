import 'package:flutter/material.dart';

/// R-01「莱茵培养体」的配色、表情状态与参数表。
///
/// 官方主题的强调色来自 [AppAccent]（OKLCH 派生、彩度有上限，以保证对比度），
/// 而宠物本身沿用《莱茵生命_访问》原片里更鲜亮的那一档橙：它负责在暖白纸面上
/// 做那个 ≤5% 的「活物」焦点。切到暗色 / 机密形态时，凝胶沉入深海石板，眼睛
/// 换成各自配色的亮色并带辉光。

/// 宠物表情状态。`poked` 与 `happy` 常作为短暂的 [PetController.flashMood] 出现。
enum PetMood { idle, happy, curious, thinking, sleepy, alert, poked }

extension PetMoodLabel on PetMood {
  String get zh => switch (this) {
    PetMood.idle => '待机',
    PetMood.happy => '开心',
    PetMood.curious => '好奇',
    PetMood.thinking => '思考',
    PetMood.sleepy => '困倦',
    PetMood.alert => '警觉',
    PetMood.poked => '被戳',
  };

  String get en => switch (this) {
    PetMood.idle => 'IDLE',
    PetMood.happy => 'HAPPY',
    PetMood.curious => 'CURIOUS',
    PetMood.thinking => 'THINKING',
    PetMood.sleepy => 'SLEEPY',
    PetMood.alert => 'ALERT',
    PetMood.poked => 'POKED',
  };
}

/// 眼睛可切换的形态：竖胶囊、笑眼弧线、> <、∞ 标志里的 + / −、圆点。
enum PetEyeShape { capsule, arc, chevron, plus, minus, dot }

/// 单帧状态参数（对照网页版拼图烘焙进 `app/lib/pet/pet_controller.dart`）。
@immutable
class PetMoodSpec {
  const PetMoodSpec({
    this.energy = 0.9,
    this.wobble = 1,
    this.tilt = 0,
    this.eyeScale = const Offset(1, 1),
    this.eyeScaleLeft,
    this.eyeScaleRight,
    this.lockLook,
    this.shapes,
    this.bounce = false,
    this.eyeDrop = 0,
    this.arcSpeed = 10,
    this.lookSpeed = 9,
    this.ringWarn = false,
    this.noBlink = false,
    this.breathe = 1,
    this.wander = true,
    this.energySquash,
    this.stretch,
  });

  final double energy;
  final double wobble;
  final double tilt;
  final Offset eyeScale;
  final Offset? eyeScaleLeft;
  final Offset? eyeScaleRight;

  /// 非 null 时眼睛固定看向该归一化方向（用于思考 / 困倦）。
  final Offset? lockLook;
  final (PetEyeShape, PetEyeShape)? shapes;
  final bool bounce;
  final double eyeDrop;
  final double arcSpeed;
  final double lookSpeed;
  final bool ringWarn;
  final bool noBlink;
  final double breathe;
  final bool wander;

  static PetMoodSpec of(PetMood mood) => switch (mood) {
    PetMood.idle => const PetMoodSpec(energy: 0.9, wobble: 1, arcSpeed: 10),
    PetMood.happy => const PetMoodSpec(
      energy: 1.85,
      wobble: 1.55,
      shapes: (PetEyeShape.arc, PetEyeShape.arc),
      bounce: true,
      noBlink: true,
      arcSpeed: 60,
    ),
    PetMood.curious => const PetMoodSpec(
      energy: 1.1,
      wobble: 1.1,
      tilt: 5.5,
      eyeScaleLeft: Offset(0.93, 0.97),
      eyeScaleRight: Offset(1.16, 1.1),
      arcSpeed: 26,
    ),
    PetMood.thinking => const PetMoodSpec(
      energy: 0.8,
      wobble: 0.82,
      tilt: -2.5,
      eyeScale: Offset(0.88, 0.82),
      lockLook: Offset(0.42, -0.82),
      arcSpeed: 290,
      noBlink: true,
      lookSpeed: 6,
    ),
    PetMood.sleepy => const PetMoodSpec(
      energy: 0.32,
      wobble: 0.5,
      tilt: -3.5,
      eyeScale: Offset(1, 0.3),
      eyeDrop: 11,
      lockLook: Offset(-0.12, 0.45),
      noBlink: true,
      arcSpeed: 4,
      breathe: 0.55,
      lookSpeed: 3,
      wander: false,
    ),
    PetMood.alert => const PetMoodSpec(
      energy: 1.32,
      wobble: 1.05,
      eyeScale: Offset(1.13, 1.16),
      stretch: Offset(0.952, 1.06),
      ringWarn: true,
      arcSpeed: 170,
      lookSpeed: 16,
    ),
    PetMood.poked => const PetMoodSpec(
      energy: 2.2,
      wobble: 2.1,
      energySquash: Offset(1.13, 0.86),
      shapes: (PetEyeShape.chevron, PetEyeShape.chevron),
      noBlink: true,
      arcSpeed: 200,
      lookSpeed: 4,
      wander: false,
    ),
  };

  /// 被戳时的挤压比例（x, y）。
  final Offset? energySquash;

  /// 警觉等状态的固定拉伸比例（x, y）。
  final Offset? stretch;
}

/// 宠物在某个 [accentId] 下的固定配色（浅色凝胶 + 深色辉光眼）。
class PetPalette {
  const PetPalette({
    required this.isDark,
    required this.accentId,
    required this.a,
    required this.b,
    required this.c,
    required this.eye,
    required this.glow,
    required this.shadow,
    required this.ring,
    required this.accent,
    required this.accentText,
    required this.accentContainer,
    required this.onAccentContainer,
    required this.accentSoft,
    required this.hudBg,
    required this.hudInk,
  });

  final bool isDark;
  final String accentId;

  /// 凝胶渐变三档（左上 → 右下）。
  final Color a;
  final Color b;
  final Color c;

  /// 眼睛颜色（浅色 = 墨色；暗色 = 各配色的亮色）。
  final Color eye;

  /// HUD 弧线 / 粒子强调色。
  final Color glow;

  /// 地面投影色。
  final Color shadow;

  /// HUD 刻度颜色。
  final Color ring;

  final Color accent;
  final Color accentText;
  final Color accentContainer;
  final Color onAccentContainer;
  final Color accentSoft;

  /// 取景器 HUD 小药丸（压在任意视频/背景上都可读）。
  final Color hudBg;
  final Color hudInk;

  factory PetPalette.resolve(BuildContext context, String accentId) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final dark = theme.brightness == Brightness.dark;
    final base = _baseFor(accentId);
    return PetPalette(
      isDark: dark,
      accentId: accentId,
      a: dark ? const Color(0xFF4D5566) : base.a,
      b: dark ? const Color(0xFF2E3440) : base.b,
      c: dark ? const Color(0xFF171B23) : base.c,
      eye: dark ? base.eyeDark : base.eye,
      glow: dark ? base.eyeDark : base.lightGlow,
      shadow: dark ? const Color(0xFF000000) : base.shadow,
      ring: dark ? const Color(0x57FFFFFF) : const Color(0x751B202A),
      accent: scheme.primary,
      accentText: scheme.primary,
      accentContainer: scheme.primaryContainer,
      onAccentContainer: scheme.onPrimaryContainer,
      accentSoft: scheme.primary.withValues(alpha: dark ? 0.16 : 0.13),
      hudBg: dark ? const Color(0xB8080A0E) : const Color(0xCC0D1016),
      hudInk: const Color(0xFFF2F3F6),
    );
  }
}

class _PetBase {
  const _PetBase(this.a, this.b, this.c, this.eye, this.eyeDark, this.lightGlow, this.shadow);
  final Color a;
  final Color b;
  final Color c;
  final Color eye;
  final Color eyeDark;
  final Color lightGlow;
  final Color shadow;
}

const _rhine = _PetBase(
  Color(0xFFFFA15D),
  Color(0xFFF4762B),
  Color(0xFFE9560F),
  Color(0xFF1B202A),
  Color(0xFFFF9A52),
  Color(0xFFF36B19),
  Color(0xFFB8460B),
);
const _mist = _PetBase(
  Color(0xFF9DB6F3),
  Color(0xFF6E8BDB),
  Color(0xFF4B67B4),
  Color(0xFF1B202A),
  Color(0xFFA9C0F5),
  Color(0xFF6E8BE0),
  Color(0xFF3D569D),
);
const _turquoise = _PetBase(
  Color(0xFF86D2C7),
  Color(0xFF55ABA1),
  Color(0xFF2F6F68),
  Color(0xFF1B202A),
  Color(0xFF9DCFC7),
  Color(0xFF47A198),
  Color(0xFF275F59),
);
const _daiqing = _PetBase(
  Color(0xFF93C6DA),
  Color(0xFF5F9CB8),
  Color(0xFF236185),
  Color(0xFF1B202A),
  Color(0xFF8CB9D7),
  Color(0xFF4E93B5),
  Color(0xFF1D4E68),
);
const _dusk = _PetBase(
  Color(0xFFCDBFE7),
  Color(0xFFA08DCB),
  Color(0xFF726291),
  Color(0xFF1B202A),
  Color(0xFFB8ABD2),
  Color(0xFF8F7CB8),
  Color(0xFF51446F),
);
const _amber = _PetBase(
  Color(0xFFEFC998),
  Color(0xFFCB995A),
  Color(0xFF8D6636),
  Color(0xFF1B202A),
  Color(0xFFCCAC87),
  Color(0xFFC28F4D),
  Color(0xFF6E4D24),
);
const _graphite = _PetBase(
  Color(0xFF6E7582),
  Color(0xFF494E59),
  Color(0xFF2C2E32),
  Color(0xFFF5F3ED),
  Color(0xFFF5F3ED),
  Color(0xFF6F7684),
  Color(0xFF1D1F23),
);

_PetBase _baseFor(String accentId) => switch (accentId) {
  'mist' => _mist,
  'turquoise' => _turquoise,
  'daiqing' => _daiqing,
  'dusk' => _dusk,
  'amber' => _amber,
  'graphite' => _graphite,
  _ => _rhine,
};
