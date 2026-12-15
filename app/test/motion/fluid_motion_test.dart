import 'dart:math' as math;

import 'package:hermes_go/ui/common/pressable.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

/// The app's shell, as far as motion goes: the theme and scope `lib/app.dart` puts
/// around every page.
Widget shell(Widget home, {required bool fluid, bool reduced = false, ThemeMode mode = ThemeMode.light}) => MaterialApp(
  theme: buildLightTheme(fluid: fluid, instantPages: reduced),
  darkTheme: buildDarkTheme(fluid: fluid, instantPages: reduced),
  themeMode: mode,
  themeAnimationStyle: AnimationStyle.noAnimation,
  builder: (context, child) => MediaQuery(
    data: MediaQuery.of(context).copyWith(disableAnimations: reduced),
    child: AppMotionScope(
      fluid: fluid,
      child: ThemeRevealHost(child: child!),
    ),
  ),
  home: home,
);

void main() {
  group('AppMotion.fluid', () {
    Future<bool> read(WidgetTester tester, Widget Function(Widget) wrap) async {
      late bool value;
      await tester.pumpWidget(
        wrap(
          Builder(
            builder: (context) {
              value = AppMotion.fluid(context);
              return const SizedBox();
            },
          ),
        ),
      );
      return value;
    }

    testWidgets('off without a scope: previews and tests stay on the standard tier', (tester) async {
      expect(await read(tester, (child) => child), isFalse);
    });

    testWidgets('on under a fluid scope, and never with animations removed', (tester) async {
      expect(await read(tester, (child) => AppMotionScope(fluid: true, child: child)), isTrue);
      expect(await read(tester, (child) => AppMotionScope(fluid: false, child: child)), isFalse);
      expect(
        await read(
          tester,
          (child) => MediaQuery(
            data: const MediaQueryData(disableAnimations: true),
            child: AppMotionScope(fluid: true, child: child),
          ),
        ),
        isFalse,
      );
    });
  });

  group('SpringCurve', () {
    test('runs from 0 to 1 and a bouncing one passes 1 on the way', () {
      final curve = SpringCurve(SpringDescription.withDurationAndBounce(bounce: 0.2));
      expect(curve.transform(0), 0);
      expect(curve.transform(1), 1);
      final samples = [for (var i = 1; i < 100; i++) curve.transform(i / 100)];
      expect(samples.reduce(math.max), greaterThan(1));
      expect((samples.last - 1).abs(), lessThan(0.01));
    });

    test('the end of the curve joins 1 without a visible step', () {
      final curve = SpringCurve(AppMotion.riseSpring);
      expect((curve.transform(0.999) - 1).abs(), lessThan(0.003));
      expect((AppMotion.popCurve.transform(0.999) - 1).abs(), lessThan(0.012));
    });

    test('a bounce-free one never passes 1', () {
      final curve = SpringCurve(SpringDescription.withDurationAndBounce());
      for (var i = 1; i < 100; i++) {
        expect(curve.transform(i / 100), lessThanOrEqualTo(1));
      }
    });

    test('its duration is about how long the spring takes to rest', () {
      expect(AppMotion.popCurve.duration.inMilliseconds, inInclusiveRange(200, 450));
      expect(AppMotion.riseCurve.duration.inMilliseconds, inInclusiveRange(300, 900));
    });
  });

  group('FrameClock', () {
    const frame = Duration(microseconds: 16667);

    test('leaves time alone while off', () {
      final clock = FrameClock();
      expect(clock.adjust(Duration.zero), Duration.zero);
      expect(clock.adjust(const Duration(milliseconds: 200)), const Duration(milliseconds: 200));
    });

    test('a stalled frame only moves the clock by one step', () {
      final clock = FrameClock()..enabled = true;
      var raw = Duration.zero;
      clock.adjust(raw);
      raw += const Duration(milliseconds: 200);
      expect(clock.adjust(raw), clock.maxStep);
    });

    test('steady frames pass through untouched, at any refresh rate down to 30', () {
      for (final step in [frame, const Duration(microseconds: 8333), const Duration(microseconds: 33333)]) {
        final clock = FrameClock()..enabled = true;
        var raw = const Duration(seconds: 3);
        clock.adjust(raw);
        for (var i = 0; i < 100; i++) {
          raw += step;
          expect(clock.adjust(raw), raw);
        }
      }
    });

    test('after a stall time keeps its pace and never runs backwards', () {
      final clock = FrameClock()..enabled = true;
      var raw = Duration.zero;
      var last = clock.adjust(raw);
      for (final step in [frame, const Duration(milliseconds: 500), frame, frame, const Duration(seconds: 90), frame]) {
        raw += step;
        final now = clock.adjust(raw);
        expect(now, greaterThan(last));
        if (step == frame) expect(now - last, frame);
        last = now;
      }
    });

    test('turning it off keeps what was skipped, so nothing jumps ahead', () {
      final clock = FrameClock()..enabled = true;
      var raw = Duration.zero;
      clock.adjust(raw);
      raw += const Duration(milliseconds: 500);
      final before = clock.adjust(raw);
      clock.enabled = false;
      raw += frame;
      expect(clock.adjust(raw) - before, frame);
    });
  });

  group('AppInkGlow', () {
    Widget well({VoidCallback? onTap}) => Center(
      child: SizedBox(
        width: 200,
        height: 100,
        child: Material(child: InkWell(onTap: onTap ?? () {})),
      ),
    );

    testWidgets('the fluid theme glows from the finger and is gone after the tap', (tester) async {
      await tester.pumpWidget(shell(well(), fluid: true));
      final box = tester.renderObject<RenderBox>(find.byType(Material).last);
      final gesture = await tester.startGesture(tester.getCenter(find.byType(InkWell)));
      await tester.pump(const Duration(milliseconds: 150));
      await tester.pump(const Duration(milliseconds: 50));
      expect(box, paints..circle());
      await gesture.up();
      await tester.pumpAndSettle();
      expect(box, isNot(paints..circle()));
    });

    testWidgets('a quick tap still shows before it fades', (tester) async {
      await tester.pumpWidget(shell(well(), fluid: true));
      final box = tester.renderObject<RenderBox>(find.byType(Material).last);
      await tester.tap(find.byType(InkWell));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 60));
      expect(box, paints..circle());
      await tester.pumpAndSettle();
      expect(box, isNot(paints..circle()));
    });

    testWidgets('a scroll taking the pointer fades it, leaving nothing running', (tester) async {
      await tester.pumpWidget(
        shell(
          ListView(
            children: [
              SizedBox(height: 200, child: well()),
              const SizedBox(height: 2000),
            ],
          ),
          fluid: true,
        ),
      );
      final gesture = await tester.startGesture(tester.getCenter(find.byType(InkWell)));
      await tester.pump(const Duration(milliseconds: 200));
      await gesture.moveBy(const Offset(0, -80));
      await tester.pump();
      await gesture.up();
      await tester.pumpAndSettle();
      expect(tester.hasRunningAnimations, isFalse);
    });

    testWidgets('leaving the page mid-glow is clean', (tester) async {
      await tester.pumpWidget(shell(well(), fluid: true));
      await tester.startGesture(tester.getCenter(find.byType(InkWell)));
      await tester.pump(const Duration(milliseconds: 120));
      await tester.pumpWidget(const SizedBox());
      await tester.pump();
      expect(tester.takeException(), isNull);
    });

    testWidgets('the standard theme keeps the platform ripple', (tester) async {
      await tester.pumpWidget(shell(well(), fluid: false));
      final context = tester.element(find.byType(InkWell));
      expect(Theme.of(context).splashFactory, isNot(AppInkGlow.splashFactory));
    });

    testWidgets('rows without a ripple only glow on the fluid tier', (tester) async {
      Future<InteractiveInkFeatureFactory> factoryFor({required bool fluid}) async {
        await tester.pumpWidget(shell(const SizedBox(key: Key('probe')), fluid: fluid));
        return rowSplash(tester.element(find.byKey(const Key('probe'))));
      }

      expect(await factoryFor(fluid: true), AppInkGlow.splashFactory);
      expect(await factoryFor(fluid: false), NoSplash.splashFactory);
    });
  });

  group('Pressable', () {
    double scaleOf(WidgetTester tester) => tester.getRect(find.byKey(const Key('content'))).width / 200;

    Widget button() => Center(
      child: Pressable(
        onTap: () {},
        child: const SizedBox(key: Key('content'), width: 200, height: 80),
      ),
    );

    Future<List<double>> release(WidgetTester tester) async {
      final gesture = await tester.startGesture(tester.getCenter(find.byKey(const Key('content'))));
      for (var i = 0; i < 25; i++) {
        await tester.pump(const Duration(milliseconds: 16));
      }
      expect(scaleOf(tester), closeTo(AppMotion.pressScale, 0.001));
      await gesture.up();
      final scales = <double>[];
      for (var i = 0; i < 60; i++) {
        await tester.pump(const Duration(milliseconds: 16));
        scales.add(scaleOf(tester));
      }
      return scales;
    }

    testWidgets('a fluid release passes 1 a little and lands on it', (tester) async {
      await tester.pumpWidget(shell(button(), fluid: true));
      final scales = await release(tester);
      expect(scales.reduce(math.max), inExclusiveRange(1.001, 1.01));
      await tester.pumpAndSettle();
      expect(scaleOf(tester), 1);
    });

    testWidgets('a standard release never passes 1', (tester) async {
      await tester.pumpWidget(shell(button(), fluid: false));
      final scales = await release(tester);
      expect(scales.reduce(math.max), lessThanOrEqualTo(1));
      expect(scales.last, 1);
    });
  });
}
