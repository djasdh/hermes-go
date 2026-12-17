import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// 界面设置（可继续扩展更多开关）。
class InterfaceSettings {
  const InterfaceSettings({this.thinkingCollapsedByDefault = false, this.loaded = false});

  /// 对话里的 Thought/思考面板默认折叠隐藏。
  final bool thinkingCollapsedByDefault;

  final bool loaded;

  InterfaceSettings copyWith({bool? thinkingCollapsedByDefault, bool? loaded}) => InterfaceSettings(
    thinkingCollapsedByDefault: thinkingCollapsedByDefault ?? this.thinkingCollapsedByDefault,
    loaded: loaded ?? this.loaded,
  );
}

class InterfaceSettingsController extends Notifier<InterfaceSettings> {
  static const _thinkingCollapsedKey = 'ui.thinking_collapsed_by_default';

  late Future<void> _loaded;

  @override
  InterfaceSettings build() {
    _loaded = _load();
    return const InterfaceSettings();
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      state = state.copyWith(
        thinkingCollapsedByDefault: prefs.getBool(_thinkingCollapsedKey) ?? false,
        loaded: true,
      );
    } catch (_) {
      state = state.copyWith(loaded: true);
    }
  }

  Future<void> setThinkingCollapsedByDefault(bool value) async {
    await _loaded;
    state = state.copyWith(thinkingCollapsedByDefault: value, loaded: true);
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setBool(_thinkingCollapsedKey, value);
    } catch (_) {
      // Kept for this run only.
    }
  }
}

final interfaceSettingsProvider = NotifierProvider<InterfaceSettingsController, InterfaceSettings>(
  InterfaceSettingsController.new,
);
