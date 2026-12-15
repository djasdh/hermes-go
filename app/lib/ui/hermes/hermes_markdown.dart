import 'package:flutter/material.dart';

/// Minimal Markdown rendering for assistant messages: fenced code blocks,
/// inline `code` and **bold**. Anything else stays literal text, which keeps
/// streamed partial output readable while it arrives.
class HermesMarkdown extends StatelessWidget {
  const HermesMarkdown(this.text, {super.key, this.style});

  final String text;
  final TextStyle? style;

  @override
  Widget build(BuildContext context) {
    final segments = _split(text);
    if (segments.length == 1 && !segments.single.isCode) {
      return SelectableText.rich(
        TextSpan(children: _inline(context, segments.single.text, style)),
      );
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (final segment in segments)
          if (segment.isCode)
            _CodeBlock(segment.text)
          else if (segment.text.trim().isNotEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 2),
              child: SelectableText.rich(
                TextSpan(children: _inline(context, segment.text, style)),
              ),
            ),
      ],
    );
  }

  static List<_Segment> _split(String source) {
    final segments = <_Segment>[];
    var cursor = 0;
    while (true) {
      final open = source.indexOf('```', cursor);
      if (open < 0) {
        if (cursor < source.length) {
          segments.add(_Segment(source.substring(cursor), false));
        }
        break;
      }
      if (open > cursor) {
        segments.add(_Segment(source.substring(cursor, open), false));
      }
      final bodyStart = source.indexOf('\n', open + 3);
      final close = source.indexOf('```', bodyStart < 0 ? open + 3 : bodyStart);
      if (close < 0) {
        // Unterminated fence while streaming: keep it as plain text.
        segments.add(_Segment(source.substring(open), false));
        break;
      }
      final body = source.substring(bodyStart < 0 ? open + 3 : bodyStart + 1, close);
      segments.add(_Segment(body.trimRight(), true));
      cursor = close + 3;
    }
    return segments;
  }

  static List<InlineSpan> _inline(
    BuildContext context,
    String source,
    TextStyle? style,
  ) {
    final scheme = Theme.of(context).colorScheme;
    final base = style ?? const TextStyle(fontSize: 15, height: 1.55);
    final codeStyle = base.copyWith(
      fontFamily: 'JetBrainsMono',
      fontSize: (base.fontSize ?? 15) - 1,
      backgroundColor: scheme.surfaceContainerHighest,
      color: scheme.onSurface,
    );
    final spans = <InlineSpan>[];
    var rest = source;
    while (rest.isNotEmpty) {
      final tick = rest.indexOf('`');
      final star = rest.indexOf('**');
      final next = _firstNonNegative(tick, star);
      if (next < 0) {
        spans.add(TextSpan(text: rest, style: base));
        break;
      }
      if (next > 0) spans.add(TextSpan(text: rest.substring(0, next), style: base));
      if (next == tick) {
        final end = rest.indexOf('`', tick + 1);
        if (end < 0) {
          spans.add(TextSpan(text: rest.substring(tick), style: base));
          break;
        }
        spans.add(TextSpan(text: rest.substring(tick + 1, end), style: codeStyle));
        rest = rest.substring(end + 1);
      } else {
        final end = rest.indexOf('**', star + 2);
        if (end < 0) {
          spans.add(TextSpan(text: rest.substring(star), style: base));
          break;
        }
        spans.add(TextSpan(
          text: rest.substring(star + 2, end),
          style: base.copyWith(fontWeight: FontWeight.w600),
        ));
        rest = rest.substring(end + 2);
      }
    }
    return spans;
  }

  static int _firstNonNegative(int a, int b) {
    if (a < 0) return b;
    if (b < 0) return a;
    return a < b ? a : b;
  }
}

class _Segment {
  const _Segment(this.text, this.isCode);

  final String text;
  final bool isCode;
}

class _CodeBlock extends StatelessWidget {
  const _CodeBlock(this.code);

  final String code;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.symmetric(vertical: 6),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: SelectableText(
        code,
        style: TextStyle(
          fontFamily: 'JetBrainsMono',
          fontSize: 12.5,
          height: 1.45,
          color: scheme.onSurface,
        ),
      ),
    );
  }
}
