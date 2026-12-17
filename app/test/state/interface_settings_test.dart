import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/state/interface_settings_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

Future<InterfaceSettings> _waitLoaded(ProviderContainer container) async {
  container.listen(interfaceSettingsProvider, (_, _) {});
  for (var i = 0; i < 200 && !container.read(interfaceSettingsProvider).loaded; i++) {
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
  final settings = container.read(interfaceSettingsProvider);
  expect(settings.loaded, isTrue, reason: 'interface settings should finish async load');
  return settings;
}

void main() {
  group('InterfaceSettings defaults', () {
    test('model defaults match the documented values', () {
      const settings = InterfaceSettings();
      expect(settings.loaded, isFalse);
      expect(settings.thinkingCollapsedByDefault, isFalse);
      expect(settings.toolCardsExpandedByDefault, isFalse);
      expect(settings.autoCollapseThoughtBatch, 3);
      expect(settings.showThinkingTiming, isTrue);
      expect(settings.showThinkingRate, isTrue);
      expect(settings.collapseProcessOnTurnComplete, isFalse);
      expect(settings.showTurnSummary, isTrue);
      expect(settings.showCollapsedPreview, isTrue);
      expect(settings.messageTextScale, MessageTextScale.standard);
      expect(settings.messageDensity, MessageDensity.comfortable);
      expect(settings.showMessageMeta, isTrue);
      expect(settings.codeBlockWrap, isFalse);
      expect(settings.showCodeLineNumbers, isFalse);
      expect(settings.showReplyFooter, isFalse);
      expect(settings.autoStartLocalRuntime, isFalse);
    });

    test('enum metadata matches expected factors and labels', () {
      expect(MessageTextScale.small.factor, 0.9);
      expect(MessageTextScale.small.label, '小');
      expect(MessageTextScale.standard.factor, 1.0);
      expect(MessageTextScale.standard.label, '标准');
      expect(MessageTextScale.large.factor, 1.15);
      expect(MessageTextScale.large.label, '大');
      expect(MessageDensity.compact.label, '紧凑');
      expect(MessageDensity.comfortable.label, '舒适');
    });

    test('copyWith updates only provided fields', () {
      const original = InterfaceSettings(loaded: true, showTurnSummary: true, showMessageMeta: true);
      final changed = original.copyWith(
        thinkingCollapsedByDefault: true,
        autoCollapseThoughtBatch: 5,
        messageTextScale: MessageTextScale.small,
      );
      expect(changed.loaded, isTrue);
      expect(changed.thinkingCollapsedByDefault, isTrue);
      expect(changed.autoCollapseThoughtBatch, 5);
      expect(changed.messageTextScale, MessageTextScale.small);
      expect(changed.showTurnSummary, isTrue);
      expect(changed.showMessageMeta, isTrue);
      expect(changed.messageDensity, MessageDensity.comfortable);
    });

    test('provider starts with defaults and completes async load', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final container = ProviderContainer();
      addTearDown(container.dispose);

      final initial = container.read(interfaceSettingsProvider);
      expect(initial.loaded, isFalse);
      expect(initial.thinkingCollapsedByDefault, isFalse);
      expect(initial.autoCollapseThoughtBatch, 3);
      expect(initial.messageTextScale, MessageTextScale.standard);
      expect(initial.messageDensity, MessageDensity.comfortable);

      final loaded = await _waitLoaded(container);
      expect(loaded.loaded, isTrue);
      expect(loaded.thinkingCollapsedByDefault, isFalse);
      expect(loaded.toolCardsExpandedByDefault, isFalse);
      expect(loaded.autoCollapseThoughtBatch, 3);
      expect(loaded.showThinkingTiming, isTrue);
      expect(loaded.showThinkingRate, isTrue);
      expect(loaded.collapseProcessOnTurnComplete, isFalse);
      expect(loaded.showTurnSummary, isTrue);
      expect(loaded.showCollapsedPreview, isTrue);
      expect(loaded.messageTextScale, MessageTextScale.standard);
      expect(loaded.messageDensity, MessageDensity.comfortable);
      expect(loaded.showMessageMeta, isTrue);
      expect(loaded.codeBlockWrap, isFalse);
      expect(loaded.showCodeLineNumbers, isFalse);
      expect(loaded.showReplyFooter, isFalse);
      expect(loaded.autoStartLocalRuntime, isFalse);
    });
  });

  group('InterfaceSettingsController persistence', () {
    test('update changes state, persists all keys and reloads in a fresh container', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final container = ProviderContainer();
      addTearDown(container.dispose);
      final notifier = container.read(interfaceSettingsProvider.notifier);

      await notifier.update(
        thinkingCollapsedByDefault: true,
        toolCardsExpandedByDefault: true,
        autoCollapseThoughtBatch: 10,
        showThinkingTiming: false,
        showThinkingRate: false,
        collapseProcessOnTurnComplete: true,
        showTurnSummary: false,
        showCollapsedPreview: false,
        messageTextScale: MessageTextScale.large,
        messageDensity: MessageDensity.compact,
        showMessageMeta: false,
        codeBlockWrap: true,
        showCodeLineNumbers: true,
        showReplyFooter: true,
        autoStartLocalRuntime: true,
      );

      final updated = container.read(interfaceSettingsProvider);
      expect(updated.loaded, isTrue);
      expect(updated.thinkingCollapsedByDefault, isTrue);
      expect(updated.toolCardsExpandedByDefault, isTrue);
      expect(updated.autoCollapseThoughtBatch, 10);
      expect(updated.showThinkingTiming, isFalse);
      expect(updated.showThinkingRate, isFalse);
      expect(updated.collapseProcessOnTurnComplete, isTrue);
      expect(updated.showTurnSummary, isFalse);
      expect(updated.showCollapsedPreview, isFalse);
      expect(updated.messageTextScale, MessageTextScale.large);
      expect(updated.messageDensity, MessageDensity.compact);
      expect(updated.showMessageMeta, isFalse);
      expect(updated.codeBlockWrap, isTrue);
      expect(updated.showCodeLineNumbers, isTrue);
      expect(updated.showReplyFooter, isTrue);
      expect(updated.autoStartLocalRuntime, isTrue);

      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getBool('ui.thinking_collapsed_by_default'), isTrue);
      expect(prefs.getBool('ui.tool_cards_expanded_by_default'), isTrue);
      expect(prefs.getInt('ui.auto_collapse_thought_batch'), 10);
      expect(prefs.getBool('ui.show_thinking_timing'), isFalse);
      expect(prefs.getBool('ui.show_thinking_rate'), isFalse);
      expect(prefs.getBool('ui.collapse_process_on_turn_complete'), isTrue);
      expect(prefs.getBool('ui.show_turn_summary'), isFalse);
      expect(prefs.getBool('ui.show_collapsed_preview'), isFalse);
      expect(prefs.getString('ui.message_text_scale'), 'large');
      expect(prefs.getString('ui.message_density'), 'compact');
      expect(prefs.getBool('ui.show_message_meta'), isFalse);
      expect(prefs.getBool('ui.code_block_wrap'), isTrue);
      expect(prefs.getBool('ui.show_code_line_numbers'), isTrue);
      expect(prefs.getBool('ui.show_reply_footer'), isTrue);
      expect(prefs.getBool('ui.auto_start_local_runtime'), isTrue);

      final fresh = ProviderContainer();
      addTearDown(fresh.dispose);
      final reloaded = await _waitLoaded(fresh);
      expect(reloaded.thinkingCollapsedByDefault, isTrue);
      expect(reloaded.toolCardsExpandedByDefault, isTrue);
      expect(reloaded.autoCollapseThoughtBatch, 10);
      expect(reloaded.showThinkingTiming, isFalse);
      expect(reloaded.showThinkingRate, isFalse);
      expect(reloaded.collapseProcessOnTurnComplete, isTrue);
      expect(reloaded.showTurnSummary, isFalse);
      expect(reloaded.showCollapsedPreview, isFalse);
      expect(reloaded.messageTextScale, MessageTextScale.large);
      expect(reloaded.messageDensity, MessageDensity.compact);
      expect(reloaded.showMessageMeta, isFalse);
      expect(reloaded.codeBlockWrap, isTrue);
      expect(reloaded.showCodeLineNumbers, isTrue);
      expect(reloaded.showReplyFooter, isTrue);
      expect(reloaded.autoStartLocalRuntime, isTrue);
    });

    test('partial update preserves other fields', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final container = ProviderContainer();
      addTearDown(container.dispose);
      final notifier = container.read(interfaceSettingsProvider.notifier);

      await notifier.update(codeBlockWrap: true, messageTextScale: MessageTextScale.small);
      await notifier.update(showReplyFooter: true);

      final settings = container.read(interfaceSettingsProvider);
      expect(settings.loaded, isTrue);
      expect(settings.codeBlockWrap, isTrue);
      expect(settings.messageTextScale, MessageTextScale.small);
      expect(settings.showReplyFooter, isTrue);
      expect(settings.thinkingCollapsedByDefault, isFalse);
      expect(settings.autoCollapseThoughtBatch, 3);

      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getBool('ui.code_block_wrap'), isTrue);
      expect(prefs.getString('ui.message_text_scale'), 'small');
      expect(prefs.getBool('ui.show_reply_footer'), isTrue);
    });

    test('stored values are loaded on startup, including batch 0', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{
        'ui.thinking_collapsed_by_default': true,
        'ui.tool_cards_expanded_by_default': true,
        'ui.auto_collapse_thought_batch': 0,
        'ui.show_thinking_timing': false,
        'ui.show_thinking_rate': false,
        'ui.collapse_process_on_turn_complete': true,
        'ui.show_turn_summary': false,
        'ui.show_collapsed_preview': false,
        'ui.message_text_scale': 'small',
        'ui.message_density': 'compact',
        'ui.show_message_meta': false,
        'ui.code_block_wrap': true,
        'ui.show_code_line_numbers': true,
        'ui.show_reply_footer': true,
        'ui.auto_start_local_runtime': true,
      });
      final container = ProviderContainer();
      addTearDown(container.dispose);

      final settings = await _waitLoaded(container);
      expect(settings.thinkingCollapsedByDefault, isTrue);
      expect(settings.toolCardsExpandedByDefault, isTrue);
      expect(settings.autoCollapseThoughtBatch, 0);
      expect(settings.showThinkingTiming, isFalse);
      expect(settings.showThinkingRate, isFalse);
      expect(settings.collapseProcessOnTurnComplete, isTrue);
      expect(settings.showTurnSummary, isFalse);
      expect(settings.showCollapsedPreview, isFalse);
      expect(settings.messageTextScale, MessageTextScale.small);
      expect(settings.messageDensity, MessageDensity.compact);
      expect(settings.showMessageMeta, isFalse);
      expect(settings.codeBlockWrap, isTrue);
      expect(settings.showCodeLineNumbers, isTrue);
      expect(settings.showReplyFooter, isTrue);
      expect(settings.autoStartLocalRuntime, isTrue);
    });

    test('invalid batch and unknown enum names fall back to defaults', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{
        'ui.auto_collapse_thought_batch': 7,
        'ui.message_text_scale': 'huge',
        'ui.message_density': 'cozy',
      });
      final container = ProviderContainer();
      addTearDown(container.dispose);

      final settings = await _waitLoaded(container);
      expect(settings.autoCollapseThoughtBatch, 3);
      expect(settings.messageTextScale, MessageTextScale.standard);
      expect(settings.messageDensity, MessageDensity.comfortable);
    });

    test('batch with non-int storage also falls back to default 3', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{
        'ui.auto_collapse_thought_batch': 'five',
      });
      final container = ProviderContainer();
      addTearDown(container.dispose);

      final settings = await _waitLoaded(container);
      expect(settings.autoCollapseThoughtBatch, 3);
    });

    test('valid batch options 0, 3, 5, 10 are accepted', () async {
      for (final batch in <int>[0, 3, 5, 10]) {
        SharedPreferences.setMockInitialValues(<String, Object>{
          'ui.auto_collapse_thought_batch': batch,
        });
        final container = ProviderContainer();
        addTearDown(container.dispose);
        final settings = await _waitLoaded(container);
        expect(settings.autoCollapseThoughtBatch, batch, reason: 'batch $batch should load');
      }
    });

    test('setThinkingCollapsedByDefault remains compatible', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final container = ProviderContainer();
      addTearDown(container.dispose);

      await container.read(interfaceSettingsProvider.notifier).setThinkingCollapsedByDefault(true);
      expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isTrue);
      expect(container.read(interfaceSettingsProvider).loaded, isTrue);

      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getBool('ui.thinking_collapsed_by_default'), isTrue);

      await container.read(interfaceSettingsProvider.notifier).setThinkingCollapsedByDefault(false);
      expect(container.read(interfaceSettingsProvider).thinkingCollapsedByDefault, isFalse);
      expect(prefs.getBool('ui.thinking_collapsed_by_default'), isFalse);
    });
  });

  group('resetDefaults', () {
    test('restores all defaults and clears persisted ui keys', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final container = ProviderContainer();
      addTearDown(container.dispose);
      final notifier = container.read(interfaceSettingsProvider.notifier);

      await notifier.update(
        thinkingCollapsedByDefault: true,
        toolCardsExpandedByDefault: true,
        autoCollapseThoughtBatch: 5,
        showThinkingTiming: false,
        showThinkingRate: false,
        collapseProcessOnTurnComplete: true,
        showTurnSummary: false,
        showCollapsedPreview: false,
        messageTextScale: MessageTextScale.small,
        messageDensity: MessageDensity.compact,
        showMessageMeta: false,
        codeBlockWrap: true,
        showCodeLineNumbers: true,
        showReplyFooter: true,
        autoStartLocalRuntime: true,
      );

      await notifier.resetDefaults();

      final reset = container.read(interfaceSettingsProvider);
      expect(reset.loaded, isTrue);
      expect(reset.thinkingCollapsedByDefault, isFalse);
      expect(reset.toolCardsExpandedByDefault, isFalse);
      expect(reset.autoCollapseThoughtBatch, 3);
      expect(reset.showThinkingTiming, isTrue);
      expect(reset.showThinkingRate, isTrue);
      expect(reset.collapseProcessOnTurnComplete, isFalse);
      expect(reset.showTurnSummary, isTrue);
      expect(reset.showCollapsedPreview, isTrue);
      expect(reset.messageTextScale, MessageTextScale.standard);
      expect(reset.messageDensity, MessageDensity.comfortable);
      expect(reset.showMessageMeta, isTrue);
      expect(reset.codeBlockWrap, isFalse);
      expect(reset.showCodeLineNumbers, isFalse);
      expect(reset.showReplyFooter, isFalse);
      expect(reset.autoStartLocalRuntime, isFalse);

      final prefs = await SharedPreferences.getInstance();
      for (final key in <String>[
        'ui.thinking_collapsed_by_default',
        'ui.tool_cards_expanded_by_default',
        'ui.auto_collapse_thought_batch',
        'ui.show_thinking_timing',
        'ui.show_thinking_rate',
        'ui.collapse_process_on_turn_complete',
        'ui.show_turn_summary',
        'ui.show_collapsed_preview',
        'ui.message_text_scale',
        'ui.message_density',
        'ui.show_message_meta',
        'ui.code_block_wrap',
        'ui.show_code_line_numbers',
        'ui.show_reply_footer',
        'ui.auto_start_local_runtime',
      ]) {
        expect(prefs.get(key), isNull, reason: '$key should be cleared on reset');
      }

      final fresh = ProviderContainer();
      addTearDown(fresh.dispose);
      final reloaded = await _waitLoaded(fresh);
      expect(reloaded.thinkingCollapsedByDefault, isFalse);
      expect(reloaded.autoCollapseThoughtBatch, 3);
      expect(reloaded.messageTextScale, MessageTextScale.standard);
      expect(reloaded.messageDensity, MessageDensity.comfortable);
      expect(reloaded.autoStartLocalRuntime, isFalse);
    });

    test('updates after reset persist again correctly', () async {
      SharedPreferences.setMockInitialValues(<String, Object>{
        'ui.code_block_wrap': true,
        'ui.message_text_scale': 'large',
      });
      final container = ProviderContainer();
      addTearDown(container.dispose);
      final notifier = container.read(interfaceSettingsProvider.notifier);

      await notifier.resetDefaults();
      await notifier.update(showReplyFooter: true);

      final settings = container.read(interfaceSettingsProvider);
      expect(settings.codeBlockWrap, isFalse);
      expect(settings.showReplyFooter, isTrue);

      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getBool('ui.show_reply_footer'), isTrue);
      expect(prefs.getBool('ui.code_block_wrap'), isFalse);
    });
  });
}
