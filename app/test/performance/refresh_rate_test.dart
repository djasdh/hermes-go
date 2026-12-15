import 'dart:async';
import 'dart:io' show Platform;

import 'package:hermes_go/performance/performance_state.dart';
import 'package:hermes_go/performance/refresh_rate.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    RefreshRateService.instance.resetForTest();
    RefreshRateService.operatingSystem = Platform.operatingSystem;
  });

  tearDown(() {
    RefreshRateService.instance.resetForTest();
    RefreshRateService.operatingSystem = Platform.operatingSystem;
  });

  Future<void> waitLoaded(ProviderContainer container) async {
    final notifier = container.read(performancePrefsProvider.notifier);
    await notifier.ready;
    for (var i = 0; i < 40; i++) {
      if (container.read(performancePrefsProvider).loaded) return;
      await Future<void>.delayed(Duration.zero);
    }
    fail('preferences did not finish loading');
  }

  test('the stored choice loads and saves', () async {
    SharedPreferences.setMockInitialValues({'performance.refresh_rate': 'system'});
    final container = ProviderContainer();
    addTearDown(container.dispose);
    await waitLoaded(container);
    expect(container.read(performancePrefsProvider).refreshRate, RefreshRateMode.system);
    await container.read(performancePrefsProvider.notifier).setRefreshRate(RefreshRateMode.max);
    expect(container.read(performancePrefsProvider).refreshRate, RefreshRateMode.max);
    expect((await SharedPreferences.getInstance()).getString('performance.refresh_rate'), 'max');
  });

  test('the default is auto, and old installs read as auto', () async {
    final container = ProviderContainer();
    addTearDown(container.dispose);
    await waitLoaded(container);
    expect(container.read(performancePrefsProvider).refreshRate, RefreshRateMode.auto);
  });

  List<String> record() {
    final calls = <String>[];
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(RefreshRateService.channel, (call) async {
      calls.add('${call.method} ${(call.arguments as Map<Object?, Object?>).values.single}');
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(RefreshRateService.channel, null));
    return calls;
  }

  Duration frames(int count, Duration gap, {Duration from = Duration.zero}) {
    var at = from;
    for (var i = 0; i < count; i++) {
      at += gap;
      RefreshRateService.instance.frameForTest(at);
    }
    return at;
  }

  const cadence = Duration(milliseconds: 8);
  const blink = Duration(milliseconds: 500);
  const idleAnimation = Duration(milliseconds: 50);

  test('mode changes reach the platform once', () async {
    final calls = record();
    final service = RefreshRateService.instance;
    service.start();
    await service.setMode(RefreshRateMode.max);
    await service.setMode(RefreshRateMode.max);
    await Future<void>.delayed(Duration.zero);
    expect(calls, ['setRefreshRateMode auto', 'setRefreshRateMode max']);
  });

  testWidgets('a blinking cursor and a 20 fps idle animation never pin 120 Hz', (tester) async {
    final calls = record();
    RefreshRateService.instance.start();
    var at = Duration.zero;
    for (var i = 0; i < 10; i++) {
      at = frames(1, blink, from: at);
      await tester.pump(blink);
    }
    for (var i = 0; i < 40; i++) {
      at = frames(1, idleAnimation, from: at);
      await tester.pump(idleAnimation);
    }
    expect(calls, ['setRefreshRateMode auto']);
  });

  testWidgets('motion cadence activates within a few frames and releases even while a cursor blinks', (
    tester,
  ) async {
    final calls = record();
    RefreshRateService.instance.start();
    var at = frames(1, blink);
    at = frames(RefreshRateService.motionFrames - 1, cadence, from: at);
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto']);
    at = frames(1, cadence, from: at);
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto', 'setFrameActive true']);
    for (var i = 0; i < 16; i++) {
      await tester.pump(idleAnimation);
      at = frames(1, idleAnimation, from: at);
    }
    expect(calls, ['setRefreshRateMode auto', 'setFrameActive true', 'setFrameActive false']);
    at = frames(RefreshRateService.motionFrames + 1, const Duration(milliseconds: 34), from: at + blink);
    await tester.pump();
    expect(calls.last, 'setFrameActive true');
    await tester.pump(RefreshRateService.idleAfter);
    expect(calls.last, 'setFrameActive false');
  });

  testWidgets('24 Hz and 30 Hz LTPO non-touch animations boost within 2 motion gaps', (tester) async {
    final calls = record();
    RefreshRateService.instance.start();
    var at = frames(1, blink);
    at = frames(1, const Duration(milliseconds: 42), from: at);
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto']);
    at = frames(1, const Duration(milliseconds: 42), from: at);
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto', 'setFrameActive true']);
    await tester.pump(RefreshRateService.idleAfter);
    expect(calls.last, 'setFrameActive false');

    calls.clear();
    at = frames(1, blink, from: at);
    at = frames(2, const Duration(milliseconds: 34), from: at);
    await tester.pump();
    expect(calls, ['setFrameActive true']);
    await tester.pump(RefreshRateService.idleAfter);
    expect(calls, ['setFrameActive true', 'setFrameActive false']);
  });

  testWidgets('long motion says active once, with no renewals and no timer per frame', (tester) async {
    final calls = record();
    RefreshRateService.instance.start();
    var timers = 0;
    final counted = Zone.current.fork(
      specification: ZoneSpecification(
        createTimer: (self, parent, zone, duration, callback) {
          timers++;
          return parent.createTimer(zone, duration, callback);
        },
      ),
    );
    var at = Duration.zero;
    for (var i = 0; i < 1000; i++) {
      await tester.pump(cadence);
      at += cadence;
      counted.run(() => RefreshRateService.instance.frameForTest(at));
    }
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto', 'setFrameActive true']);
    await tester.pump(RefreshRateService.idleAfter);
    expect(calls.last, 'setFrameActive false');
    expect(timers, lessThan(20));
  });

  testWidgets('modes pass through and frames do nothing outside auto', (tester) async {
    final calls = record();
    final service = RefreshRateService.instance;
    service.start();
    await service.setMode(RefreshRateMode.max);
    frames(10, cadence);
    await service.setMode(RefreshRateMode.system);
    await tester.pump();
    expect(calls, ['setRefreshRateMode auto', 'setRefreshRateMode max', 'setRefreshRateMode system']);
  });
}
