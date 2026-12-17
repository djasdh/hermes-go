import 'package:flutter/material.dart';

import '../theme/theme.dart';
import 'hermes_canvas.dart';
import 'hermes_markdown.dart';

/// 追加在用户消息末尾（仅发给模型，`display` 隐藏）的智能画布协议提示。
/// 只对明确需要可视化/交互的消息附加；强调直接输出代码块，禁止工具验证循环。
const String hermesCanvasPromptHint =
    '[智能画布任务：请直接输出一个 ```hermes-canvas 代码块作为回答结尾，内容为单文件、自包含的 HTML/SVG'
    '（允许内联 CSS/JS；可用 CSS 变量 --h-fg、--h-primary、--h-primary-container、--h-on-primary-container、'
    '--h-surface、--h-surface-high、--h-muted、--h-border 适配明暗主题；不能访问外网）。'
    '禁止调用 terminal、browser、vision_analyze、execute_code 等工具做渲染或截图验证，'
    '不要创建或修改任何文件，不要输出多个画布块；文字说明放在代码块之前。]';

/// 只有消息明确涉及可视化解图/交互界面时才附加画布提示，避免普通对话被拖慢。
bool shouldOfferSmartCanvas(String text) {
  final lower = text.toLowerCase();
  const keywords = <String>[
    'hermes-canvas',
    '画布',
    'svg',
    'html',
    '动画',
    '交互',
    '交互式',
    '可调',
    '滑块',
    '图解',
    '示意图',
    '图表',
    '流程图',
    '可视化',
    '数据看板',
    '看板',
    '仪表盘',
    '计算器',
    '演示',
    'canvas',
    'interactive',
    'diagram',
    'animation',
    'chart',
    'visual',
  ];
  for (final keyword in keywords) {
    if (lower.contains(keyword)) return true;
  }
  return false;
}

// ═══════════════════════════════════════════════════════════════════════
// 解析：Markdown 段落 + hermes-canvas 自由画布代码块
// ═══════════════════════════════════════════════════════════════════════

sealed class HermesRichSegment {
  const HermesRichSegment();
}

final class HermesMarkdownSegment extends HermesRichSegment {
  const HermesMarkdownSegment(this.text);
  final String text;
}

final class HermesCanvasSegment extends HermesRichSegment {
  const HermesCanvasSegment(this.html, {this.title = '交互图解'});
  final String html;
  final String title;
}

/// 流式生成中尚未闭合的 `hermes-canvas` 代码块。
final class HermesPendingCanvasSegment extends HermesRichSegment {
  const HermesPendingCanvasSegment();
}

const String _canvasFence = 'hermes-canvas';

class _ClosingFence {
  const _ClosingFence(this.lineStart, this.ticksEnd);
  final int lineStart;
  final int ticksEnd;
}

/// 从 [from] 开始逐行查找合法的闭合围栏：行首（可缩进）至少 [fenceLength]
/// 个反引号，且其后只有空白。返回闭合行起点与反引号结束位置。
_ClosingFence? _findClosingFence(String source, int from, int fenceLength) {
  var lineStart = from;
  while (lineStart <= source.length) {
    var lineEnd = source.indexOf('\n', lineStart);
    if (lineEnd < 0) lineEnd = source.length;
    var i = lineStart;
    while (i < lineEnd) {
      final c = source.codeUnitAt(i);
      if (c != 0x20 && c != 0x09) break;
      i++;
    }
    var ticksEnd = i;
    while (ticksEnd < lineEnd && source.codeUnitAt(ticksEnd) == 0x60) {
      ticksEnd++;
    }
    if (ticksEnd - i >= fenceLength) {
      var onlyWhitespace = true;
      for (var j = ticksEnd; j < lineEnd; j++) {
        final c = source.codeUnitAt(j);
        if (c != 0x20 && c != 0x09 && c != 0x0d) {
          onlyWhitespace = false;
          break;
        }
      }
      if (onlyWhitespace) return _ClosingFence(lineStart, ticksEnd);
    }
    if (lineEnd >= source.length) break;
    lineStart = lineEnd + 1;
  }
  return null;
}

List<HermesRichSegment> parseHermesRichSegments(String source) {
  final segments = <HermesRichSegment>[];
  final buffer = StringBuffer();

  void flushMarkdown() {
    if (buffer.isEmpty) return;
    final text = buffer.toString().trim();
    buffer.clear();
    if (text.isNotEmpty) segments.add(HermesMarkdownSegment(text));
  }

  var cursor = 0;
  while (cursor < source.length) {
    final open = source.indexOf('```', cursor);
    if (open < 0) {
      buffer.write(source.substring(cursor));
      break;
    }

    var fenceLength = 0;
    while (open + fenceLength < source.length && source.codeUnitAt(open + fenceLength) == 0x60) {
      fenceLength++;
    }
    final lineEnd = source.indexOf('\n', open + fenceLength);
    final infoEnd = lineEnd < 0 ? source.length : lineEnd;
    final info = source.substring(open + fenceLength, infoEnd).replaceAll('\r', '').trim();
    final lowerInfo = info.toLowerCase();
    final isCanvas =
        lowerInfo == _canvasFence ||
        lowerInfo.startsWith('$_canvasFence ') ||
        lowerInfo.startsWith('$_canvasFence\t');
    final lineStart = open == 0 ? 0 : source.lastIndexOf('\n', open - 1) + 1;
    final prefix = source.substring(lineStart, open);

    // 行内三个反引号（如 ```` ```foo``` ````）不是围栏，跳过这组反引号，
    // 避免把普通 Markdown 文本误当成代码围栏吞掉后面的画布块。
    if (!isCanvas && (info.contains('`') || prefix.contains('`'))) {
      buffer.write(source.substring(cursor, open + fenceLength));
      cursor = open + fenceLength;
      continue;
    }

    final contentStart = lineEnd < 0 ? source.length : lineEnd + 1;
    final closing = _findClosingFence(source, contentStart, fenceLength);

    if (!isCanvas) {
      // 普通代码围栏（或未闭合的普通代码围栏）原样留在 Markdown 中。
      if (closing == null) {
        buffer.write(source.substring(cursor));
        break;
      }
      buffer.write(source.substring(cursor, closing.ticksEnd));
      cursor = closing.ticksEnd;
      continue;
    }

    buffer.write(source.substring(cursor, open));
    flushMarkdown();

    if (lineEnd < 0 || closing == null) {
      segments.add(const HermesPendingCanvasSegment());
      return segments;
    }

    final content = source.substring(contentStart, closing.lineStart).trim();
    if (content.isNotEmpty) {
      final title = info.length > _canvasFence.length ? info.substring(_canvasFence.length).trim() : '';
      segments.add(HermesCanvasSegment(content, title: title.isEmpty ? '交互图解' : title));
    }
    cursor = closing.ticksEnd;
  }
  flushMarkdown();
  return segments;
}

/// 助手消息的富渲染：普通文本走 [HermesMarkdown]，遇到 `hermes-canvas`
/// 代码块时在消息流内联渲染为可交互画布卡片。
class HermesRichMessage extends StatelessWidget {
  const HermesRichMessage(
    this.text, {
    super.key,
    this.style,
    this.canvasBuilder,
    this.wrapCodeBlocks = false,
    this.showCodeLineNumbers = false,
  });

  final String text;
  final TextStyle? style;
  final bool wrapCodeBlocks;
  final bool showCodeLineNumbers;

  /// 便于测试或定制画布注入；为空时使用 [HermesCanvasBlock]。
  final Widget Function(BuildContext context, HermesCanvasSegment segment)? canvasBuilder;

  @override
  Widget build(BuildContext context) {
    final segments = parseHermesRichSegments(text);
    if (segments.isEmpty) {
      return HermesMarkdown(
        text,
        style: style,
        wrapCodeBlocks: wrapCodeBlocks,
        showCodeLineNumbers: showCodeLineNumbers,
      );
    }
    if (segments.length == 1) {
      final only = segments.first;
      if (only is HermesMarkdownSegment) {
        return HermesMarkdown(
          text,
          style: style,
          wrapCodeBlocks: wrapCodeBlocks,
          showCodeLineNumbers: showCodeLineNumbers,
        );
      }
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (var i = 0; i < segments.length; i++)
          Padding(
            padding: EdgeInsets.only(bottom: i == segments.length - 1 ? 0 : 10),
            child: _buildSegment(context, segments[i]),
          ),
      ],
    );
  }

  Widget _buildSegment(BuildContext context, HermesRichSegment segment) {
    return switch (segment) {
      HermesMarkdownSegment(:final text) => HermesMarkdown(
        text,
        style: style,
        wrapCodeBlocks: wrapCodeBlocks,
        showCodeLineNumbers: showCodeLineNumbers,
      ),
      final HermesCanvasSegment canvas =>
        canvasBuilder?.call(context, canvas) ?? HermesCanvasBlock(html: canvas.html, title: canvas.title),
      HermesPendingCanvasSegment() => const _PendingCanvasCard(),
    };
  }
}

class _PendingCanvasCard extends StatelessWidget {
  const _PendingCanvasCard();

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(16),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Row(
        children: [
          SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2, color: scheme.primary)),
          const SizedBox(width: 10),
          Text('正在生成交互图解…', style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant)),
        ],
      ),
    );
  }
}
