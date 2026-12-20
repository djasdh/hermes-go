import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_math_fork/flutter_math.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_code_block.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown.dart';
import 'package:hermes_go/ui/hermes/hermes_markdown_extensions.dart';
import 'package:hermes_go/ui/hermes/hermes_mermaid.dart';
import 'package:hermes_go/ui/theme/theme.dart';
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
  Widget build(BuildContext context) => const SizedBox.expand(key: ValueKey('fake-mermaid-webview'));
}

Widget _wrap(Widget child, {ThemeData? theme}) => MaterialApp(
  theme: theme ?? buildLightTheme(accent: AppAccent.rhine),
  home: Scaffold(
    body: SingleChildScrollView(padding: const EdgeInsets.all(16), child: child),
  ),
);

void main() {
  setUp(() {
    WebViewPlatform.instance = _FakeWebViewPlatform();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async => null,
    );
  });

  test('normalizes common code language aliases and parses hex colors', () {
    expect(normalizeHermesCodeLanguage('js'), 'javascript');
    expect(normalizeHermesCodeLanguage('py'), 'python');
    expect(normalizeHermesCodeLanguage('mermaid'), 'mermaid');
    expect(parseHermesHexColor('#FF6B35'), const Color(0xFFFF6B35));
    expect(parseHermesHexColor('#f00'), const Color(0xFFFF0000));
    expect(parseHermesHexColor('#FF000080'), const Color(0x80FF0000));
  });

  test('extracts footnote definitions outside fenced code', () {
    const source = '正文[^1]\n\n[^1]: 第一条注释\n\n```md\n[^2]: 代码里的不是注释\n```\n';
    final notes = parseHermesFootnotes(source);
    expect(notes['1'], '第一条注释');
    expect(notes.containsKey('2'), isFalse);
  });

  testWidgets('spoiler masks content and reveals on tap', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMarkdown('前文 ||隐藏的秘密|| 后文')));
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.byType(HermesSpoilerText), findsOneWidget);
    expect(find.textContaining('隐藏的秘密', findRichText: true), findsNothing);

    await tester.tap(find.byType(HermesSpoilerText));
    await tester.pumpAndSettle();
    expect(find.textContaining('隐藏的秘密', findRichText: true), findsOneWidget);

    await tester.tap(find.byType(HermesSpoilerText));
    await tester.pumpAndSettle();
    expect(find.textContaining('隐藏的秘密', findRichText: true), findsNothing);
  });

  testWidgets('renders highlight, superscript, subscript, kbd, color and emoji', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMarkdown('==重点== x^2^ H~2~O <kbd>Ctrl</kbd> `#FF6B35` :sparkles:')));
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.textContaining('重点', findRichText: true), findsOneWidget);
    expect(find.textContaining('Ctrl', findRichText: true), findsOneWidget);
    expect(find.textContaining('#FF6B35', findRichText: true), findsOneWidget);
    expect(find.textContaining('✨', findRichText: true), findsOneWidget);
  });

  testWidgets('renders inline and block LaTeX with all delimiters and ignores currency amounts', (tester) async {
    await tester.pumpWidget(
      _wrap(
        const HermesMarkdown('行内 \$x^2\$ 与 \\(y+1\\) 和价格 \$100 和 \$200。\n\n\$\$\n\\frac{1}{2}\n\$\$\n\n\\[\na+b\n\\]'),
      ),
    );
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.byType(Math), findsNWidgets(4));
    expect(find.textContaining('\$100 和 \$200', findRichText: true), findsOneWidget);

    await tester.pumpWidget(_wrap(const HermesMarkdown('\$\$x+y\$\$\n\n\\[a-b\\]')));
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.byType(Math), findsNWidgets(2));
  });

  testWidgets('code block fullscreen page renders without layout errors', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMarkdown('```dart\nfinal value = 42;\n```')));
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey('hermes-code-fullscreen')));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(find.byType(AppBar), findsOneWidget);
    expect(find.textContaining('final value = 42;', findRichText: true), findsOneWidget);
  });

  testWidgets('renders alerts and expandable details', (tester) async {
    await tester.pumpWidget(
      _wrap(
        const HermesMarkdown('> [!TIP]\n> **提示**：先复制再运行\n\n<details>\n<summary>查看推导</summary>\n\n隐藏推导内容\n\n</details>'),
      ),
    );
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.text('提示'), findsOneWidget);
    expect(find.textContaining('先复制再运行', findRichText: true), findsOneWidget);
    expect(find.textContaining('隐藏推导内容', findRichText: true), findsNothing);

    await tester.tap(find.text('查看推导'));
    await tester.pumpAndSettle();
    expect(find.textContaining('隐藏推导内容', findRichText: true), findsOneWidget);
  });

  testWidgets('footnote reference opens a note sheet', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMarkdown('正文[^1]\n\n[^1]: 注释内容')));
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.byKey(const ValueKey('hermes-footnote-1')), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('hermes-footnote-1')));
    await tester.pumpAndSettle();
    expect(find.text('注释 1'), findsOneWidget);
    expect(find.text('注释内容'), findsWidgets);
  });

  testWidgets('code block highlights, copies, folds and preserves code media text', (tester) async {
    final code = List.generate(
      30,
      (i) => i == 0 ? 'final media = "MEDIA:/root/workspace/a.png";' : 'final value$i = $i;',
    ).join('\n');
    await tester.pumpWidget(_wrap(HermesMarkdown('```dart\n$code\n```', linkLauncher: (_) async => false)));
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.text('dart'), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-code-copy')), findsOneWidget);
    expect(find.byKey(const ValueKey('hermes-code-fold')), findsOneWidget);
    expect(find.text('展开剩余 18 行'), findsOneWidget);
    expect(find.textContaining('final value29', findRichText: true), findsNothing);
    expect(find.textContaining('MEDIA:/root/workspace/a.png', findRichText: true), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('hermes-code-fold')));
    await tester.pumpAndSettle();
    expect(find.textContaining('final value29', findRichText: true), findsOneWidget);
    expect(find.text('收起代码'), findsOneWidget);
  });

  testWidgets('wrap mode keeps line breaks and toggle changes wrapping', (tester) async {
    await tester.pumpWidget(
      _wrap(const HermesMarkdown('```dart\nfinal alpha = 1;\nfinal beta = 2;\n```', wrapCodeBlocks: true)),
    );
    await tester.pump();
    expect(find.textContaining('final alpha = 1;\nfinal beta = 2;', findRichText: true), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('hermes-code-wrap')));
    await tester.pump();
    expect(tester.takeException(), isNull);
  });

  testWidgets('code block shows syntax colors and language header', (tester) async {
    final span = HermesSyntaxHighlighter.highlight(
      code: 'final value = 42;',
      language: 'dart',
      baseStyle: const TextStyle(color: Colors.black),
      theme: codeHighlightTheme(Brightness.light),
    );
    expect(span, isNotNull);
    final colors = <Color?>{};
    void walk(InlineSpan s) {
      if (s is TextSpan) {
        colors.add(s.style?.color);
        for (final c in s.children ?? const <InlineSpan>[]) {
          walk(c);
        }
      }
    }

    walk(span!);
    expect(colors.whereType<Color>().length, greaterThan(1));

    await tester.pumpWidget(_wrap(const HermesMarkdown('```dart\nfinal value = 42;\n```')));
    await tester.pump();
    expect(find.text('dart'), findsOneWidget);
    expect(find.textContaining('final value = 42;', findRichText: true), findsOneWidget);
  });

  testWidgets('Mermaid block loads offline shell, sends source and falls back on error', (tester) async {
    final platform = WebViewPlatform.instance as _FakeWebViewPlatform;
    await tester.pumpWidget(_wrap(const HermesMarkdown('```mermaid\nflowchart LR\n  A --> B\n```')));
    await tester.pumpAndSettle();

    final controller = platform.controller!;
    expect(controller.loadedAsset, 'assets/web/mermaid/mermaid.html');
    expect(controller.channels, contains('HermesMermaidBridge'));
    expect(controller.scripts.single, contains('HermesMermaid'));
    expect(controller.scripts.single, contains('A --')); // JSON 编码的源码
    expect(find.text('Mermaid 图表'), findsOneWidget);

    controller.channels['HermesMermaidBridge']!.onMessageReceived(
      JavaScriptMessage(message: jsonEncode({'type': 'error', 'message': 'Parse error'})),
    );
    await tester.pump();
    expect(find.textContaining('Mermaid 渲染失败', findRichText: true), findsOneWidget);
    expect(find.textContaining('flowchart LR', findRichText: true), findsOneWidget);
  });

  testWidgets('external link opens through launcher and falls back to copy', (tester) async {
    Uri? opened;
    await tester.pumpWidget(
      _wrap(
        HermesMarkdown(
          '[打开示例](https://example.com/docs)',
          linkLauncher: (uri) async {
            opened = uri;
            return true;
          },
        ),
      ),
    );
    await tester.pump();
    await tester.tap(find.text('打开示例', findRichText: true));
    await tester.pump();
    expect(opened, Uri.parse('https://example.com/docs'));

    await tester.pumpWidget(
      _wrap(HermesMarkdown('[复制示例](https://example.com/copy)', linkLauncher: (_) async => false)),
    );
    await tester.pump();
    await tester.tap(find.text('复制示例', findRichText: true));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.textContaining('已复制链接：https://example.com/copy'), findsOneWidget);
  });

  testWidgets('code copy action reports success', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMarkdown('```dart\nfinal value = 42;\n```')));
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey('hermes-code-copy')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text('代码已复制'), findsOneWidget);
  });

  testWidgets('Mermaid source toggle shows the original source', (tester) async {
    await tester.pumpWidget(_wrap(const HermesMermaidBlock(source: 'graph TD\nA --> B')));
    await tester.pumpAndSettle();
    expect(find.textContaining('graph TD', findRichText: true), findsNothing);
    await tester.tap(find.byKey(const ValueKey('hermes-mermaid-source')));
    await tester.pump();
    expect(find.textContaining('graph TD', findRichText: true), findsOneWidget);
  });

  test('offline Mermaid shell keeps CSP restrictive and supports zoom gestures', () {
    final source = File('assets/web/mermaid/mermaid.html').readAsStringSync();
    expect(source, contains("connect-src 'none'"));
    expect(source, contains('pointerdown'));
    expect(source, contains('scale('));
    expect(source, contains('securityLevel'));
    expect(File('assets/web/mermaid/mermaid.min.js').lengthSync(), greaterThan(1000000));
  });
}
