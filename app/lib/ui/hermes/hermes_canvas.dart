import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:webview_flutter/webview_flutter.dart';

import '../theme/theme.dart';

/// 沙箱化的自由画布：把模型生成的 HTML / SVG / 动画装进一个受 CSP 限制的
/// 本地 WebView 卡片里，自动测量高度，并与当前主题同步 CSS 变量。
///
/// - 内联模式：玻璃卡片 + 自适应高度（120–520）+ 「全屏」按钮；
/// - 全屏模式：占据整页并可滚动查看。
class HermesCanvasBlock extends StatefulWidget {
  const HermesCanvasBlock({super.key, required this.html, this.title = '交互图解', this.fullscreen = false});

  final String html;
  final String title;
  final bool fullscreen;

  @override
  State<HermesCanvasBlock> createState() => _HermesCanvasBlockState();
}

class _HermesCanvasBlockState extends State<HermesCanvasBlock> {
  WebViewController? _controller;
  bool _ready = false;
  bool _loaded = false;
  bool _failed = false;
  double _height = 180;
  String? _themeKey;

  @override
  void initState() {
    super.initState();
    unawaited(_init());
  }

  @override
  void didUpdateWidget(HermesCanvasBlock oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.html != widget.html && _ready) unawaited(_pushPayload());
  }

  Future<void> _init() async {
    final controller = WebViewController()
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(Colors.transparent)
      ..addJavaScriptChannel('HermesCanvasBridge', onMessageReceived: _onMessage)
      ..setNavigationDelegate(
        NavigationDelegate(
          onPageFinished: (_) => unawaited(_markLoaded()),
          onNavigationRequest: (request) {
            final url = request.url;
            final allowed =
                url.startsWith('about:') ||
                url.startsWith('data:') ||
                url.startsWith('file:///android_asset/') ||
                url.startsWith('https://appassets.androidplatform.net/');
            return allowed ? NavigationDecision.navigate : NavigationDecision.prevent;
          },
        ),
      );
    _controller = controller;
    try {
      await controller.loadFlutterAsset('assets/web/motion_canvas/canvas.html');
    } catch (_) {
      if (mounted) setState(() => _failed = true);
      return;
    }
    // The asset load future can complete before the document script runs;
    // NavigationDelegate.onPageFinished is what actually marks the shell ready.
  }

  Future<void> _markLoaded() async {
    if (!mounted || _failed) return;
    _ready = true;
    if (!_loaded) setState(() => _loaded = true);
    await _pushPayload();
  }

  void _onMessage(JavaScriptMessage message) {
    try {
      final decoded = jsonDecode(message.message);
      if (decoded is! Map) return;
      if (decoded['type'] != 'height') return;
      final value = decoded['value'];
      if (value is num && mounted) {
        final next = value.toDouble().clamp(48.0, 8000.0);
        if ((next - _height).abs() >= 1) setState(() => _height = next);
      }
    } catch (_) {
      // Ignore malformed bridge messages.
    }
  }

  static String _hex(Color color) => '#${(color.toARGB32() & 0xFFFFFF).toRadixString(16).padLeft(6, '0')}';

  static Map<String, Object> _themePayload(ThemeData theme) {
    final scheme = theme.colorScheme;
    return {
      'dark': theme.brightness == Brightness.dark,
      'bg': _hex(scheme.surfaceContainerLow),
      'fg': _hex(scheme.onSurface),
      'primary': _hex(scheme.primary),
      'primaryContainer': _hex(scheme.primaryContainer),
      'onPrimaryContainer': _hex(scheme.onPrimaryContainer),
      'surface': _hex(scheme.surface),
      'surfaceHigh': _hex(scheme.surfaceContainerHighest),
      'muted': _hex(scheme.onSurfaceVariant),
      'border': _hex(scheme.outlineVariant),
    };
  }

  Future<void> _pushPayload() async {
    final controller = _controller;
    if (controller == null || !_ready || !mounted) return;
    final payload = jsonEncode({'html': widget.html, 'theme': _themePayload(Theme.of(context))});
    try {
      await controller.runJavaScript(
        'window.HermesMotionCanvas && window.HermesMotionCanvas.render(${jsonEncode(payload)});',
      );
    } catch (_) {
      // The card keeps the last rendered frame if the bridge call fails.
    }
  }

  Future<void> _refresh() async {
    final controller = _controller;
    if (controller == null) {
      unawaited(_init());
      return;
    }
    if (!mounted) return;
    if (_failed || !_ready) {
      setState(() {
        _failed = false;
        _loaded = false;
      });
      _ready = false;
      try {
        await controller.loadFlutterAsset('assets/web/motion_canvas/canvas.html');
      } catch (_) {
        if (mounted) setState(() => _failed = true);
      }
      return;
    }
    // Re-render the current diagram from its source HTML: this reloads the
    // sandbox iframe, resets its interaction state, and re-measures height.
    await _pushPayload();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final key = jsonEncode(_themePayload(Theme.of(context)));
    if (_themeKey != key) {
      _themeKey = key;
      if (_ready) unawaited(_pushPayload());
    }
  }

  void _openFullscreen() {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => HermesCanvasFullscreenPage(html: widget.html, title: widget.title),
      ),
    );
  }

  Widget _body(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    if (_failed) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(20),
          child: Text('无法显示交互图解', style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant)),
        ),
      );
    }
    final controller = _controller;
    if (controller == null) {
      return Center(
        child: SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2, color: scheme.primary)),
      );
    }
    return Stack(
      fit: StackFit.expand,
      children: [
        WebViewWidget(
          controller: controller,
          // 让 WebView 优先接管画布内的触摸拖动，避免外层消息列表滚动抢走手势。
          gestureRecognizers: <Factory<OneSequenceGestureRecognizer>>{
            Factory<OneSequenceGestureRecognizer>(EagerGestureRecognizer.new),
          },
        ),
        if (!_loaded)
          IgnorePointer(
            child: Center(
              child: SizedBox(
                width: 18,
                height: 18,
                child: CircularProgressIndicator(strokeWidth: 2, color: scheme.primary),
              ),
            ),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    if (widget.fullscreen) {
      return ClipRRect(
        borderRadius: BorderRadius.circular(18),
        child: SizedBox.expand(child: _body(context)),
      );
    }
    final height = _height.clamp(120.0, 520.0);
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(20),
      padding: const EdgeInsets.fromLTRB(14, 8, 14, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Icon(Icons.widgets_outlined, size: 16, color: scheme.primary),
              const SizedBox(width: 7),
              Expanded(
                child: Text(
                  widget.title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
                ),
              ),
              InkWell(
                key: const ValueKey('hermes-canvas-refresh'),
                borderRadius: BorderRadius.circular(8),
                onTap: _refresh,
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 5),
                  child: Tooltip(
                    message: '刷新图解',
                    child: Icon(Icons.refresh_rounded, size: 16, color: scheme.primary),
                  ),
                ),
              ),
              const SizedBox(width: 2),
              InkWell(
                borderRadius: BorderRadius.circular(8),
                onTap: _openFullscreen,
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 5),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.open_in_full_rounded, size: 14, color: scheme.primary),
                      const SizedBox(width: 4),
                      Text(
                        '全屏',
                        style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: scheme.primary),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          ClipRRect(
            borderRadius: BorderRadius.circular(14),
            child: SizedBox(height: height, child: _body(context)),
          ),
        ],
      ),
    );
  }
}

/// 全屏查看交互画布。
class HermesCanvasFullscreenPage extends StatelessWidget {
  const HermesCanvasFullscreenPage({super.key, required this.html, this.title = '交互图解'});

  final String html;
  final String title;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        backgroundColor: Colors.transparent,
        body: AppBackdrop(
          child: SafeArea(
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(14, 8, 14, 8),
                  child: Row(
                    children: [
                      GlassSurface(
                        tier: GlassTier.pill,
                        circle: true,
                        onTap: () => Navigator.of(context).maybePop(),
                        child: SizedBox(
                          width: 44,
                          height: 44,
                          child: Icon(Icons.arrow_back_rounded, size: 21, color: scheme.onSurfaceVariant),
                        ),
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Text(
                          title,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppType.wordmark(size: 21, color: scheme.onSurface).copyWith(height: 1.15),
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(14, 0, 14, 12),
                    child: HermesCanvasBlock(html: html, title: title, fullscreen: true),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
