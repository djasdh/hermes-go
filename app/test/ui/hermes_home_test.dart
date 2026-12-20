import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_view.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/hermes/hermes_theme.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrap(Widget child) {
  return ProviderScope(
    child: MaterialApp(
      theme: buildLightTheme(accent: AppAccent.rhine),
      home: Scaffold(backgroundColor: Colors.transparent, body: child),
    ),
  );
}

Future<void> _pumpFor(WidgetTester tester, double seconds) async {
  final frames = (seconds * 60).round();
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 16));
  }
}

void main() {
  testWidgets('空会话只显示中央吉祥物，打开 Live 后可以返回首页', (tester) async {
    tester.view.physicalSize = const Size(1170, 2532);
    tester.view.devicePixelRatio = 3.0;
    addTearDown(tester.view.reset);

    await tester.pumpWidget(_wrap(const HermesHomePage()));
    await _pumpFor(tester, 0.3);

    expect(find.byType(PetView), findsOneWidget);
    expect(find.text('Hermes'), findsOneWidget);
    expect(find.text('Live'), findsOneWidget);
    expect(find.text('今天想一起研究什么？'), findsOneWidget);
    expect(find.text('和 Hermes 说点什么……'), findsOneWidget);

    expect(find.byKey(const ValueKey('hermes-mini-pet-idle')), findsNothing);

    // 打开独立语音页后，由用户手动开始通话。
    await tester.tap(find.text('Live'));
    await _pumpFor(tester, 0.8);
    expect(find.text('Live 语音'), findsOneWidget);
    expect(
      find.descendant(of: find.byKey(const ValueKey('live-mascot')), matching: find.byType(PetView)),
      findsOneWidget,
    );
    expect(find.text('开始 Live'), findsOneWidget);

    await tester.tap(find.byTooltip('返回'));
    await _pumpFor(tester, 0.8);
    expect(find.byType(PetView), findsOneWidget);
    expect(find.text('今天想一起研究什么？'), findsOneWidget);
  });

  test('timestamp and turn timer formatting', () {
    final time = DateTime(2026, 12, 17, 20, 48);
    expect(formatHermesTimestamp(time, const Locale('zh')), '12月17日 20:48');
    expect(formatHermesTimestamp(time, const Locale('en')), 'Dec 17, 20:48');
    expect(formatTurnElapsed(const Duration(seconds: 4)), '0:04');
    expect(formatTurnElapsed(const Duration(seconds: 65)), '1:05');
  });
}
