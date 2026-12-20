import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:webview_flutter/webview_flutter.dart';

import 'hermes_code_block.dart';

/// 离线 Mermaid 图表卡片：复用 WebView 沙箱、主题同步、全屏与源码降级。
class HermesMermaidBlock extends StatefulWidget {
  const HermesMermaidBlock({
    super.key,
    required this.source,
    this.fullscreen = false,
    this.wrapCodeBlocks = false,
    this.showCodeLineNumbers = false,
  });

  final String source;
  final bool fullscreen;
  final bool wrapCodeBlocks;
  final bool showCodeLineNumbers;

  @override
  State<HermesMermaidBlock> createState() => _HermesMermaidBlockState();
}

class _HermesMermaidBlockState extends State<HermesMermaidBlock> {
  WebViewController? _controller;
  bool _ready = false;
  bool _loaded = false;
  bool _failed = false;
  bool _showSource = false;
  String? _error;
  double _height = 220;
  String? _themeKey;

  @override
  void initState() {
    super.initState();
    unawaited(_init());
  }

  @override
  void didUpdateWidget(HermesMermaidBlock oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.source != widget.source && _ready) unawaited(_pushPayload());
  }

  Future<void> _init() async {
    final controller = WebViewController()
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(Colors.transparent)
      ..addJavaScriptChannel('HermesMermaidBridge', onMessageReceived: _onMessage)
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
      await controller.loadFlutterAsset('assets/web/mermaid/mermaid.html');
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    }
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
      final type = decoded['type'];
      if (type == 'height') {
        final value = decoded['value'];
        if (value is num && mounted) {
          final next = value.toDouble().clamp(80.0, 8000.0);
          if ((next - _height).abs() >= 1) setState(() => _height = next);
        }
      } else if (type == 'error') {
        if (mounted) {
          setState(() {
            _error = decoded['message']?.toString() ?? '图表渲染失败';
            _loaded = true;
          });
        }
      } else if (type == 'rendered') {
        if (mounted && _error != null) setState(() => _error = null);
      }
    } catch (_) {
      // 忽略格式错误的桥消息。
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
    final payload = jsonEncode({'source': widget.source, 'theme': _themePayload(Theme.of(context))});
    try {
      await controller.runJavaScript('window.HermesMermaid && window.HermesMermaid.render(${jsonEncode(payload)});');
    } catch (_) {
      // 保留上一帧或显示源码。
    }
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

  Future<void> _copySource() async {
    try {
      await Clipboard.setData(ClipboardData(text: widget.source));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.maybeOf(context)
            ?.showSnackBar(const SnackBar(content: Text('复制失败'), behavior: SnackBarBehavior.floating));
      }
      return;
    }
    if (!mounted) return;
    ScaffoldMessenger.maybeOf(context)
        ?.showSnackBar(const SnackBar(content: Text('Mermaid 源码已复制'), behavior: SnackBarBehavior.floating));
  }

  void _openFullscreen() {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        fullscreenDialog: true,
        builder: (_) => _HermesMermaidFullscreenPage(
          source: widget.source,
          wrapCodeBlocks: widget.wrapCodeBlocks,
          showCodeLineNumbers: widget.showCodeLineNumbers,
        ),
      ),
    );
  }

  Widget _sourceView(BuildContext context, {bool expand = false}) {
    return HermesCodeBlock(
      code: widget.source,
      language: 'mermaid',
      wrap: true,
      showLineNumbers: widget.showCodeLineNumbers,
      fullscreen: expand,
    );
  }

  Widget _errorView(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 2, 4, 8),
          child: Row(
            children: [
              Icon(Icons.error_outline_rounded, size: 16, color: scheme.error),
              const SizedBox(width: 6),
              Expanded(
                child: Text(
                  'Mermaid 渲染失败，已回退为源码',
                  style: TextStyle(fontSize: 12.5, color: scheme.error, fontWeight: FontWeight.w600),
                ),
              ),
            ],
          ),
        ),
        if (_error != null && _error!.trim().isNotEmpty)
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
            child: Text(
              _error!,
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
            ),
          ),
        SingleChildScrollView(child: _sourceView(context)),
      ],
    );
  }

  Widget _chartView(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    if (_failed) {
      return Center(
        child: Text('无法显示图表', style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant)),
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
    final body = _showSource
        ? _sourceView(context, expand: widget.fullscreen)
        : (_error != null ? _errorView(context) : _chartView(context));
    if (widget.fullscreen) {
      return Padding(
        padding: const EdgeInsets.only(top: 6),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _header(context, fullscreen: true),
            const SizedBox(height: 8),
            Expanded(child: body),
          ],
        ),
      );
    }
    final height = _height.clamp(140.0, 520.0);
    return Container(
      margin: const EdgeInsets.only(bottom: 4),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerLow.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: scheme.outlineVariant),
      ),
      padding: const EdgeInsets.fromLTRB(10, 6, 10, 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          _header(context, fullscreen: false),
          const SizedBox(height: 6),
          if (_showSource || _error != null)
            body
          else
            ClipRRect(
              borderRadius: BorderRadius.circular(11),
              child: SizedBox(height: height, child: body),
            ),
        ],
      ),
    );
  }

  Widget _header(BuildContext context, {required bool fullscreen}) {
    final scheme = Theme.of(context).colorScheme;
    return Row(
      children: [
        Icon(Icons.account_tree_outlined, size: 16, color: scheme.primary),
        const SizedBox(width: 7),
        Expanded(
          child: Text(
            'Mermaid 图表',
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
          ),
        ),
        _action(
          key: const ValueKey('hermes-mermaid-source'),
          tooltip: _showSource ? '显示图表' : '查看源码',
          icon: _showSource ? Icons.account_tree_outlined : Icons.code_rounded,
          onTap: () => setState(() => _showSource = !_showSource),
        ),
        _action(
          key: const ValueKey('hermes-mermaid-copy'),
          tooltip: '复制 Mermaid 源码',
          icon: Icons.copy_rounded,
          onTap: _copySource,
        ),
        if (!fullscreen)
          _action(
            key: const ValueKey('hermes-mermaid-fullscreen'),
            tooltip: '全屏查看',
            icon: Icons.open_in_full_rounded,
            onTap: _openFullscreen,
          ),
      ],
    );
  }

  Widget _action({required Key key, required String tooltip, required IconData icon, required VoidCallback onTap}) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: InkWell(
        key: key,
        borderRadius: BorderRadius.circular(7),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.all(5),
          child: Icon(icon, size: 16, color: scheme.onSurfaceVariant),
        ),
      ),
    );
  }
}

class _HermesMermaidFullscreenPage extends StatelessWidget {
  const _HermesMermaidFullscreenPage({
    required this.source,
    required this.wrapCodeBlocks,
    required this.showCodeLineNumbers,
  });

  final String source;
  final bool wrapCodeBlocks;
  final bool showCodeLineNumbers;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      backgroundColor: scheme.surface,
      appBar: AppBar(
        backgroundColor: scheme.surface,
        foregroundColor: scheme.onSurface,
        title: const Text('Mermaid 图表'),
      ),
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 4, 12, 12),
          child: HermesMermaidBlock(
            source: source,
            fullscreen: true,
            wrapCodeBlocks: wrapCodeBlocks,
            showCodeLineNumbers: showCodeLineNumbers,
          ),
        ),
      ),
    );
  }
}
