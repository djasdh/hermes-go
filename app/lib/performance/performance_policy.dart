/// A default profile, not a benchmark score. Android owns the classification.
enum DeviceTier { low, medium, high }

enum PerformanceMode { auto, full, light }

class PerformanceSnapshot {
  const PerformanceSnapshot({
    this.sequence = -1,
    this.device = const {},
    this.thermal = const {},
    this.loaded = false,
    this.available = false,
  });

  factory PerformanceSnapshot.fromMap(Map<Object?, Object?> raw) {
    Map<String, Object?> section(Object? value) => value is Map
        ? {
            for (final entry in value.entries)
              if (entry.key is String) entry.key as String: entry.value,
          }
        : const {};
    return PerformanceSnapshot(
      sequence: (raw['sequence'] as num?)?.toInt() ?? 0,
      device: section(raw['device']),
      thermal: section(raw['thermal']),
      loaded: raw['device'] is Map,
      available: true,
    );
  }

  final int sequence;
  final Map<String, Object?> device;
  final Map<String, Object?> thermal;
  final bool loaded;
  final bool available;

  DeviceTier get tier => DeviceTier.values.asNameMap()[device['tier']] ?? DeviceTier.medium;
  bool get thermalLightweight => thermal['lightweight'] == true;

  Map<String, Object?> toMap() => {'available': available, 'loaded': loaded, 'device': device, 'thermal': thermal};
}

/// 屏幕刷新率(设置 → 性能)。有些系统把第三方 App 默认压在 60Hz;App 一旦声明
/// 自己管刷新率,系统就会把开关显示成「应用内设置」——所以这里必须真的给用户一个
/// 选择,包括「跟随系统」把决定权还回去。
enum RefreshRateMode {
  /// 动画、滚动、流式输出时用屏幕最高刷新率;停下来交回系统。
  auto,

  /// 一直用最高刷新率。
  max,

  /// 不声明偏好,完全由系统的刷新率设置决定。
  system,
}

/// Null per-feature values mean "use the current profile". Defaults are never persisted.
class PerformancePrefs {
  const PerformancePrefs({
    this.mode = PerformanceMode.auto,
    this.blur,
    this.animations,
    this.fluid,
    this.progressiveBlur,
    this.textShimmer,
    this.textScramble,
    this.dynamicToolbar,
    this.refreshRate = RefreshRateMode.auto,
    this.loaded = false,
  });

  final PerformanceMode mode;
  final bool? blur;
  final bool? animations;
  final bool? fluid;
  final bool? progressiveBlur;
  final bool? textShimmer;
  final bool? textScramble;
  final bool? dynamicToolbar;
  final RefreshRateMode refreshRate;
  final bool loaded;

  /// Whether any per-effect override is active instead of following the profile.
  bool get hasEffectOverrides =>
      blur != null ||
      animations != null ||
      fluid != null ||
      progressiveBlur != null ||
      textShimmer != null ||
      textScramble != null ||
      dynamicToolbar != null;

  PerformancePrefs copyWith({
    PerformanceMode? mode,
    bool? blur,
    bool? animations,
    bool? fluid,
    bool? progressiveBlur,
    bool? textShimmer,
    bool? textScramble,
    bool? dynamicToolbar,
    RefreshRateMode? refreshRate,
    bool? loaded,
    bool resetEffects = false,
  }) => PerformancePrefs(
    mode: mode ?? this.mode,
    blur: resetEffects ? null : blur ?? this.blur,
    animations: resetEffects ? null : animations ?? this.animations,
    fluid: resetEffects ? null : fluid ?? this.fluid,
    progressiveBlur: resetEffects ? null : progressiveBlur ?? this.progressiveBlur,
    textShimmer: resetEffects ? null : textShimmer ?? this.textShimmer,
    textScramble: resetEffects ? null : textScramble ?? this.textScramble,
    dynamicToolbar: resetEffects ? null : dynamicToolbar ?? this.dynamicToolbar,
    refreshRate: refreshRate ?? this.refreshRate,
    loaded: loaded ?? this.loaded,
  );
}

class PerformanceDefaults {
  const PerformanceDefaults({
    required this.lightweight,
    required this.blur,
    required this.reduceMotion,
    required this.fluidMotion,
    this.progressiveBlur = false,
    this.textShimmer = false,
    this.textScramble = false,
    this.dynamicToolbar = false,
  });

  factory PerformanceDefaults.resolve(PerformanceSnapshot snapshot, PerformancePrefs prefs) {
    final light =
        snapshot.thermalLightweight ||
        switch (prefs.mode) {
          PerformanceMode.auto => snapshot.tier == DeviceTier.low,
          PerformanceMode.full => false,
          PerformanceMode.light => true,
        };
    final blur = prefs.blur ?? !light;
    final reduceMotion = !(prefs.animations ?? !light);
    return PerformanceDefaults(
      lightweight: light,
      blur: blur,
      reduceMotion: reduceMotion,
      fluidMotion: !reduceMotion && (prefs.fluid ?? !light),
      progressiveBlur: blur && !reduceMotion && (prefs.progressiveBlur ?? !light),
      textShimmer: !reduceMotion && (prefs.textShimmer ?? !light),
      textScramble: !reduceMotion && (prefs.textScramble ?? false),
      dynamicToolbar: !reduceMotion && (prefs.dynamicToolbar ?? !light),
    );
  }

  final bool lightweight;
  final bool blur;
  final bool reduceMotion;

  /// 灵动档:动效没关,且用户选了或当前档位默认开(低端机、发热时默认关)。
  final bool fluidMotion;
  final bool progressiveBlur;
  final bool textShimmer;
  final bool textScramble;
  final bool dynamicToolbar;

  Map<String, Object?> toMap() => {
    'lightweight': lightweight,
    'blur': blur,
    'reduceMotion': reduceMotion,
    'fluidMotion': fluidMotion,
    'progressiveBlur': progressiveBlur,
    'textShimmer': textShimmer,
    'textScramble': textScramble,
    'dynamicToolbar': dynamicToolbar,
  };
}
