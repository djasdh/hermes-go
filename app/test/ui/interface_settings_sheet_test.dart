import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/state/interface_settings_state.dart';
import 'package:hermes_go/ui/hermes/hermes_settings_sheet.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

Future<HermesChatController> _openInterfaceTab(WidgetTester tester, ProviderContainer container) async {
  final controller = HermesChatController();
  addTearDown(controller.dispose);
  await tester.pumpWidget(
    UncontrolledProviderScope(
      container: container,
      child: MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: Scaffold(
          body: Builder(
            builder: (context) => Center(
              child: TextButton(
                onPressed: () => unawaited(showHermesSettingsSheet(context, controller, initialTab: 4)),
                child: const Text('open-settings'),
              ),
            ),
          ),
        ),
      ),
    ),
  );
  await tester.tap(find.text('open-settings'));
  await tester.pumpAndSettle();
  return controller;
}

Finder _panelScrollable() {
  return find.descendant(of: find.byType(ListView), matching: find.byType(Scrollable)).first;
}

Future<void> _scrollTo(WidgetTester tester, Finder finder) async {
  await tester.scrollUntilVisible(finder, 120, scrollable: _panelScrollable());
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('interface tab renders all groups on a narrow screen without overflow', (tester) async {
    await tester.binding.setSurfaceSize(const Size(320, 640));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    SharedPreferences.setMockInitialValues(<String, Object>{});
    final container = ProviderContainer();
    addTearDown(container.dispose);

    await _openInterfaceTab(tester, container);
    expect(tester.takeException(), isNull);
    expect(find.text('对话界面'), findsOneWidget);
    expect(find.text('主题模式'), findsOneWidget);
    expect(find.text('跟随手机'), findsOneWidget);
    expect(find.text('思考框默认隐藏'), findsOneWidget);

    await _scrollTo(tester, find.byKey(const ValueKey('ui_show_collapsed_preview')));
    expect(tester.takeException(), isNull);

    await _scrollTo(tester, find.text('消息排版'));
    expect(tester.takeException(), isNull);

    await _scrollTo(tester, find.text('消息字号'));
    expect(find.byType(SegmentedButton<MessageTextScale>), findsOneWidget);
    expect(tester.takeException(), isNull);

    await _scrollTo(tester, find.text('启动行为'));
    expect(find.text('启动应用时自动启动本机 Hermes'), findsOneWidget);
    expect(tester.takeException(), isNull);

    await _scrollTo(tester, find.byKey(const ValueKey('ui_reset_defaults')));
    expect(find.text('恢复默认设置'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('toggling controls updates and persists interface settings', (tester) async {
    await tester.binding.setSurfaceSize(const Size(360, 720));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    SharedPreferences.setMockInitialValues(<String, Object>{});
    final container = ProviderContainer();
    addTearDown(container.dispose);

    await _openInterfaceTab(tester, container);

    await tester.tap(find.text('暗色模式'));
    await tester.pumpAndSettle();
    expect(container.read(interfaceSettingsProvider).themeMode, InterfaceThemeMode.dark);

    final thinkingSwitch = find.byKey(const ValueKey('ui_thinking_collapsed_by_default'));
    await _scrollTo(tester, thinkingSwitch);
    await tester.tap(thinkingSwitch);
    await tester.pumpAndSettle();
    expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isTrue);

    final batch5 = find.byKey(const ValueKey('ui_auto_collapse_batch_5'));
    await _scrollTo(tester, batch5);
    await tester.tap(batch5);
    await tester.pumpAndSettle();
    expect(container.read(interfaceSettingsProvider).autoCollapseThoughtBatch, 5);

    await _scrollTo(tester, find.text('消息字号'));
    await tester.tap(find.text('大'));
    await tester.pumpAndSettle();
    expect(container.read(interfaceSettingsProvider).messageTextScale, MessageTextScale.large);

    await _scrollTo(tester, find.text('消息密度'));
    await tester.tap(find.text('紧凑'));
    await tester.pumpAndSettle();
    expect(container.read(interfaceSettingsProvider).messageDensity, MessageDensity.compact);

    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getBool('ui.thinking_collapsed_by_default'), isTrue);
    expect(prefs.getInt('ui.auto_collapse_thought_batch'), 5);
    expect(prefs.getString('ui.message_text_scale'), 'large');
    expect(prefs.getString('ui.message_density'), 'compact');
    expect(prefs.getString('ui.theme_mode'), 'dark');
  });

  testWidgets('reset button restores defaults and shows confirmation snackbar', (tester) async {
    await tester.binding.setSurfaceSize(const Size(360, 720));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    SharedPreferences.setMockInitialValues(<String, Object>{
      'ui.thinking_collapsed_by_default': true,
      'ui.auto_collapse_thought_batch': 10,
      'ui.message_text_scale': 'small',
      'ui.auto_start_local_runtime': true,
      'ui.theme_mode': 'dark',
    });
    final container = ProviderContainer();
    addTearDown(container.dispose);

    await _openInterfaceTab(tester, container);

    final reset = find.byKey(const ValueKey('ui_reset_defaults'));
    await _scrollTo(tester, reset);
    await tester.tap(reset);
    await tester.pumpAndSettle();

    expect(find.text('已恢复默认界面设置'), findsOneWidget);
    final settings = container.read(interfaceSettingsProvider);
    expect(settings.thinkingCollapsedByDefault, isFalse);
    expect(settings.autoCollapseThoughtBatch, 3);
    expect(settings.messageTextScale, MessageTextScale.standard);
    expect(settings.autoStartLocalRuntime, isFalse);
    expect(settings.themeMode, InterfaceThemeMode.system);

    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getBool('ui.thinking_collapsed_by_default'), isNull);
    expect(prefs.getInt('ui.auto_collapse_thought_batch'), isNull);
    expect(prefs.getString('ui.message_text_scale'), isNull);
    expect(prefs.getBool('ui.auto_start_local_runtime'), isNull);
    expect(prefs.getString('ui.theme_mode'), isNull);

    await tester.pump(const Duration(seconds: 5));
    await tester.pumpAndSettle();
  });
}
