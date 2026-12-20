import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'package:markdown/markdown.dart' as md;
import 'package:url_launcher/url_launcher.dart';
import 'package:video_player/video_player.dart';

import 'hermes_code_block.dart';
import 'hermes_markdown_extensions.dart';
import 'hermes_mermaid.dart';

class _HermesPreBuilder extends MarkdownElementBuilder {
  _HermesPreBuilder({required this.wrapCodeBlocks, required this.showCodeLineNumbers, required this.selectable});

  final bool wrapCodeBlocks;
  final bool showCodeLineNumbers;
  final bool selectable;

  @override
  bool isBlockElement() => true;

  @override
  Widget? visitElementAfterWithContext(
    BuildContext context,
    md.Element element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    String? language;
    for (final child in element.children ?? const <md.Node>[]) {
      if (child is md.Element && child.tag == 'code') {
        final cls = child.attributes['class'];
        if (cls != null && cls.startsWith('language-')) language = cls.substring('language-'.length);
        break;
      }
    }
    var code = element.textContent.replaceAll('\r\n', '\n');
    if (code.endsWith('\n')) code = code.substring(0, code.length - 1);
    if (normalizeHermesCodeLanguage(language) == 'mermaid') {
      return HermesMermaidBlock(source: code, wrapCodeBlocks: wrapCodeBlocks, showCodeLineNumbers: showCodeLineNumbers);
    }
    return HermesCodeBlock(
      code: code,
      language: language,
      wrap: wrapCodeBlocks,
      showLineNumbers: showCodeLineNumbers,
      selectable: selectable,
    );
  }
}

/// Markdown 渲染器（基于 flutter_markdown_plus，原 flutter_markdown 的延续）。
///
/// 支持标题、段落、粗体 / 斜体 / 删除线、无序 / 有序 / 任务列表、引用、链接、
/// 表格、分隔线、行内代码、语法高亮代码块、数学公式、Mermaid、防剧透、
/// 荧光笔、提示卡片、折叠内容、上下标、键帽、颜色预览与脚注。
/// 样式跟随当前莱茵主题，可选中复制；既用于助手消息，也可作为 Markdown 文档视图。
class HermesMarkdown extends StatelessWidget {
  const HermesMarkdown(
    this.text, {
    super.key,
    this.style,
    this.selectable = true,
    this.wrapCodeBlocks = false,
    this.showCodeLineNumbers = false,
    this.linkLauncher,
  });

  final String text;
  final TextStyle? style;
  final bool selectable;

  /// 围栏代码块是否自动换行（关闭时横向滚动，不撑破页面）。
  final bool wrapCodeBlocks;

  /// 围栏代码块左侧是否显示行号列（1, 2, 3…）。
  final bool showCodeLineNumbers;

  /// 便于测试或定制链接打开方式；返回是否已成功打开。
  final Future<bool> Function(Uri uri)? linkLauncher;

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final screenWidth = MediaQuery.maybeOf(context)?.size.width ?? 360;
        final available = constraints.hasBoundedWidth && constraints.maxWidth.isFinite
            ? constraints.maxWidth
            : screenWidth;
        final maxWidth = (available - 8).clamp(120.0, double.infinity);
        return _buildMarkdown(context, maxWidth);
      },
    );
  }

  Widget _buildMarkdown(BuildContext context, double maxWidth) {
    final scheme = Theme.of(context).colorScheme;
    final base = (style ?? TextStyle(fontSize: 15.5, height: 1.6, color: scheme.onSurface)).copyWith(
      color: style?.color ?? scheme.onSurface,
    );
    final fs = base.fontSize ?? 15.5;
    final cellBase = base.copyWith(fontSize: fs - 1, height: 1.45);
    final codeBase = TextStyle(fontFamily: 'JetBrainsMono', fontSize: fs - 2, height: 1.5, color: scheme.onSurface);
    final h1 = base.copyWith(fontSize: fs + 8, fontWeight: FontWeight.w700, height: 1.3);
    final h2 = base.copyWith(fontSize: fs + 5, fontWeight: FontWeight.w700, height: 1.3);
    final h3 = base.copyWith(fontSize: fs + 3, fontWeight: FontWeight.w700, height: 1.35);
    final h4 = base.copyWith(fontSize: fs + 1, fontWeight: FontWeight.w700, height: 1.4);
    final h5 = base.copyWith(fontSize: fs, fontWeight: FontWeight.w700, height: 1.4);
    final h6 = base.copyWith(
      fontSize: fs - 1,
      fontWeight: FontWeight.w700,
      height: 1.4,
      color: scheme.onSurfaceVariant,
    );
    final rule = BorderSide(color: scheme.outlineVariant, width: 1);

    final styleSheet = MarkdownStyleSheet(
      p: base,
      pPadding: const EdgeInsets.only(bottom: 4),
      a: base.copyWith(
        color: scheme.primary,
        decoration: TextDecoration.underline,
        decorationColor: scheme.primary.withValues(alpha: 0.5),
      ),
      em: base.copyWith(fontStyle: FontStyle.italic),
      strong: base.copyWith(fontWeight: FontWeight.w700),
      del: base.copyWith(decoration: TextDecoration.lineThrough),
      code: codeBase.copyWith(fontSize: fs - 1.5, backgroundColor: scheme.surfaceContainerHighest),
      h1: h1,
      h2: h2,
      h3: h3,
      h4: h4,
      h5: h5,
      h6: h6,
      h1Padding: const EdgeInsets.only(top: 8, bottom: 4),
      h2Padding: const EdgeInsets.only(top: 8, bottom: 3),
      h3Padding: const EdgeInsets.only(top: 6, bottom: 2),
      h4Padding: const EdgeInsets.only(top: 6, bottom: 2),
      h5Padding: const EdgeInsets.only(top: 4, bottom: 2),
      h6Padding: const EdgeInsets.only(top: 4, bottom: 2),
      blockSpacing: 8,
      listIndent: 22,
      listBullet: base,
      listBulletPadding: const EdgeInsets.only(right: 6),
      blockquote: base.copyWith(color: scheme.onSurfaceVariant),
      blockquotePadding: const EdgeInsets.fromLTRB(12, 8, 10, 8),
      blockquoteDecoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
        borderRadius: BorderRadius.circular(10),
        border: Border(left: BorderSide(color: scheme.primary, width: 3)),
      ),
      codeblockDecoration: null,
      horizontalRuleDecoration: BoxDecoration(border: Border(top: rule)),
      tableHead: cellBase.copyWith(fontWeight: FontWeight.w700, color: scheme.onSurface),
      tableBody: cellBase,
      tableHeadAlign: TextAlign.left,
      tableBorder: TableBorder.all(color: scheme.outlineVariant, width: 0.5),
      tableCellsPadding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
      tableHeadCellsPadding: const EdgeInsets.symmetric(horizontal: 8, vertical: 7),
      tableHeadCellsDecoration: BoxDecoration(color: scheme.surfaceContainerHighest.withValues(alpha: 0.6)),
      tableColumnWidth: const IntrinsicColumnWidth(),
      checkbox: base,
    );

    final footnotes = parseHermesFootnotes(text);
    Widget renderNested(String content) => HermesMarkdown(
      content,
      style: base,
      selectable: false,
      wrapCodeBlocks: wrapCodeBlocks,
      showCodeLineNumbers: showCodeLineNumbers,
      linkLauncher: linkLauncher,
    );

    final builders = <String, MarkdownElementBuilder>{
      'pre': _HermesPreBuilder(
        wrapCodeBlocks: wrapCodeBlocks,
        showCodeLineNumbers: showCodeLineNumbers,
        selectable: selectable,
      ),
      'hermes-math-block': HermesMathBlockBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-math': HermesMathBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-spoiler': HermesSpoilerBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-highlight': HermesHighlightBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-sup': HermesSupBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-sub': HermesSubBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-kbd': HermesKbdBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-color': HermesColorBuilder(baseStyle: base, maxWidth: maxWidth),
      'hermes-footnote': HermesFootnoteBuilder(
        baseStyle: base,
        maxWidth: maxWidth,
        onTap: (id) => showHermesFootnoteSheet(context, id, footnotes),
      ),
      'hermes-alert': HermesAlertBuilder(renderMarkdown: renderNested, baseStyle: base),
      'hermes-details': HermesDetailsBuilder(renderMarkdown: renderNested, baseStyle: base),
    };

    final prepared = _prepareHermesSource(text);
    final body = MarkdownBody(
      data: prepared,
      selectable: false,
      styleSheet: styleSheet,
      extensionSet: md.ExtensionSet.gitHubWeb,
      blockSyntaxes: [HermesAlertBlockSyntax(), HermesDetailsBlockSyntax(), HermesMathBlockSyntax()],
      inlineSyntaxes: [
        HermesMathInlineSyntax(),
        HermesParenMathSyntax(),
        HermesSpoilerSyntax(),
        HermesHighlightSyntax(),
        HermesSuperscriptSyntax(),
        HermesSubscriptSyntax(),
        HermesKbdSyntax(),
        HermesColorSyntax(),
        HermesFootnoteRefSyntax(),
      ],
      builders: builders,
      imageBuilder: (uri, title, alt) => _HermesImage(uri: uri, alt: alt),
      onTapLink: (label, href, title) {
        unawaited(_handleHermesLink(context, href, footnotes));
      },
    );
    // 用 SelectionArea 而不是 SelectableText.rich：公式、防剧透等行内
    // WidgetSpan 需要 Text.rich 才能与正文合并排版。
    return selectable ? SelectionArea(child: body) : body;
  }

  Future<void> _handleHermesLink(BuildContext context, String? href, Map<String, String> footnotes) async {
    if (href == null || href.isEmpty) return;
    if (href.startsWith('#fn-')) {
      final id = Uri.decodeComponent(href.substring('#fn-'.length));
      showHermesFootnoteSheet(context, id, footnotes);
      return;
    }
    final uri = Uri.tryParse(href);
    if (uri != null && (uri.scheme == 'http' || uri.scheme == 'https')) {
      var opened = false;
      try {
        opened = await (linkLauncher?.call(uri) ?? launchUrl(uri, mode: LaunchMode.externalApplication));
      } catch (_) {
        opened = false;
      }
      if (opened) return;
    }
    try {
      await Clipboard.setData(ClipboardData(text: href));
    } catch (_) {
      // 剪贴板不可用时仍然给用户明确反馈。
    }
    if (!context.mounted) return;
    ScaffoldMessenger.maybeOf(context)
        ?.showSnackBar(SnackBar(content: Text('已复制链接：$href'), behavior: SnackBarBehavior.floating));
  }
}

String _prepareHermesSource(String source) {
  return _mapOutsideCode(source, (chunk) => _promoteHermesMedia(_promoteBareImageUrls(chunk)));
}

/// 只对代码围栏与行内代码之外的片段应用媒体提升，避免改写代码示例。
String _mapOutsideCode(String source, String Function(String chunk) transform) {
  final out = StringBuffer();
  final lines = source.split('\n');
  var fenceChar = '';
  var fenceLen = 0;
  var inFence = false;
  for (var i = 0; i < lines.length; i++) {
    final line = lines[i];
    final trimmed = line.trimLeft();
    final fenceMatch = RegExp(r'^(`{3,}|~{3,})').firstMatch(trimmed);
    if (inFence) {
      out.write(line);
      if (i < lines.length - 1) out.write('\n');
      if (fenceMatch != null) {
        final marker = fenceMatch.group(1)!;
        final rest = trimmed.substring(marker.length).trim();
        if (marker[0] == fenceChar && marker.length >= fenceLen && rest.isEmpty) inFence = false;
      }
      continue;
    }
    if (fenceMatch != null) {
      inFence = true;
      fenceChar = fenceMatch.group(1)![0];
      fenceLen = fenceMatch.group(1)!.length;
      out.write(line);
      if (i < lines.length - 1) out.write('\n');
      continue;
    }
    out.write(_mapOutsideInlineCode(line, transform));
    if (i < lines.length - 1) out.write('\n');
  }
  return out.toString();
}

String _mapOutsideInlineCode(String line, String Function(String chunk) transform) {
  final out = StringBuffer();
  var cursor = 0;
  while (cursor < line.length) {
    final tick = line.indexOf('`', cursor);
    if (tick < 0) {
      out.write(transform(line.substring(cursor)));
      break;
    }
    var run = 1;
    while (tick + run < line.length && line.codeUnitAt(tick + run) == 0x60) {
      run++;
    }
    var search = tick + run;
    int? close;
    while (search < line.length) {
      final next = line.indexOf('`', search);
      if (next < 0) break;
      var n = 1;
      while (next + n < line.length && line.codeUnitAt(next + n) == 0x60) {
        n++;
      }
      if (n == run) {
        close = next;
        break;
      }
      search = next + n;
    }
    if (close == null) {
      out.write(transform(line.substring(cursor)));
      break;
    }
    if (tick > cursor) out.write(transform(line.substring(cursor, tick)));
    out.write(line.substring(tick, close + run));
    cursor = close + run;
  }
  return out.toString();
}

final RegExp _hermesMediaMarkdown = RegExp(r'(!?)\[([^\]\n]*)\]\(\s*#media(?:-image)?:([^\s)]+)\s*\)');
final RegExp _hermesMediaLine = RegExp(r'(?<![\w])MEDIA:(/[^\s\n<>]+)', multiLine: true);
final RegExp _hermesVideoLink = RegExp(r'(?<!!)\[([^\]\n]*)\]\((hermes-media:[^\s)]+)\)', caseSensitive: false);
final RegExp _videoLabel = RegExp(
  r'Video:\s*(?:\[([^\]]+)\]\(([^)]+)\)|([^\s<>]+\.(?:mp4|webm|mov|m4v)))',
  caseSensitive: false,
);

String _promoteHermesMedia(String source) {
  var result = source.replaceAllMapped(_hermesMediaMarkdown, (match) {
    final label = match.group(2) ?? '图片';
    final encoded = match.group(3)!;
    final decoded = Uri.decodeComponent(encoded);
    if (!_looksLikeImagePath(decoded) && !_looksLikeVideoPath(decoded)) return match.group(0)!;
    return '![$label](hermes-media:$encoded)';
  });
  result = result.replaceAllMapped(_hermesMediaLine, (match) {
    final path = match.group(1)!;
    if (!_looksLikeImagePath(path) && !_looksLikeVideoPath(path)) return match.group(0)!;
    return '![${path.split('/').last}](hermes-media:${Uri.encodeComponent(path)})';
  });
  result = result.replaceAllMapped(_hermesVideoLink, (match) {
    final label = match.group(1)!;
    final target = match.group(2)!;
    final raw = target.substring('hermes-media:'.length);
    if (!_looksLikeVideoPath(Uri.decodeComponent(raw))) return match.group(0)!;
    return '![$label]($target)';
  });
  // Some agents reply with `Video: filename.mp4` after copying the artifact
  // into the workspace instead of using the MEDIA protocol. Turn that form
  // into the same local-media widget used by explicit MEDIA paths.
  result = result.replaceAllMapped(_videoLabel, (match) {
    final label = match.group(1) ?? match.group(3)!;
    final target = match.group(2) ?? label;
    final path = target.startsWith('/') ? target : '/root/workspace/$target';
    return '![${label.split('/').last}](hermes-media:${Uri.encodeComponent(path)})';
  });
  return result;
}

bool _looksLikeImagePath(String path) =>
    RegExp(r'\.(?:png|jpe?g|gif|webp|bmp)(?:$|[?#])', caseSensitive: false).hasMatch(path);

bool _looksLikeVideoPath(String path) =>
    RegExp(r'\.(?:mp4|webm|mov|m4v)(?:$|[?#])', caseSensitive: false).hasMatch(path);

final RegExp _bareImageUrl = RegExp(
  r'(?<![\[(])(https?://\S+?\.(?:png|jpe?g|gif|webp)(?:\?\S*)?)(?!\S*\])',
  caseSensitive: false,
);
final RegExp _bareVideoUrl = RegExp(
  r'(?<![\[(])(https?://\S+?\.(?:mp4|webm|mov|m4v)(?:\?\S*)?)(?!\S*\])',
  caseSensitive: false,
);

/// Markdown treats a bare URL as a link. Local agents commonly return image
/// search results that way, so promote obvious image URLs to image syntax.
/// Existing Markdown image/link syntax is left untouched.
String _promoteBareImageUrls(String source) {
  final lines = source.split('\n');
  for (var i = 0; i < lines.length; i++) {
    final trimmed = lines[i].trimLeft();
    if (trimmed.startsWith('```')) continue;
    lines[i] = lines[i].replaceAllMapped(_bareImageUrl, (match) {
      final url = match.group(1)!;
      final start = match.start;
      final before = lines[i].substring(0, start);
      if (before.endsWith('](') || before.endsWith('![') || before.endsWith(']')) return url;
      return '![$url]($url)';
    });
    lines[i] = lines[i].replaceAllMapped(_bareVideoUrl, (match) {
      final url = match.group(1)!;
      final before = lines[i].substring(0, match.start);
      if (before.endsWith('](') || before.endsWith('![') || before.endsWith(']')) return url;
      return '![$url]($url)';
    });
  }
  return lines.join('\n');
}

/// Renders a single image attachment from a local Hermes path or network URL.
///
/// Used by chat bubbles for user-sent images. Local paths are resolved through
/// the same PRoot mapping as inline Markdown media.
class HermesMediaImage extends StatelessWidget {
  const HermesMediaImage(this.source, {super.key, this.alt, this.fit = BoxFit.contain});

  final String source;
  final String? alt;
  final BoxFit fit;

  @override
  Widget build(BuildContext context) {
    final raw = source.trim();
    if (raw.isEmpty) return const SizedBox.shrink();
    final lower = raw.toLowerCase();
    if (lower.startsWith('data:image/')) {
      final marker = lower.indexOf(';base64,');
      if (marker > 0) {
        try {
          final bytes = base64Decode(raw.substring(marker + ';base64,'.length));
          return ClipRRect(
            borderRadius: BorderRadius.circular(12),
            child: Image.memory(bytes, width: double.infinity, fit: fit, semanticLabel: alt),
          );
        } catch (_) {
          // Fall through to the broken-image placeholder.
        }
      }
      return const ColoredBox(
        color: Color(0x14000000),
        child: Center(child: Icon(Icons.broken_image_outlined)),
      );
    }
    final Uri? uri;
    if (raw.startsWith('hermes-media:')) {
      uri = Uri.tryParse(raw);
    } else if (lower.startsWith('http://') || lower.startsWith('https://')) {
      uri = Uri.tryParse(raw);
    } else if (raw.startsWith('/')) {
      uri = Uri.parse('hermes-media:${Uri.encodeComponent(raw)}');
    } else {
      uri = null;
    }
    if (uri == null) {
      return const ColoredBox(
        color: Color(0x14000000),
        child: Center(child: Icon(Icons.broken_image_outlined)),
      );
    }
    return _HermesImage(uri: uri, alt: alt, fit: fit);
  }
}

class _HermesImage extends StatelessWidget {
  const _HermesImage({required this.uri, this.alt, this.fit = BoxFit.contain});

  final Uri uri;
  final String? alt;
  final BoxFit fit;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    if (uri.scheme == 'hermes-media') {
      final path = Uri.decodeComponent(uri.toString().substring('hermes-media:'.length));
      if (_looksLikeVideoPath(path)) return _HermesLocalMediaVideo(uri: uri, alt: alt);
      return _HermesLocalMediaImage(uri: uri, alt: alt, fit: fit);
    }
    if (uri.scheme != 'http' && uri.scheme != 'https') {
      return _imageError(context, '图片地址不可由手机直接读取');
    }
    if (_looksLikeVideoPath(uri.toString())) return _HermesVideo(source: uri.toString(), alt: alt);
    return ConstrainedBox(
      constraints: const BoxConstraints(maxHeight: 360),
      child: _InlineInteractiveImage(
        image: NetworkImage(uri.toString()),
        source: uri.toString(),
        semanticLabel: alt,
        loadingColor: scheme.primary,
        fit: fit,
      ),
    );
  }

  Widget _imageError(BuildContext context, String message) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      constraints: const BoxConstraints(minHeight: 64),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Row(
        children: [
          Icon(Icons.broken_image_outlined, color: scheme.onSurfaceVariant),
          const SizedBox(width: 8),
          Expanded(
            child: Text(message, style: TextStyle(color: scheme.onSurfaceVariant)),
          ),
        ],
      ),
    );
  }
}

/// Resolves the app's private files directory used by the Hermes runtime.
Future<String?> resolveHermesStorageDir() async {
  try {
    final path = await const MethodChannel('hermes/app').invokeMethod<String>('getStorageDir');
    if (path != null && path.isNotEmpty) return path;
  } catch (_) {
    // Fall through to the filesystem-derived fallback.
  }
  try {
    // On Android Directory.systemTemp is normally <app>/cache, whose sibling
    // is <app>/files. This keeps local media working even if the platform
    // channel is temporarily unavailable.
    final files = Directory('${Directory.systemTemp.parent.path}/files');
    if (files.existsSync()) return files.path;
  } catch (_) {
    // Ignore and report unresolved below.
  }
  return null;
}

/// Maps a PRoot guest path (`/root/...`, `/tmp/...`) to a host [File].
Future<File?> resolveHermesGuestFile(String guestPath) async {
  final path = guestPath.trim();
  if (!path.startsWith('/')) return null;
  if (path.startsWith('/data/')) return File(path);
  final storage = await resolveHermesStorageDir();
  if (storage == null || storage.isEmpty) return null;
  if (path == '/root' || path.startsWith('/root/')) {
    final suffix = path == '/root' ? '' : path.substring('/root'.length);
    return File('$storage/hermes/home$suffix');
  }
  if (path == '/tmp' || path.startsWith('/tmp/')) {
    final suffix = path == '/tmp' ? '' : path.substring('/tmp'.length);
    // PRoot binds /tmp to <app cache>/hermes-proot, while getStorageDir
    // returns <app files>. The cache directory is their sibling.
    final filesDir = Directory(storage);
    return File('${filesDir.parent.path}/cache/hermes-proot$suffix');
  }
  return null;
}

class _HermesLocalMediaImage extends StatefulWidget {
  const _HermesLocalMediaImage({required this.uri, this.alt, this.fit = BoxFit.contain});

  final Uri uri;
  final String? alt;
  final BoxFit fit;

  @override
  State<_HermesLocalMediaImage> createState() => _HermesLocalMediaImageState();
}

class _HermesLocalMediaImageState extends State<_HermesLocalMediaImage> {
  Future<File?>? _file;

  @override
  void initState() {
    super.initState();
    _file = _resolve();
  }

  Future<File?> _resolve() async {
    final raw = widget.uri.toString().substring('hermes-media:'.length);
    final guestPath = Uri.decodeComponent(raw);
    return resolveHermesGuestFile(guestPath);
  }

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<File?>(
      future: _file,
      builder: (context, snapshot) {
        final file = snapshot.data;
        if (snapshot.connectionState != ConnectionState.done) {
          return const SizedBox(height: 120, child: Center(child: CircularProgressIndicator()));
        }
        if (file == null) return const SizedBox.shrink();
        return _InlineInteractiveImage(
          image: FileImage(file),
          source: file.path,
          semanticLabel: widget.alt,
          fit: widget.fit,
        );
      },
    );
  }
}

class _HermesLocalMediaVideo extends StatefulWidget {
  const _HermesLocalMediaVideo({required this.uri, this.alt});
  final Uri uri;
  final String? alt;

  @override
  State<_HermesLocalMediaVideo> createState() => _HermesLocalMediaVideoState();
}

class _HermesLocalMediaVideoState extends State<_HermesLocalMediaVideo> {
  Future<({File? file, String? error})>? _file;

  @override
  void initState() {
    super.initState();
    _file = _resolve();
  }

  Future<({File? file, String? error})> _resolve() async {
    final raw = widget.uri.toString().substring('hermes-media:'.length);
    final guestPath = Uri.decodeComponent(raw);
    try {
      final file = await resolveHermesGuestFile(guestPath);
      if (file == null) return (file: null, error: '无法解析视频路径：$guestPath');
      if (!await file.exists()) return (file: null, error: '找不到视频文件：$guestPath');
      return (file: file, error: null);
    } catch (error) {
      return (file: null, error: '视频加载失败：$error');
    }
  }

  @override
  Widget build(BuildContext context) => FutureBuilder<({File? file, String? error})>(
    future: _file,
    builder: (context, snapshot) {
      if (snapshot.connectionState != ConnectionState.done) {
        return const SizedBox(height: 160, child: Center(child: CircularProgressIndicator()));
      }
      final result = snapshot.data;
      if (result == null || result.file == null) {
        return _videoFileError(context, result?.error ?? '视频加载失败');
      }
      return _HermesVideo(source: result.file!.path, file: result.file, alt: widget.alt);
    },
  );

  Widget _videoFileError(BuildContext context, String message) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
      child: Row(
        children: [
          Icon(Icons.video_file_outlined, color: scheme.onErrorContainer),
          const SizedBox(width: 8),
          Expanded(
            child: Text(message, style: TextStyle(color: scheme.onErrorContainer)),
          ),
        ],
      ),
    );
  }
}

class _HermesVideo extends StatefulWidget {
  const _HermesVideo({required this.source, this.file, this.alt});
  final String source;
  final File? file;
  final String? alt;

  @override
  State<_HermesVideo> createState() => _HermesVideoState();
}

class _HermesVideoState extends State<_HermesVideo> {
  late final VideoPlayerController _controller;
  String? _error;
  bool _controlsVisible = true;
  bool _fullscreen = false;

  @override
  void initState() {
    super.initState();
    _controller = widget.file == null
        ? VideoPlayerController.networkUrl(Uri.parse(widget.source))
        : VideoPlayerController.file(widget.file!);
    _controller
        .initialize()
        .then((_) {
          if (mounted) {
            _controller.addListener(_videoChanged);
            setState(() {});
          }
        })
        .catchError((Object error) {
          if (mounted) setState(() => _error = '视频无法播放：${error.toString()}');
        });
  }

  @override
  void dispose() {
    _controller.removeListener(_videoChanged);
    _controller.dispose();
    super.dispose();
  }

  void _videoChanged() {
    if (mounted) setState(() {});
  }

  String _duration(Duration value) {
    final hours = value.inHours;
    final minutes = value.inMinutes.remainder(60).toString().padLeft(2, '0');
    final seconds = value.inSeconds.remainder(60).toString().padLeft(2, '0');
    return hours > 0 ? '$hours:$minutes:$seconds' : '$minutes:$seconds';
  }

  Future<void> _toggleFullscreen() async {
    if (_fullscreen) {
      if (mounted) Navigator.of(context).pop();
      return;
    }
    setState(() => _fullscreen = true);
    await Navigator.of(context).push(
      MaterialPageRoute<void>(
        fullscreenDialog: true,
        builder: (_) => _HermesFullscreenVideo(controller: _controller, title: widget.alt),
      ),
    );
    if (mounted) setState(() => _fullscreen = false);
  }

  Future<void> _changeSpeed() async {
    final speed = await showModalBottomSheet<double>(
      context: context,
      showDragHandle: true,
      builder: (sheetContext) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            for (final value in const [0.5, 1.0, 1.25, 1.5, 2.0])
              ListTile(
                title: Text('${value}x'),
                trailing: _controller.value.playbackSpeed == value ? const Icon(Icons.check) : null,
                onTap: () => Navigator.pop(sheetContext, value),
              ),
            const SizedBox(height: 8),
          ],
        ),
      ),
    );
    if (speed != null) await _controller.setPlaybackSpeed(speed);
  }

  @override
  Widget build(BuildContext context) {
    if (_error != null) {
      return _videoError(context, _error!);
    }
    if (!_controller.value.isInitialized) {
      return const SizedBox(height: 160, child: Center(child: CircularProgressIndicator()));
    }
    final ratio = _controller.value.aspectRatio == 0 ? 16 / 9 : _controller.value.aspectRatio;
    final value = _controller.value;
    return GestureDetector(
      onTap: () => setState(() => _controlsVisible = !_controlsVisible),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(12),
        child: Stack(
          alignment: Alignment.center,
          children: [
            AspectRatio(aspectRatio: ratio, child: VideoPlayer(_controller)),
            if (_controlsVisible)
              Positioned.fill(
                child: DecoratedBox(
                  decoration: const BoxDecoration(
                    gradient: LinearGradient(
                      begin: Alignment.topCenter,
                      end: Alignment.bottomCenter,
                      colors: [Colors.transparent, Colors.black54],
                      stops: [0.55, 1],
                    ),
                  ),
                  child: Align(
                    alignment: Alignment.bottomCenter,
                    child: Padding(
                      padding: const EdgeInsets.fromLTRB(8, 8, 8, 4),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Row(
                            children: [
                              Text(
                                _duration(value.position),
                                style: const TextStyle(color: Colors.white, fontSize: 11),
                              ),
                              Expanded(
                                child: VideoProgressIndicator(
                                  _controller,
                                  allowScrubbing: true,
                                  padding: const EdgeInsets.symmetric(horizontal: 6),
                                  colors: const VideoProgressColors(
                                    playedColor: Colors.white,
                                    bufferedColor: Colors.white54,
                                    backgroundColor: Colors.white24,
                                  ),
                                ),
                              ),
                              Text(
                                _duration(value.duration),
                                style: const TextStyle(color: Colors.white, fontSize: 11),
                              ),
                            ],
                          ),
                          Row(
                            children: [
                              IconButton(
                                onPressed: () => value.isPlaying ? _controller.pause() : _controller.play(),
                                icon: Icon(
                                  value.isPlaying ? Icons.pause_rounded : Icons.play_arrow_rounded,
                                  color: Colors.white,
                                ),
                                visualDensity: VisualDensity.compact,
                              ),
                              const Spacer(),
                              TextButton(
                                onPressed: _changeSpeed,
                                child: Text('${value.playbackSpeed}x', style: const TextStyle(color: Colors.white)),
                              ),
                              IconButton(
                                onPressed: _toggleFullscreen,
                                icon: const Icon(Icons.fullscreen_rounded, color: Colors.white),
                                visualDensity: VisualDensity.compact,
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            if (!_controlsVisible && !value.isPlaying)
              const DecoratedBox(
                decoration: BoxDecoration(color: Colors.black45, shape: BoxShape.circle),
                child: Padding(
                  padding: EdgeInsets.all(12),
                  child: Icon(Icons.play_arrow_rounded, color: Colors.white, size: 32),
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _videoError(BuildContext context, String message) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
      child: Row(
        children: [
          Icon(Icons.video_file_outlined, color: scheme.onErrorContainer),
          const SizedBox(width: 8),
          Expanded(
            child: Text(message, style: TextStyle(color: scheme.onErrorContainer)),
          ),
        ],
      ),
    );
  }
}

class _HermesFullscreenVideo extends StatefulWidget {
  const _HermesFullscreenVideo({required this.controller, this.title});
  final VideoPlayerController controller;
  final String? title;

  @override
  State<_HermesFullscreenVideo> createState() => _HermesFullscreenVideoState();
}

class _HermesFullscreenVideoState extends State<_HermesFullscreenVideo> {
  bool _controlsVisible = true;

  @override
  void initState() {
    super.initState();
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
    unawaited(
      SystemChrome.setPreferredOrientations(const [DeviceOrientation.landscapeLeft, DeviceOrientation.landscapeRight]),
    );
    widget.controller.addListener(_changed);
  }

  @override
  void dispose() {
    widget.controller.removeListener(_changed);
    unawaited(
      SystemChrome.setPreferredOrientations(const [DeviceOrientation.portraitUp, DeviceOrientation.portraitDown]),
    );
    unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
    super.dispose();
  }

  void _changed() {
    if (mounted) setState(() {});
  }

  String _duration(Duration value) {
    final minutes = value.inMinutes.remainder(60).toString().padLeft(2, '0');
    final seconds = value.inSeconds.remainder(60).toString().padLeft(2, '0');
    return value.inHours > 0 ? '${value.inHours}:$minutes:$seconds' : '$minutes:$seconds';
  }

  @override
  Widget build(BuildContext context) {
    final value = widget.controller.value;
    return Scaffold(
      backgroundColor: Colors.black,
      body: GestureDetector(
        onTap: () => setState(() => _controlsVisible = !_controlsVisible),
        child: Stack(
          alignment: Alignment.center,
          children: [
            Center(
              child: AspectRatio(
                aspectRatio: value.aspectRatio == 0 ? 16 / 9 : value.aspectRatio,
                child: VideoPlayer(widget.controller),
              ),
            ),
            if (_controlsVisible)
              Positioned.fill(
                child: DecoratedBox(
                  decoration: const BoxDecoration(
                    gradient: LinearGradient(
                      begin: Alignment.topCenter,
                      end: Alignment.bottomCenter,
                      colors: [Colors.black54, Colors.transparent, Colors.black87],
                      stops: [0, .45, 1],
                    ),
                  ),
                  child: SafeArea(
                    child: Column(
                      children: [
                        Row(
                          children: [
                            IconButton(
                              onPressed: () => Navigator.pop(context),
                              icon: const Icon(Icons.close, color: Colors.white),
                            ),
                            if (widget.title != null) Text(widget.title!, style: const TextStyle(color: Colors.white)),
                          ],
                        ),
                        const Spacer(),
                        Padding(
                          padding: const EdgeInsets.all(16),
                          child: Row(
                            children: [
                              Text(_duration(value.position), style: const TextStyle(color: Colors.white)),
                              Expanded(
                                child: VideoProgressIndicator(
                                  widget.controller,
                                  allowScrubbing: true,
                                  padding: const EdgeInsets.symmetric(horizontal: 10),
                                  colors: const VideoProgressColors(
                                    playedColor: Colors.white,
                                    bufferedColor: Colors.white54,
                                    backgroundColor: Colors.white24,
                                  ),
                                ),
                              ),
                              Text(_duration(value.duration), style: const TextStyle(color: Colors.white)),
                              IconButton(
                                onPressed: () => value.isPlaying ? widget.controller.pause() : widget.controller.play(),
                                icon: Icon(value.isPlaying ? Icons.pause : Icons.play_arrow, color: Colors.white),
                              ),
                              TextButton(
                                onPressed: () async {
                                  await widget.controller.setPlaybackSpeed(
                                    value.playbackSpeed >= 2 ? .5 : value.playbackSpeed + .5,
                                  );
                                  setState(() {});
                                },
                                child: Text('${value.playbackSpeed}x', style: const TextStyle(color: Colors.white)),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _InlineInteractiveImage extends StatelessWidget {
  const _InlineInteractiveImage({
    required this.image,
    required this.source,
    this.semanticLabel,
    this.loadingColor,
    this.fit = BoxFit.contain,
  });

  final ImageProvider image;
  final String source;
  final String? semanticLabel;
  final Color? loadingColor;
  final BoxFit fit;

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      onTap: () => _openImageViewer(context),
      onLongPress: () => _showImageActions(context),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(12),
        child: Image(
          image: image,
          width: double.infinity,
          fit: fit,
          semanticLabel: semanticLabel,
          loadingBuilder: (context, child, progress) {
            if (progress == null) return child;
            final total = progress.expectedTotalBytes;
            final value = total == null ? null : progress.cumulativeBytesLoaded / total;
            return SizedBox(
              height: 120,
              child: Center(
                child: CircularProgressIndicator(value: value, color: loadingColor),
              ),
            );
          },
          errorBuilder: (_, error, stack) =>
              const SizedBox(height: 80, child: Center(child: Icon(Icons.broken_image_outlined))),
        ),
      ),
    );
  }

  Future<void> _openImageViewer(BuildContext context, {bool annotate = false}) async {
    _clearChatInputFocus(context);
    await showDialog<void>(
      context: context,
      barrierColor: Colors.black87,
      builder: (_) =>
          _HermesImageViewer(image: image, source: source, semanticLabel: semanticLabel, annotate: annotate),
    );
    if (!context.mounted) return;
    _clearChatInputFocus(context);
  }

  Future<void> _showImageActions(BuildContext context) async {
    _clearChatInputFocus(context);
    await showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      builder: (sheetContext) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            ListTile(
              leading: const Icon(Icons.open_in_full),
              title: const Text('打开图片'),
              onTap: () {
                Navigator.pop(sheetContext);
                _openImageViewer(context);
              },
            ),
            ListTile(
              leading: const Icon(Icons.copy),
              title: const Text('复制图片地址'),
              onTap: () {
                unawaited(Clipboard.setData(ClipboardData(text: source)));
                Navigator.pop(sheetContext);
                ScaffoldMessenger.maybeOf(context)
                    ?.showSnackBar(const SnackBar(content: Text('图片地址已复制'), behavior: SnackBarBehavior.floating));
              },
            ),
            ListTile(
              leading: const Icon(Icons.edit_outlined),
              title: const Text('打开并标注'),
              onTap: () {
                Navigator.pop(sheetContext);
                _openImageViewer(context, annotate: true);
              },
            ),
          ],
        ),
      ),
    );
    if (!context.mounted) return;
    _clearChatInputFocus(context);
  }

  void _clearChatInputFocus(BuildContext context) {
    FocusScope.of(context).unfocus(disposition: UnfocusDisposition.scope);
    FocusManager.instance.primaryFocus?.unfocus(disposition: UnfocusDisposition.scope);
  }
}

class _HermesImageViewer extends StatefulWidget {
  const _HermesImageViewer({required this.image, required this.source, this.semanticLabel, this.annotate = false});

  final ImageProvider image;
  final String source;
  final String? semanticLabel;
  final bool annotate;

  @override
  State<_HermesImageViewer> createState() => _HermesImageViewerState();
}

class _HermesImageViewerState extends State<_HermesImageViewer> {
  final _transformation = TransformationController();
  final _strokes = <List<Offset>>[];
  bool _annotating = false;

  @override
  void initState() {
    super.initState();
    _annotating = widget.annotate;
  }

  @override
  void dispose() {
    _transformation.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Dialog.fullscreen(
      backgroundColor: Colors.black,
      child: SafeArea(
        child: Stack(
          fit: StackFit.expand,
          children: [
            InteractiveViewer(
              transformationController: _transformation,
              minScale: 0.5,
              maxScale: 6,
              panEnabled: !_annotating,
              scaleEnabled: !_annotating,
              child: Center(
                child: Image(
                  image: widget.image,
                  fit: BoxFit.contain,
                  semanticLabel: widget.semanticLabel,
                  errorBuilder: (_, error, stack) =>
                      const Icon(Icons.broken_image_outlined, color: Colors.white70, size: 64),
                ),
              ),
            ),
            if (_annotating)
              GestureDetector(
                behavior: HitTestBehavior.translucent,
                onPanStart: (details) => setState(() => _strokes.add([details.localPosition])),
                onPanUpdate: (details) => setState(() => _strokes.last.add(details.localPosition)),
                child: CustomPaint(painter: _AnnotationPainter(_strokes)),
              ),
            Positioned(
              top: 8,
              left: 8,
              right: 8,
              child: Row(
                children: [
                  IconButton(
                    tooltip: '关闭',
                    onPressed: () => Navigator.pop(context),
                    icon: const Icon(Icons.close, color: Colors.white),
                  ),
                  const Spacer(),
                  if (_annotating)
                    IconButton(
                      tooltip: '清除标注',
                      onPressed: () => setState(_strokes.clear),
                      icon: const Icon(Icons.delete_outline, color: Colors.white),
                    ),
                  IconButton(
                    tooltip: _annotating ? '完成标注' : '标注',
                    onPressed: () => setState(() => _annotating = !_annotating),
                    icon: Icon(_annotating ? Icons.check : Icons.edit_outlined, color: scheme.primary),
                  ),
                  IconButton(
                    tooltip: '复制图片地址',
                    onPressed: () {
                      unawaited(Clipboard.setData(ClipboardData(text: widget.source)));
                      ScaffoldMessenger.maybeOf(context)
                          ?.showSnackBar(const SnackBar(content: Text('图片地址已复制'), behavior: SnackBarBehavior.floating));
                    },
                    icon: const Icon(Icons.copy, color: Colors.white),
                  ),
                ],
              ),
            ),
            if (_annotating)
              const Positioned(
                bottom: 24,
                left: 0,
                right: 0,
                child: Center(
                  child: Text('手指拖动进行标注', style: TextStyle(color: Colors.white70)),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _AnnotationPainter extends CustomPainter {
  const _AnnotationPainter(this.strokes);

  final List<List<Offset>> strokes;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = Colors.redAccent
      ..strokeWidth = 4
      ..strokeCap = StrokeCap.round
      ..style = PaintingStyle.stroke;
    for (final stroke in strokes) {
      for (var i = 1; i < stroke.length; i++) {
        canvas.drawLine(stroke[i - 1], stroke[i], paint);
      }
    }
  }

  @override
  bool shouldRepaint(covariant _AnnotationPainter oldDelegate) => oldDelegate.strokes != strokes;
}
