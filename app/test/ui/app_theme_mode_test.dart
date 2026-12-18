import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/app.dart';
import 'package:hermes_go/state/interface_settings_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  testWidgets('HermesApp applies the persisted interface theme mode', (tester) async {
    SharedPreferences.setMockInitialValues({'ui.theme_mode': 'dark'});
    final container = ProviderContainer();
    addTearDown(container.dispose);

    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: const HermesApp(home: Scaffold(body: Text('theme probe'))),
      ),
    );
    await tester.pumpAndSettle();

    expect(Theme.of(tester.element(find.text('theme probe'))).brightness, Brightness.dark);

    await container.read(interfaceSettingsProvider.notifier).update(themeMode: InterfaceThemeMode.light);
    await tester.pumpAndSettle();
    expect(Theme.of(tester.element(find.text('theme probe'))).brightness, Brightness.light);
  });

  testWidgets('HermesApp syncs the accessibility overlay with the active ColorScheme', (tester) async {
    SharedPreferences.setMockInitialValues({'ui.theme_mode': 'dark'});
    const channel = MethodChannel('hermes/dynamic_color');
    final calls = <MethodCall>[];
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    final container = ProviderContainer();
    addTearDown(container.dispose);

    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: const HermesApp(home: Scaffold(body: Text('overlay probe'))),
      ),
    );
    await tester.pumpAndSettle();

    final darkScheme = Theme.of(tester.element(find.text('overlay probe'))).colorScheme;
    final dark = calls.where((c) => c.method == 'overlay').last.arguments as Map<Object?, Object?>;
    expect(dark['dark'], isTrue);
    expect(dark['surface'], darkScheme.surfaceContainerHigh.toARGB32());
    expect(dark['field'], darkScheme.surfaceContainerHighest.toARGB32());
    expect(dark['accent'], darkScheme.primary.toARGB32());
    expect(dark['onAccent'], darkScheme.onPrimary.toARGB32());
    expect(dark['line'], darkScheme.outlineVariant.toARGB32());
    expect(dark['outline'], darkScheme.outline.toARGB32());
    expect(dark['danger'], darkScheme.error.toARGB32());
    expect(dark['dangerSoft'], darkScheme.errorContainer.toARGB32());

    await container.read(interfaceSettingsProvider.notifier).update(themeMode: InterfaceThemeMode.light);
    await tester.pumpAndSettle();

    final lightScheme = Theme.of(tester.element(find.text('overlay probe'))).colorScheme;
    final light = calls.where((c) => c.method == 'overlay').last.arguments as Map<Object?, Object?>;
    expect(light['dark'], isFalse);
    expect(light['surface'], lightScheme.surfaceContainerLowest.toARGB32());
    expect(light['surfaceAlt'], lightScheme.surfaceContainerLow.toARGB32());
    expect(light['accent'], lightScheme.primary.toARGB32());
    expect(light['soft'], lightScheme.primaryContainer.toARGB32());
  });
}
