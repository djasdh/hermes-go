import 'dart:async';

import 'package:hermes_go/performance/performance_state.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support.dart';

Future<void> loaded(ProviderContainer container) async {
  final prefs = container.read(performancePrefsProvider.notifier);
  await prefs.ready;
  await container.read(performanceProvider.notifier).ready;
  for (var i = 0; i < 40; i++) {
    if (container.read(performancePrefsProvider).loaded && container.read(performanceProvider).loaded) return;
    await Future<void>.delayed(Duration.zero);
  }
  fail('Preferences did not finish loading');
}

void main() {
  setUp(() => SharedPreferences.setMockInitialValues({}));

  group('documented defaults', () {
    for (final tier in DeviceTier.values) {
      test('${tier.name} selects the expected automatic defaults', () {
        final policy = PerformanceDefaults.resolve(snapshot(tier), const PerformancePrefs());
        final full = tier != DeviceTier.low;
        expect(policy.blur, full);
        expect(policy.reduceMotion, !full);
        expect(policy.fluidMotion, full);
        expect(policy.progressiveBlur, full);
        expect(policy.textShimmer, full);
        expect(policy.textScramble, isFalse);
        expect(policy.dynamicToolbar, full);
      });
    }

    test('full and light choices override the device default', () {
      final full = PerformanceDefaults.resolve(
        snapshot(DeviceTier.low),
        const PerformancePrefs(mode: PerformanceMode.full),
      );
      expect(full.blur, isTrue);
      expect(full.reduceMotion, isFalse);
      final light = PerformanceDefaults.resolve(
        snapshot(DeviceTier.high),
        const PerformancePrefs(mode: PerformanceMode.light),
      );
      expect(light.blur, isFalse);
    });

    test('a temporary thermal profile does not rewrite explicit effect choices', () {
      final policy = PerformanceDefaults.resolve(
        snapshot(DeviceTier.high, hot: true),
        const PerformancePrefs(mode: PerformanceMode.full, blur: true, animations: true),
      );
      expect(policy.lightweight, isTrue);
      expect(policy.blur, isTrue);
      expect(policy.reduceMotion, isFalse);
    });

    test('unknown or absent platform facts preserve the neutral profile', () {
      final policy = PerformanceDefaults.resolve(const PerformanceSnapshot(loaded: true), const PerformancePrefs());
      expect(policy.lightweight, isFalse);
      expect(PerformanceSnapshot.fromMap({'device': {'tier': 'future'}}).tier, DeviceTier.medium);
    });
  });

  group('persistent choices and live defaults', () {
    late FakePerformanceChannel channel;
    late ProviderContainer container;

    void start({DeviceTier tier = DeviceTier.low, Future<PerformanceSnapshot>? initial}) {
      channel = FakePerformanceChannel(initial ?? Future.value(snapshot(tier)));
      container = ProviderContainer(overrides: [performanceChannelProvider.overrideWithValue(channel)]);
      addTearDown(() async {
        container.dispose();
        await channel.events.close();
      });
    }

    test('a late method reply cannot overwrite a newer thermal event', () async {
      final pending = Completer<PerformanceSnapshot>();
      start(initial: pending.future);
      container.read(performanceProvider);
      channel.events.add(snapshot(DeviceTier.high, hot: true, sequence: 4));
      pending.complete(snapshot(DeviceTier.high, sequence: 1));
      await container.read(performanceProvider.notifier).ready;
      expect(container.read(performanceProvider).thermalLightweight, isTrue);
      expect(container.read(performanceProvider).sequence, 4);
    });

    for (final failed in [false, true]) {
      test('a partial thermal event survives a ${failed ? 'failed' : 'missing'} facts reply', () async {
        final pending = Completer<PerformanceSnapshot>();
        start(initial: pending.future);
        container.read(performanceProvider);
        channel.events.add(
          const PerformanceSnapshot(sequence: 3, thermal: {'lightweight': true, 'status': 2}, available: true),
        );
        if (failed) {
          pending.completeError(StateError('Native endpoint unavailable'));
        } else {
          pending.complete(const PerformanceSnapshot(loaded: true));
        }
        await loaded(container);
        final result = container.read(performanceProvider);
        expect(result.loaded, isTrue);
        expect(result.thermalLightweight, isTrue);
        expect(result.sequence, 3);
      });
    }

    test('disposing while the device snapshot is pending does not read a disposed ref', () async {
      final pending = Completer<PerformanceSnapshot>();
      final native = FakePerformanceChannel(pending.future);
      final disposable = ProviderContainer(overrides: [performanceChannelProvider.overrideWithValue(native)]);
      disposable.read(performanceProvider);
      await Future<void>.delayed(Duration.zero);
      disposable.dispose();
      pending.complete(snapshot(DeviceTier.low));
      await Future<void>.delayed(Duration.zero);
      await native.events.close();
    });

    test('a mode choice issued during preference loading wins over the old stored value', () async {
      SharedPreferences.setMockInitialValues({'performance.mode': 'full'});
      start();
      await container.read(performancePrefsProvider.notifier).setMode(PerformanceMode.light);
      expect(container.read(performancePrefsProvider).mode, PerformanceMode.light);
      expect((await SharedPreferences.getInstance()).getString('performance.mode'), 'light');
    });

    test('motion details: gating, persistence, diagnostics, and reset', () async {
      start(tier: DeviceTier.high);
      await loaded(container);
      final prefs = container.read(performancePrefsProvider.notifier);
      PerformanceDefaults defaults() => container.read(performanceDefaultsProvider);

      expect(defaults().progressiveBlur, isTrue);
      expect(defaults().textShimmer, isTrue);
      expect(defaults().textScramble, isFalse);
      expect(defaults().dynamicToolbar, isTrue);

      await prefs.setProgressiveBlur(true);
      await prefs.setBlur(false);
      expect(defaults().progressiveBlur, isFalse);
      await prefs.setBlur(true);
      expect(defaults().progressiveBlur, isTrue);

      await prefs.setTextShimmer(false);
      await prefs.setTextScramble(true);
      await prefs.setDynamicToolbar(false);
      expect(defaults().textShimmer, isFalse);
      expect(defaults().textScramble, isTrue);
      expect(defaults().dynamicToolbar, isFalse);
      expect(container.read(performancePrefsProvider).hasEffectOverrides, isTrue);

      final store = await SharedPreferences.getInstance();
      expect(store.getBool(PerformancePrefsController.progressiveBlurKey), isTrue);
      expect(store.getBool(PerformancePrefsController.textShimmerKey), isFalse);
      expect(store.getBool(PerformancePrefsController.textScrambleKey), isTrue);
      expect(store.getBool(PerformancePrefsController.dynamicToolbarKey), isFalse);

      await prefs.setAnimations(false);
      expect(defaults().progressiveBlur, isFalse);
      expect(defaults().textShimmer, isFalse);
      expect(defaults().textScramble, isFalse);
      expect(defaults().dynamicToolbar, isFalse);

      await prefs.resetEffects();
      final after = container.read(performancePrefsProvider);
      expect(after.hasEffectOverrides, isFalse);
      expect(after.progressiveBlur, isNull);
      expect(after.textShimmer, isNull);
      expect(after.textScramble, isNull);
      expect(after.dynamicToolbar, isNull);
      expect(store.containsKey(PerformancePrefsController.progressiveBlurKey), isFalse);
      expect(store.containsKey(PerformancePrefsController.textShimmerKey), isFalse);
      expect(store.containsKey(PerformancePrefsController.textScrambleKey), isFalse);
      expect(store.containsKey(PerformancePrefsController.dynamicToolbarKey), isFalse);
      expect(defaults().progressiveBlur, isTrue);
      expect(defaults().textScramble, isFalse);
    });

    test('diagnostics include defaults and overrides', () async {
      start(tier: DeviceTier.high);
      await loaded(container);
      final holder = Provider<Map<String, Object?>>(performanceDiagnostics);
      final data = container.read(holder);
      expect((data['preferences'] as Map)['mode'], 'auto');
      expect(data['defaults'], contains('blur'));
    });
  });
}
