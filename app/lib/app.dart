import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'l10n/l10n.dart';
import 'performance/performance_state.dart';
import 'performance/refresh_rate.dart';
import 'state/appearance_state.dart';
import 'state/interface_settings_state.dart';
import 'state/locale_state.dart';
import 'ui/hermes/hermes_home_page.dart';
import 'ui/permissions/permission_onboarding_page.dart';
import 'ui/theme/theme.dart';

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
  ColorScheme? _overlayScheme;
  bool? _permissionOnboardingSeen;

  static const _permissionOnboardingKey = 'permission_onboarding_seen';

  Future<void> _syncOverlay(ColorScheme c) async {
    if (_overlayScheme == c) return;
    _overlayScheme = c;
    final dark = c.brightness == Brightness.dark;
    try {
      await const OptionalMethodChannel('hermes/dynamic_color').invokeMethod<void>('overlay', {
        'dark': dark,
        'surface': (dark ? c.surfaceContainerHigh : c.surfaceContainerLowest).toARGB32(),
        'surfaceAlt': (dark ? c.surfaceContainer : c.surfaceContainerLow).toARGB32(),
        'field': c.surfaceContainerHighest.toARGB32(),
        'tonal': c.surfaceContainerHigh.toARGB32(),
        'ink': c.onSurface.toARGB32(),
        'muted': c.onSurfaceVariant.toARGB32(),
        'faint': c.onSurfaceVariant.toARGB32(),
        'line': c.outlineVariant.toARGB32(),
        'outline': c.outline.toARGB32(),
        'accent': c.primary.toARGB32(),
        'onAccent': c.onPrimary.toARGB32(),
        'soft': c.primaryContainer.toARGB32(),
        'onSoft': c.onPrimaryContainer.toARGB32(),
        'danger': c.error.toARGB32(),
        'dangerSoft': c.errorContainer.toARGB32(),
        'onDangerSoft': c.onErrorContainer.toARGB32(),
      });
    } on PlatformException {
      _overlayScheme = null;
    }
  }

  @override
  void initState() {
    super.initState();
    RefreshRateService.instance.start();
    WidgetsBinding.instance.addObserver(this);
    if (widget.home != null) {
      _permissionOnboardingSeen = true;
    } else {
      unawaited(_loadPermissionOnboarding());
    }
  }

  Future<void> _loadPermissionOnboarding() async {
    final prefs = await SharedPreferences.getInstance();
    if (mounted) setState(() => _permissionOnboardingSeen = prefs.getBool(_permissionOnboardingKey) ?? false);
  }

  Future<void> _finishPermissionOnboarding() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_permissionOnboardingKey, true);
    if (mounted) setState(() => _permissionOnboardingSeen = true);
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

  void _applyOrientation(InterfaceSettings settings) {
    unawaited(
      SystemChrome.setPreferredOrientations(
        settings.allowLandscape
            ? const [
                DeviceOrientation.portraitUp,
                DeviceOrientation.portraitDown,
                DeviceOrientation.landscapeLeft,
                DeviceOrientation.landscapeRight,
              ]
            : const [DeviceOrientation.portraitUp, DeviceOrientation.portraitDown],
      ),
    );
  }

  void _themesFor(AppAccent accent, bool english, bool glassBlur, bool instantPages, bool fluid) {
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
    _light ??= buildLightTheme(
      accent: accent,
      glyphLocale: glyphs,
      glassBlur: glassBlur,
      instantPages: instantPages,
      fluid: fluid,
    );
    _dark ??= buildDarkTheme(
      accent: accent,
      glyphLocale: glyphs,
      glassBlur: glassBlur,
      instantPages: instantPages,
      fluid: fluid,
    );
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
    final interfaceSettings = ref.watch(interfaceSettingsProvider);
    _applyOrientation(interfaceSettings);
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
    _themesFor(ref.watch(accentProvider), locale.languageCode == 'en', performance.blur, reduced, fluid);
    final dark = switch (interfaceSettings.themeMode) {
      InterfaceThemeMode.system => WidgetsBinding.instance.platformDispatcher.platformBrightness == Brightness.dark,
      InterfaceThemeMode.light => false,
      InterfaceThemeMode.dark => true,
    };
    unawaited(_syncOverlay((dark ? _dark : _light)!.colorScheme));
    return MaterialApp(
      title: 'Hermes Go',
      debugShowCheckedModeBanner: false,
      theme: _light,
      darkTheme: _dark,
      themeMode: switch (interfaceSettings.themeMode) {
        InterfaceThemeMode.system => ThemeMode.system,
        InterfaceThemeMode.light => ThemeMode.light,
        InterfaceThemeMode.dark => ThemeMode.dark,
      },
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
          (_permissionOnboardingSeen == null
              ? const _PermissionLoadingPage()
              : _permissionOnboardingSeen == false
              ? PermissionOnboardingPage(onFinished: _finishPermissionOnboarding)
              : const HermesHomePage()),
    );
  }
}

class _PermissionLoadingPage extends StatelessWidget {
  const _PermissionLoadingPage();

  @override
  Widget build(BuildContext context) => const Scaffold(body: Center(child: CircularProgressIndicator()));
}
