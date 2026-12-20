import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/mini_pet_avatar.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _host({required MiniPetActivity activity, String? toolName, bool reduced = false}) {
  return MaterialApp(
    theme: buildLightTheme(accent: AppAccent.rhine),
    home: MediaQuery(
      data: MediaQueryData(disableAnimations: reduced),
      child: Scaffold(
        body: Center(
          child: Builder(
            builder: (context) =>
                MiniPetAvatar(palette: PetPalette.resolve(context, 'rhine'), activity: activity, toolName: toolName),
          ),
        ),
      ),
    ),
  );
}

MiniPetPainter _painter(WidgetTester tester) {
  final paint = tester.widget<CustomPaint>(
    find.descendant(of: find.byType(MiniPetAvatar), matching: find.byType(CustomPaint)),
  );
  return paint.painter! as MiniPetPainter;
}

Finder _phaseKey(String name) => find.byKey(ValueKey('hermes-mini-pet-$name'));

void main() {
  test('tool names map to compact visual families', () {
    expect(miniPetToolKindFor(null), MiniPetToolKind.generic);
    expect(miniPetToolKindFor('mcp__phone__tap'), MiniPetToolKind.phone);
    expect(miniPetToolKindFor('web_search'), MiniPetToolKind.search);
    expect(miniPetToolKindFor('browser_navigate'), MiniPetToolKind.search);
    expect(miniPetToolKindFor('terminal'), MiniPetToolKind.terminal);
    expect(miniPetToolKindFor('execute_code'), MiniPetToolKind.terminal);
    expect(miniPetToolKindFor('read_file'), MiniPetToolKind.generic);
  });

  testWidgets('idle square becomes a thinking ball and completion returns to square', (tester) async {
    await tester.pumpWidget(_host(activity: MiniPetActivity.idle));
    expect(_phaseKey('idle'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.idle);
    expect(_painter(tester).morph.value, closeTo(0, 0.001));

    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking));
    expect(_phaseKey('thinking'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.thinking);
    expect(_painter(tester).fromPhase, MiniPetVisualPhase.idle);
    await tester.pump(const Duration(milliseconds: 90));
    final midMorph = _painter(tester).morph.value;
    expect(midMorph, greaterThan(0.05));
    expect(midMorph, lessThan(0.99), reason: '方形到圆球需要逐帧过渡，而不是瞬间跳变');
    await tester.pump(const Duration(milliseconds: 320));
    expect(_painter(tester).morph.value, closeTo(1, 0.002));

    await tester.pumpWidget(_host(activity: MiniPetActivity.idle));
    expect(_phaseKey('completed'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.completed);
    expect(_painter(tester).morph.value, closeTo(1, 0.002));
    await tester.pump(const Duration(milliseconds: 160));
    expect(_phaseKey('completed'), findsOneWidget);
    expect(_painter(tester).reaction.value, greaterThan(0));
    expect(_painter(tester).reaction.value, lessThan(1));

    // 完成表情先保持圆球并轻弹，随后才开始圆角回收。
    await tester.pump(const Duration(milliseconds: 500));
    expect(_phaseKey('idle'), findsOneWidget);
    expect(_painter(tester).fromPhase, MiniPetVisualPhase.completed);
    expect(_painter(tester).phase, MiniPetVisualPhase.idle);
    expect(_painter(tester).morph.value, greaterThan(0.9));

    await tester.pump(const Duration(milliseconds: 240));
    final returning = _painter(tester).morph.value;
    expect(returning, greaterThan(0.01));
    expect(returning, lessThan(0.99), reason: '恢复方形同样需要连续过渡');
    await tester.pump(const Duration(milliseconds: 300));
    expect(_painter(tester).morph.value, closeTo(0, 0.002));
  });

  testWidgets('tool keeps the ball, swaps the badge family and failure settles to thinking', (tester) async {
    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_painter(tester).morph.value, closeTo(1, 0.002));

    await tester.pumpWidget(_host(activity: MiniPetActivity.tool, toolName: 'mcp__phone__tap'));
    expect(_phaseKey('tool'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.tool);
    expect(_painter(tester).toolKind, MiniPetToolKind.phone);
    await tester.pump(const Duration(milliseconds: 260));
    expect(_painter(tester).morph.value, closeTo(1, 0.002));

    await tester.pumpWidget(_host(activity: MiniPetActivity.tool, toolName: 'web_search'));
    expect(_painter(tester).fromToolKind, MiniPetToolKind.phone);
    expect(_painter(tester).toolKind, MiniPetToolKind.search);
    await tester.pump(const Duration(milliseconds: 260));
    expect(_painter(tester).phase, MiniPetVisualPhase.tool);

    await tester.pumpWidget(_host(activity: MiniPetActivity.toolFailed, toolName: 'web_search'));
    expect(_phaseKey('toolFailed'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.toolFailed);
    await tester.pump(const Duration(milliseconds: 760));
    expect(_phaseKey('thinking'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.thinking);
    expect(_painter(tester).morph.value, closeTo(1, 0.002));

    // 父级仍停留在 toolFailed 时又来了一个失败工具：重新播放一次失败表情。
    await tester.pumpWidget(_host(activity: MiniPetActivity.toolFailed, toolName: 'terminal'));
    expect(_phaseKey('toolFailed'), findsOneWidget);
    expect(_painter(tester).toolKind, MiniPetToolKind.terminal);
    await tester.pump(const Duration(milliseconds: 300));
    expect(_painter(tester).phase, MiniPetVisualPhase.toolFailed);
    expect(_painter(tester).fromPhase, MiniPetVisualPhase.thinking);
  });

  testWidgets('a new turn interrupts completion without snapping back to square', (tester) async {
    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking));
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pumpWidget(_host(activity: MiniPetActivity.idle));
    await tester.pump(const Duration(milliseconds: 640)); // 完成表情保持结束，开始回收方形
    await tester.pump(const Duration(milliseconds: 200)); // 回收进行到中途
    final beforeNewTurn = _painter(tester).morph.value;
    expect(beforeNewTurn, greaterThan(0.05));
    expect(beforeNewTurn, lessThan(0.99));

    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking));
    expect(_phaseKey('thinking'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 80));
    final carrying = _painter(tester).morph.value;
    expect(carrying, greaterThan(beforeNewTurn));
    expect(carrying, lessThan(0.99));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_phaseKey('thinking'), findsOneWidget);
    expect(_painter(tester).morph.value, closeTo(1, 0.002));
  });

  testWidgets('reduced motion snaps shape but still plays completion expression', (tester) async {
    await tester.pumpWidget(_host(activity: MiniPetActivity.idle, reduced: true));
    expect(_painter(tester).reducedMotion, isTrue);
    expect(_painter(tester).morph.value, closeTo(0, 0.001));

    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking, reduced: true));
    expect(_phaseKey('thinking'), findsOneWidget);
    expect(_painter(tester).morph.value, closeTo(1, 0.001));

    await tester.pump(const Duration(milliseconds: 300));
    await tester.pumpWidget(_host(activity: MiniPetActivity.idle, reduced: true));
    expect(_phaseKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 100));
    expect(_painter(tester).phase, MiniPetVisualPhase.completed);

    await tester.pump(const Duration(milliseconds: 560));
    expect(_phaseKey('idle'), findsOneWidget);
    expect(_painter(tester).phase, MiniPetVisualPhase.idle);
    expect(_painter(tester).morph.value, closeTo(0, 0.001));
  });

  testWidgets('long thinking changes to an exhausted expression', (tester) async {
    await tester.pumpWidget(_host(activity: MiniPetActivity.thinking));
    expect(_painter(tester).phase, MiniPetVisualPhase.thinking);
    await tester.pump(const Duration(seconds: 3, milliseconds: 900));
    expect(_painter(tester).phase, MiniPetVisualPhase.thinking);
    await tester.pump(const Duration(milliseconds: 200));
    expect(_painter(tester).phase, MiniPetVisualPhase.thinkingExhausted);
    expect(_painter(tester).morph.value, closeTo(1, 0.002));
  });
}
