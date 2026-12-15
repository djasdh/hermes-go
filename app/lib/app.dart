import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'l10n/l10n.dart';
import 'performance/performance_state.dart';
import 'performance/refresh_rate.dart';
import 'state/appearance_state.dart';
import 'state/locale_state.dart';
import 'ui/theme/theme.dart';
import 'ui/phone/phone_panel.dart';

/// Hermes Go — Android application shell.
class HermesApp extends ConsumerStatefulWidget {
  const HermesApp({super.key, this.home});

  /// Replaces the home page (widget tests).
  final Widget? home;

  @override
  ConsumerState<HermesApp> createState() => _HermesAppState();
}

class _HermesAppState extends ConsumerState<HermesApp> with WidgetsBindingObserver {
  AppAccent? _accent;
  bool? _english;
  bool? _glassBlur;
  bool? _instantPages;
  bool? _fluid;
  ThemeData? _light;
  ThemeData? _dark;
  Locale? _shown;
  final _layers = GlobalKey(debugLabel: 'app layers');

  @override
  void initState() {
    super.initState();
    RefreshRateService.instance.start();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeLocales(List<Locale>? locales) {
    if (ref.read(appLanguageProvider) != AppLanguage.system) return;
    setState(() {});
  }

  @override
  void didChangeAccessibilityFeatures() => setState(() {});

  @override
  void didChangePlatformBrightness() => setState(() {});

  void _themesFor(
    AppAccent accent,
    bool english,
    bool glassBlur,
    bool instantPages,
    bool fluid, {
    required bool needDark,
  }) {
    final changed =
        accent != _accent ||
        english != _english ||
        glassBlur != _glassBlur ||
        instantPages != _instantPages ||
        fluid != _fluid;
    if (changed) {
      _accent = accent;
      _english = english;
      _glassBlur = glassBlur;
      _instantPages = instantPages;
      _fluid = fluid;
      _light = null;
      _dark = null;
    }
    final glyphs = english ? AppLocale.zhCN : null;
    if (needDark) {
      _dark ??= buildDarkTheme(
        accent: accent,
        glyphLocale: glyphs,
        glassBlur: glassBlur,
        instantPages: instantPages,
        fluid: fluid,
      );
    } else {
      _light ??= buildLightTheme(
        accent: accent,
        glyphLocale: glyphs,
        glassBlur: glassBlur,
        instantPages: instantPages,
        fluid: fluid,
      );
    }
  }

  Locale _resolveLocale() {
    final locale = AppLocale.resolve(
      ref.watch(appLanguageProvider).locale,
      WidgetsBinding.instance.platformDispatcher.locales,
    );
    if (locale != _shown) {
      final first = _shown == null;
      _shown = locale;
      AppLocale.use(locale);
      if (!first) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) _rebuildAll();
        });
      }
    }
    return locale;
  }

  void _rebuildAll() {
    void mark(Element e) {
      e.markNeedsBuild();
      e.visitChildren(mark);
    }

    if (mounted) (context as Element).visitChildren(mark);
  }

  @override
  Widget build(BuildContext context) {
    unawaited(RefreshRateService.instance.setMode(ref.watch(performancePrefsProvider.select((p) => p.refreshRate))));
    final locale = _resolveLocale();
    final performance = ref.watch(
      performanceDefaultsProvider.select(
        (p) => (
          blur: p.blur,
          reduceMotion: p.reduceMotion,
          fluidMotion: p.fluidMotion,
          progressiveBlur: p.progressiveBlur,
          textShimmer: p.textShimmer,
          textScramble: p.textScramble,
          dynamicToolbar: p.dynamicToolbar,
        ),
      ),
    );
    final reduced =
        performance.reduceMotion || WidgetsBinding.instance.platformDispatcher.accessibilityFeatures.disableAnimations;
    final fluid = performance.fluidMotion && !reduced;
    FrameClock.instance.enabled = fluid;
    final platformBrightness =
        MediaQuery.maybePlatformBrightnessOf(context) ?? WidgetsBinding.instance.platformDispatcher.platformBrightness;
    final needDark = platformBrightness == Brightness.dark;
    _themesFor(
      ref.watch(accentProvider),
      locale.languageCode == 'en',
      performance.blur,
      reduced,
      fluid,
      needDark: needDark,
    );
    return MaterialApp(
      title: 'Hermes Go',
      debugShowCheckedModeBanner: false,
      theme: _light,
      darkTheme: _dark,
      themeMode: ThemeMode.system,
      themeAnimationStyle: reduced
          ? const AnimationStyle(duration: Duration.zero)
          : AnimationStyle(duration: AppMotion.standard, curve: AppMotion.std),
      locale: locale,
      supportedLocales: AppLocale.supported,
      localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
      builder: (context, child) {
        final media = MediaQuery.of(context);
        return MediaQuery(
          key: _layers,
          data: media.copyWith(disableAnimations: media.disableAnimations || performance.reduceMotion),
          child: AppMotionScope(
            fluid: fluid,
            progressiveBlur: performance.progressiveBlur && !reduced,
            textShimmer: performance.textShimmer && !reduced,
            textScramble: performance.textScramble && !reduced,
            dynamicToolbar: performance.dynamicToolbar && !reduced,
            child: ThemeRevealHost(child: child!),
          ),
        );
      },
      home:
          widget.home ??
          Scaffold(
            appBar: AppBar(title: const Text('Hermes Go')),
            body: const SafeArea(top: false, child: PhonePanel()),
          ),
    );
  }
}
