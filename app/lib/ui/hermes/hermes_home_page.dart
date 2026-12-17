import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../runtime/live_media_host.dart';
import '../assistant/hermes_assistant_page.dart';
import '../assistant/live_binding.dart';
import 'hermes_chat_page.dart';

/// hermes-go 的主界面：唯一的 Hermes 会话首页。
///
/// 空态是带浅蓝凝胶宠物的欢迎屏，底部胶囊输入条直接对话；发送后在同一页进入
/// 消息流。历史、设置、模型、运行时与手机操控都收在顶栏「⋯」菜单里，不再有
/// 单独的宠物页或底部标签栏。
class HermesHomePage extends StatefulWidget {
  const HermesHomePage({super.key, this.controller, this.liveClient, this.mediaHostFactory});

  final HermesChatController? controller;
  final HermesRuntimeClient? liveClient;
  final LiveMediaHost Function()? mediaHostFactory;

  @override
  State<HermesHomePage> createState() => _HermesHomePageState();
}

class _HermesHomePageState extends State<HermesHomePage> {
  static const _assistant = MethodChannel('hermes/assistant');
  late final _controller = widget.controller ?? HermesChatController();
  late final _live = LiveBinding(_controller, client: widget.liveClient, mediaHostFactory: widget.mediaHostFactory);
  bool _showing = false;

  @override
  void initState() {
    super.initState();
    _assistant.setMethodCallHandler((call) async {
      if (call.method != 'show') throw MissingPluginException();
      unawaited(_consumeLaunch());
      return true;
    });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(_consumeLaunch());
    });
  }

  Future<void> _consumeLaunch() async {
    try {
      final requested = await _assistant.invokeMethod<bool>('takeLaunch');
      if (!mounted || requested != true || _showing) return;
      _showing = true;
      final navigator = Navigator.of(context, rootNavigator: true);
      try {
        await navigator.push<void>(
          MaterialPageRoute(
            fullscreenDialog: true,
            builder: (_) => HermesAssistantPage(live: _live, onExit: navigator.pop),
          ),
        );
      } finally {
        _showing = false;
        await _assistant.invokeMethod<void>('finish');
      }
    } on MissingPluginException {
      // 非 Android 环境没有系统助理入口。
    } on PlatformException catch (error) {
      debugPrint('系统助理入口异常：${error.code}');
    }
  }

  @override
  void dispose() {
    _assistant.setMethodCallHandler(null);
    _live.dispose();
    if (widget.controller == null) _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => HermesChatPage(live: _live);
}
