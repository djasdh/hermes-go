import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/state/interface_settings_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  test('thinking-collapsed UI setting defaults off and persists changes', () async {
    SharedPreferences.setMockInitialValues(<String, Object>{});
    final container = ProviderContainer();
    addTearDown(container.dispose);

    expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isFalse);

    await container.read(interfaceSettingsProvider.notifier).setThinkingCollapsedByDefault(true);
    expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isTrue);

    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getBool('ui.thinking_collapsed_by_default'), isTrue);
  });

  test('stored thinking-collapsed preference is loaded on startup', () async {
    SharedPreferences.setMockInitialValues(<String, Object>{'ui.thinking_collapsed_by_default': true});
    final container = ProviderContainer();
    addTearDown(container.dispose);
    container.listen(interfaceSettingsProvider, (_, _) {});

    // Wait for the async load to finish.
    for (var i = 0; i < 50 && !container.read(interfaceSettingsProvider).loaded; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 10));
    }
    expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isTrue);
  });
}
