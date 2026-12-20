import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// 消息正文字号档位。
enum MessageTextScale {
  small(0.9, '小'),
  standard(1.0, '标准'),
  large(1.15, '大');

  const MessageTextScale(this.factor, this.label);

  final double factor;
  final String label;

  static MessageTextScale fromName(Object? name) {
    for (final value in values) {
      if (value.name == name) return value;
    }
    return MessageTextScale.standard;
  }
}

/// 消息列表密度。
enum MessageDensity {
  compact('紧凑'),
  comfortable('舒适');

  const MessageDensity(this.label);

  final String label;

  static MessageDensity fromName(Object? name) {
    for (final value in values) {
      if (value.name == name) return value;
    }
    return MessageDensity.comfortable;
  }
}

/// 应用主题模式。
enum InterfaceThemeMode {
  system('跟随手机'),
  light('亮色模式'),
  dark('暗色模式');

  const InterfaceThemeMode(this.label);

  final String label;

  static InterfaceThemeMode fromName(Object? name) {
    for (final value in values) {
      if (value.name == name) return value;
    }
    return InterfaceThemeMode.system;
  }
}

/// 界面设置数据模型。
class InterfaceSettings {
  const InterfaceSettings({
    this.loaded = false,
    this.themeMode = InterfaceThemeMode.system,
    // 思考与过程
    this.thinkingCollapsedByDefault = false,
    this.toolCardsExpandedByDefault = false,
    this.autoCollapseThoughtBatch = 3, // 允许 0(关闭), 3, 5, 10
    this.showThinkingTiming = true,
    this.showThinkingRate = true,
    this.collapseProcessOnTurnComplete = false,
    this.showTurnSummary = true,
    this.showCollapsedPreview = true,
    // 消息排版
    this.messageTextScale = MessageTextScale.standard,
    this.messageDensity = MessageDensity.comfortable,
    this.showMessageMeta = true,
    this.codeBlockWrap = false,
    this.showCodeLineNumbers = false,
    this.showReplyFooter = false,
    // 启动行为
    this.autoStartLocalRuntime = false,
    this.allowLandscape = false,
  });

  /// 自动折叠思考批次允许的取值：0 表示关闭。
  static const List<int> autoCollapseThoughtBatchOptions = <int>[0, 3, 5, 10];
  static const int defaultAutoCollapseThoughtBatch = 3;

  final bool loaded;

  // 主题
  final InterfaceThemeMode themeMode;

  // 思考与过程
  final bool thinkingCollapsedByDefault;
  final bool toolCardsExpandedByDefault;
  final int autoCollapseThoughtBatch;
  final bool showThinkingTiming;
  final bool showThinkingRate;
  final bool collapseProcessOnTurnComplete;
  final bool showTurnSummary;
  final bool showCollapsedPreview;

  // 消息排版
  final MessageTextScale messageTextScale;
  final MessageDensity messageDensity;
  final bool showMessageMeta;
  final bool codeBlockWrap;
  final bool showCodeLineNumbers;
  final bool showReplyFooter;

  // 启动行为
  final bool autoStartLocalRuntime;
  final bool allowLandscape;

  InterfaceSettings copyWith({
    bool? loaded,
    InterfaceThemeMode? themeMode,
    bool? thinkingCollapsedByDefault,
    bool? toolCardsExpandedByDefault,
    int? autoCollapseThoughtBatch,
    bool? showThinkingTiming,
    bool? showThinkingRate,
    bool? collapseProcessOnTurnComplete,
    bool? showTurnSummary,
    bool? showCollapsedPreview,
    MessageTextScale? messageTextScale,
    MessageDensity? messageDensity,
    bool? showMessageMeta,
    bool? codeBlockWrap,
    bool? showCodeLineNumbers,
    bool? showReplyFooter,
    bool? autoStartLocalRuntime,
    bool? allowLandscape,
  }) {
    return InterfaceSettings(
      loaded: loaded ?? this.loaded,
      themeMode: themeMode ?? this.themeMode,
      thinkingCollapsedByDefault: thinkingCollapsedByDefault ?? this.thinkingCollapsedByDefault,
      toolCardsExpandedByDefault: toolCardsExpandedByDefault ?? this.toolCardsExpandedByDefault,
      autoCollapseThoughtBatch: autoCollapseThoughtBatch ?? this.autoCollapseThoughtBatch,
      showThinkingTiming: showThinkingTiming ?? this.showThinkingTiming,
      showThinkingRate: showThinkingRate ?? this.showThinkingRate,
      collapseProcessOnTurnComplete: collapseProcessOnTurnComplete ?? this.collapseProcessOnTurnComplete,
      showTurnSummary: showTurnSummary ?? this.showTurnSummary,
      showCollapsedPreview: showCollapsedPreview ?? this.showCollapsedPreview,
      messageTextScale: messageTextScale ?? this.messageTextScale,
      messageDensity: messageDensity ?? this.messageDensity,
      showMessageMeta: showMessageMeta ?? this.showMessageMeta,
      codeBlockWrap: codeBlockWrap ?? this.codeBlockWrap,
      showCodeLineNumbers: showCodeLineNumbers ?? this.showCodeLineNumbers,
      showReplyFooter: showReplyFooter ?? this.showReplyFooter,
      autoStartLocalRuntime: autoStartLocalRuntime ?? this.autoStartLocalRuntime,
      allowLandscape: allowLandscape ?? this.allowLandscape,
    );
  }
}

class InterfaceSettingsController extends Notifier<InterfaceSettings> {
  static const _themeModeKey = 'ui.theme_mode';
  static const _thinkingCollapsedKey = 'ui.thinking_collapsed_by_default';
  static const _toolCardsExpandedKey = 'ui.tool_cards_expanded_by_default';
  static const _autoCollapseThoughtBatchKey = 'ui.auto_collapse_thought_batch';
  static const _showThinkingTimingKey = 'ui.show_thinking_timing';
  static const _showThinkingRateKey = 'ui.show_thinking_rate';
  static const _collapseProcessOnTurnCompleteKey = 'ui.collapse_process_on_turn_complete';
  static const _showTurnSummaryKey = 'ui.show_turn_summary';
  static const _showCollapsedPreviewKey = 'ui.show_collapsed_preview';
  static const _messageTextScaleKey = 'ui.message_text_scale';
  static const _messageDensityKey = 'ui.message_density';
  static const _showMessageMetaKey = 'ui.show_message_meta';
  static const _codeBlockWrapKey = 'ui.code_block_wrap';
  static const _showCodeLineNumbersKey = 'ui.show_code_line_numbers';
  static const _showReplyFooterKey = 'ui.show_reply_footer';
  static const _autoStartLocalRuntimeKey = 'ui.auto_start_local_runtime';
  static const _allowLandscapeKey = 'ui.allow_landscape';

  static const List<String> _persistedKeys = <String>[
    _themeModeKey,
    _thinkingCollapsedKey,
    _toolCardsExpandedKey,
    _autoCollapseThoughtBatchKey,
    _showThinkingTimingKey,
    _showThinkingRateKey,
    _collapseProcessOnTurnCompleteKey,
    _showTurnSummaryKey,
    _showCollapsedPreviewKey,
    _messageTextScaleKey,
    _messageDensityKey,
    _showMessageMetaKey,
    _codeBlockWrapKey,
    _showCodeLineNumbersKey,
    _showReplyFooterKey,
    _autoStartLocalRuntimeKey,
    _allowLandscapeKey,
  ];

  late Future<void> _loaded;

  @override
  InterfaceSettings build() {
    _loaded = _load();
    return const InterfaceSettings();
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final storedBatch = prefs.get(_autoCollapseThoughtBatchKey);
      state = InterfaceSettings(
        loaded: true,
        themeMode: InterfaceThemeMode.fromName(prefs.get(_themeModeKey)),
        thinkingCollapsedByDefault: _readBool(prefs, _thinkingCollapsedKey, false),
        toolCardsExpandedByDefault: _readBool(prefs, _toolCardsExpandedKey, false),
        autoCollapseThoughtBatch:
            storedBatch is int && InterfaceSettings.autoCollapseThoughtBatchOptions.contains(storedBatch)
            ? storedBatch
            : InterfaceSettings.defaultAutoCollapseThoughtBatch,
        showThinkingTiming: _readBool(prefs, _showThinkingTimingKey, true),
        showThinkingRate: _readBool(prefs, _showThinkingRateKey, true),
        collapseProcessOnTurnComplete: _readBool(prefs, _collapseProcessOnTurnCompleteKey, false),
        showTurnSummary: _readBool(prefs, _showTurnSummaryKey, true),
        showCollapsedPreview: _readBool(prefs, _showCollapsedPreviewKey, true),
        messageTextScale: MessageTextScale.fromName(prefs.get(_messageTextScaleKey)),
        messageDensity: MessageDensity.fromName(prefs.get(_messageDensityKey)),
        showMessageMeta: _readBool(prefs, _showMessageMetaKey, true),
        codeBlockWrap: _readBool(prefs, _codeBlockWrapKey, false),
        showCodeLineNumbers: _readBool(prefs, _showCodeLineNumbersKey, false),
        showReplyFooter: _readBool(prefs, _showReplyFooterKey, false),
        autoStartLocalRuntime: _readBool(prefs, _autoStartLocalRuntimeKey, false),
        allowLandscape: _readBool(prefs, _allowLandscapeKey, false),
      );
    } catch (_) {
      state = state.copyWith(loaded: true);
    }
  }

  static bool _readBool(SharedPreferences prefs, String key, bool fallback) {
    final value = prefs.get(key);
    return value is bool ? value : fallback;
  }

  Future<void> update({
    InterfaceThemeMode? themeMode,
    bool? thinkingCollapsedByDefault,
    bool? toolCardsExpandedByDefault,
    int? autoCollapseThoughtBatch,
    bool? showThinkingTiming,
    bool? showThinkingRate,
    bool? collapseProcessOnTurnComplete,
    bool? showTurnSummary,
    bool? showCollapsedPreview,
    MessageTextScale? messageTextScale,
    MessageDensity? messageDensity,
    bool? showMessageMeta,
    bool? codeBlockWrap,
    bool? showCodeLineNumbers,
    bool? showReplyFooter,
    bool? autoStartLocalRuntime,
    bool? allowLandscape,
  }) async {
    await _loaded;
    var nextBatch = autoCollapseThoughtBatch ?? state.autoCollapseThoughtBatch;
    if (!InterfaceSettings.autoCollapseThoughtBatchOptions.contains(nextBatch)) {
      nextBatch = InterfaceSettings.defaultAutoCollapseThoughtBatch;
    }
    final next = state.copyWith(
      loaded: true,
      themeMode: themeMode,
      thinkingCollapsedByDefault: thinkingCollapsedByDefault,
      toolCardsExpandedByDefault: toolCardsExpandedByDefault,
      autoCollapseThoughtBatch: nextBatch,
      showThinkingTiming: showThinkingTiming,
      showThinkingRate: showThinkingRate,
      collapseProcessOnTurnComplete: collapseProcessOnTurnComplete,
      showTurnSummary: showTurnSummary,
      showCollapsedPreview: showCollapsedPreview,
      messageTextScale: messageTextScale,
      messageDensity: messageDensity,
      showMessageMeta: showMessageMeta,
      codeBlockWrap: codeBlockWrap,
      showCodeLineNumbers: showCodeLineNumbers,
      showReplyFooter: showReplyFooter,
      autoStartLocalRuntime: autoStartLocalRuntime,
      allowLandscape: allowLandscape,
    );
    state = next;
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(_themeModeKey, next.themeMode.name);
      await prefs.setBool(_thinkingCollapsedKey, next.thinkingCollapsedByDefault);
      await prefs.setBool(_toolCardsExpandedKey, next.toolCardsExpandedByDefault);
      await prefs.setInt(_autoCollapseThoughtBatchKey, next.autoCollapseThoughtBatch);
      await prefs.setBool(_showThinkingTimingKey, next.showThinkingTiming);
      await prefs.setBool(_showThinkingRateKey, next.showThinkingRate);
      await prefs.setBool(_collapseProcessOnTurnCompleteKey, next.collapseProcessOnTurnComplete);
      await prefs.setBool(_showTurnSummaryKey, next.showTurnSummary);
      await prefs.setBool(_showCollapsedPreviewKey, next.showCollapsedPreview);
      await prefs.setString(_messageTextScaleKey, next.messageTextScale.name);
      await prefs.setString(_messageDensityKey, next.messageDensity.name);
      await prefs.setBool(_showMessageMetaKey, next.showMessageMeta);
      await prefs.setBool(_codeBlockWrapKey, next.codeBlockWrap);
      await prefs.setBool(_showCodeLineNumbersKey, next.showCodeLineNumbers);
      await prefs.setBool(_showReplyFooterKey, next.showReplyFooter);
      await prefs.setBool(_autoStartLocalRuntimeKey, next.autoStartLocalRuntime);
      await prefs.setBool(_allowLandscapeKey, next.allowLandscape);
    } catch (_) {
      // Kept for this run only.
    }
  }

  /// 兼容旧调用方：仅切换“思考框默认隐藏”。
  Future<void> setThinkingCollapsedByDefault(bool value) => update(thinkingCollapsedByDefault: value);

  /// 恢复全部界面设置为默认值，并清除已持久化的 `ui.*` 键。
  Future<void> resetDefaults() async {
    await _loaded;
    state = const InterfaceSettings(loaded: true);
    try {
      final prefs = await SharedPreferences.getInstance();
      for (final key in _persistedKeys) {
        await prefs.remove(key);
      }
    } catch (_) {
      // Kept for this run only.
    }
  }
}

final interfaceSettingsProvider = NotifierProvider<InterfaceSettingsController, InterfaceSettings>(
  InterfaceSettingsController.new,
);
