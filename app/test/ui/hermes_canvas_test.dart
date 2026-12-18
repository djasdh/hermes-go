import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_canvas.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:webview_flutter/webview_flutter.dart';
import 'package:webview_flutter_platform_interface/webview_flutter_platform_interface.dart';

class _FakeWebViewPlatform extends WebViewPlatform {
  _FakeWebViewController? controller;

  @override
  PlatformWebViewController createPlatformWebViewController(PlatformWebViewControllerCreationParams params) {
    controller = _FakeWebViewController(params);
    return controller!;
  }

  @override
  PlatformNavigationDelegate createPlatformNavigationDelegate(PlatformNavigationDelegateCreationParams params) {
    return _FakeNavigationDelegate(params);
  }

  @override
  PlatformWebViewWidget createPlatformWebViewWidget(PlatformWebViewWidgetCreationParams params) {
    return _FakeWebViewWidget(params);
  }
}

class _FakeWebViewController extends PlatformWebViewController {
  _FakeWebViewController(super.params) : super.implementation();

  final List<String> scripts = <String>[];
  final Map<String, JavaScriptChannelParams> channels = <String, JavaScriptChannelParams>{};
  _FakeNavigationDelegate? navigationDelegate;
  String? loadedAsset;

  @override
  Future<void> setJavaScriptMode(JavaScriptMode javaScriptMode) async {}

  @override
  Future<void> setBackgroundColor(Color color) async {}

  @override
  Future<void> addJavaScriptChannel(JavaScriptChannelParams javaScriptChannelParams) async {
    channels[javaScriptChannelParams.name] = javaScriptChannelParams;
  }

  @override
  Future<void> setPlatformNavigationDelegate(PlatformNavigationDelegate handler) async {
    navigationDelegate = handler as _FakeNavigationDelegate;
  }

  @override
  Future<void> loadFlutterAsset(String key) async {
    loadedAsset = key;
    await Future<void>.delayed(Duration.zero);
    navigationDelegate?.onPageFinished?.call('file:///android_asset/flutter_assets/$key');
  }

  @override
  Future<void> runJavaScript(String javaScript) async {
    scripts.add(javaScript);
  }

  @override
  Future<void> reload() async {
    await Future<void>.delayed(Duration.zero);
    navigationDelegate?.onPageFinished?.call('file:///android_asset/flutter_assets/$loadedAsset');
  }
}

class _FakeNavigationDelegate extends PlatformNavigationDelegate {
  _FakeNavigationDelegate(super.params) : super.implementation();

  NavigationRequestCallback? onNavigationRequest;
  PageEventCallback? onPageFinished;

  @override
  Future<void> setOnNavigationRequest(NavigationRequestCallback onNavigationRequest) async {
    this.onNavigationRequest = onNavigationRequest;
  }

  @override
  Future<void> setOnPageFinished(PageEventCallback onPageFinished) async {
    this.onPageFinished = onPageFinished;
  }
}

class _FakeWebViewWidget extends PlatformWebViewWidget {
  _FakeWebViewWidget(super.params) : super.implementation();

  @override
  Widget build(BuildContext context) => const SizedBox.expand(key: ValueKey('fake-webview'));
}

void main() {
  late _FakeWebViewPlatform platform;

  setUp(() {
    platform = _FakeWebViewPlatform();
    WebViewPlatform.instance = platform;
  });

  testWidgets('canvas renders current HTML and refresh re-renders it instead of only remeasuring', (tester) async {
    const html = '<div id="diagram">拖动我</div>';
    await tester.pumpWidget(
      MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: const Scaffold(
          body: SingleChildScrollView(
            child: HermesCanvasBlock(html: html, title: '驱动测试'),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();

    final controller = platform.controller!;
    expect(controller.loadedAsset, 'assets/web/motion_canvas/canvas.html');
    expect(controller.channels, contains('HermesCanvasBridge'));
    expect(controller.scripts, hasLength(1));
    expect(controller.scripts.single, contains('HermesMotionCanvas'));
    expect(controller.scripts.single, contains('render('));
    expect(controller.scripts.single, contains('拖动我'));

    expect(find.byKey(const ValueKey('hermes-canvas-refresh')), findsOneWidget);
    expect(find.byTooltip('刷新图解'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('hermes-canvas-refresh')));
    await tester.pumpAndSettle();

    expect(controller.scripts, hasLength(2));
    expect(controller.scripts.last, contains('render('));
    expect(controller.scripts.last, contains('拖动我'));
    expect(controller.scripts.last, isNot(contains('remeasure')));
  });

  testWidgets('canvas WebView claims touch drags from the surrounding message scroll view', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: const Scaffold(
          body: SingleChildScrollView(child: HermesCanvasBlock(html: '<div>gesture</div>')),
        ),
      ),
    );
    await tester.pumpAndSettle();

    final webView = tester.widget<WebViewWidget>(find.byType(WebViewWidget));
    expect(webView.gestureRecognizers, isNotEmpty);
    final recognizer = webView.gestureRecognizers.first.constructor();
    expect(recognizer, isA<EagerGestureRecognizer>());
    recognizer.dispose();
  });

  test('sandbox canvas shell supports drag panning and resets state on render', () {
    final source = File('assets/web/motion_canvas/canvas.html').readAsStringSync();
    expect(source, contains('pointerdown'));
    expect(source, contains('pointermove'));
    expect(source, contains('translate3d('));
    expect(source, contains('scrollBy'));
    expect(source, contains('hermes-panning'));
    expect(source, contains('lastReportedHeight = -1'));
    expect(source, contains('window.scrollTo(0, 0)'));
  });
}
