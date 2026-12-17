import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// 「智能画布」开关：开启时在用户消息末尾附加隐藏的 hermes-canvas 协议提示，
/// 让模型在适合可视化讲解时输出可交互 HTML/SVG 图解。
class SmartCanvasController extends Notifier<bool> {
  static const _key = 'smart_canvas.enabled';

  late Future<void> _loaded;

  @override
  bool build() {
    _loaded = _load();
    return true;
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      state = prefs.getBool(_key) ?? true;
    } catch (_) {
      // Keep the default (enabled) when preferences are unavailable.
    }
  }

  Future<void> setEnabled(bool enabled) async {
    await _loaded;
    state = enabled;
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setBool(_key, enabled);
    } catch (_) {
      // Kept for this run only.
    }
  }
}

final smartCanvasProvider = NotifierProvider<SmartCanvasController, bool>(SmartCanvasController.new);
