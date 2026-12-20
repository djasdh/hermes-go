import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_process_summary.dart';
import 'package:hermes_go/ui/theme/theme.dart';

Widget _wrap(Widget child) {
  return MaterialApp(
    theme: buildLightTheme(accent: AppAccent.rhine),
    home: Scaffold(body: Center(child: child)),
  );
}

void main() {
  test('maps common tool names to summary icons', () {
    expect(hermesToolIcon('terminal'), Icons.terminal_rounded);
    expect(hermesToolIcon('execute_code'), Icons.terminal_rounded);
    expect(hermesToolIcon('python'), Icons.code_rounded);
    expect(hermesToolIcon('web_search'), Icons.language_rounded);
    expect(hermesToolIcon('grep_files'), Icons.search_rounded);
    expect(hermesToolIcon('read_file'), Icons.description_outlined);
    expect(hermesToolIcon('vision_analyze'), Icons.image_outlined);
    expect(hermesToolIcon('remember'), Icons.psychology_alt_outlined);
    expect(hermesToolIcon('custom_tool'), Icons.build_circle_outlined);
  });

  testWidgets('collapsed summary shows step icons and toggles on tap', (
    tester,
  ) async {
    var toggles = 0;
    await tester.pumpWidget(
      _wrap(
        HermesProcessSummary(
          steps: const [
            HermesProcessStep.thought(),
            HermesProcessStep.tool(toolName: 'terminal'),
            HermesProcessStep.tool(toolName: 'web_search', running: true),
          ],
          label: '2 tools, 1 thought',
          expanded: false,
          onToggle: () => toggles++,
        ),
      ),
    );
    expect(
      find.byKey(const ValueKey('hermes-process-summary')),
      findsOneWidget,
    );
    expect(find.byKey(const ValueKey('hermes-process-step-0')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-process-step-1')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-process-step-2')), findsOneWidget);
    expect(find.text('2 tools, 1 thought'), findsOneWidget);
    expect(find.byIcon(Icons.terminal_rounded), findsOneWidget);
    expect(find.byIcon(Icons.language_rounded), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsOneWidget);

    await tester.tap(
      find.byKey(const ValueKey('hermes-process-summary-toggle')),
    );
    expect(toggles, 1);
    expect(tester.takeException(), isNull);
  });

  testWidgets('expanded summary shows minimize affordance and overflow count', (
    tester,
  ) async {
    await tester.pumpWidget(
      _wrap(
        HermesProcessSummary(
          steps: List.generate(
            7,
            (i) => HermesProcessStep.tool(
              toolName: i.isEven ? 'terminal' : 'read_file',
            ),
          ),
          label: '7 tools',
          expanded: true,
          onToggle: () {},
        ),
      ),
    );
    expect(find.byKey(const ValueKey('hermes-process-step-4')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-process-step-5')), findsNothing);
    expect(find.text('+2'), findsOneWidget);
    expect(find.byIcon(Icons.minimize_rounded), findsOneWidget);
  });
}
