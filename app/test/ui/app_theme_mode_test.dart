import 'package:flutter/material.dart';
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
}
