import 'package:flutter/material.dart';

import '../theme/theme.dart';
import 'hermes_theme.dart';

/// 可折叠的思考过程面板。
///
/// - header 常驻，点击切换展开 / 收起；
/// - 默认展开（[initiallyExpanded]），仅初始化时生效，后续文本更新不会重置
///   用户手动折叠的状态；
/// - 折叠状态完全由组件自身维护，不依赖外部数据层。
class HermesThinkingPanel extends StatefulWidget {
  const HermesThinkingPanel({
    super.key,
    required this.text,
    this.active = false,
    this.elapsed,
    this.tokensPerSecond,
    this.initiallyExpanded = true,
  });

  /// 思考内容（可能为空字符串）。
  final String text;

  /// 正在思考中（回合进行中）。
  final bool active;

  /// 已用时间，例如 `0:04`。
  final Duration? elapsed;

  /// 生成速度，例如 `23.5`。
  final double? tokensPerSecond;

  /// 初始是否展开；默认 `true`：展开显示思考内容。
  final bool initiallyExpanded;

  @override
  State<HermesThinkingPanel> createState() => _HermesThinkingPanelState();
}

class _HermesThinkingPanelState extends State<HermesThinkingPanel> {
  late bool _expanded;

  @override
  void initState() {
    super.initState();
    _expanded = widget.initiallyExpanded;
  }

  void _toggle() {
    setState(() => _expanded = !_expanded);
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final active = widget.active;
    final hasText = widget.text.trim().isNotEmpty;
    final title = active ? '正在思考' : 'Thought';
    final actionLabel = _expanded ? '收起思考过程' : '展开思考过程';
    final tokens = widget.tokensPerSecond;
    final showTokens = tokens != null && tokens.isFinite && tokens > 0;
    final borderRadius = BorderRadius.circular(14);

    return Container(
      clipBehavior: Clip.antiAlias,
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.45),
        borderRadius: borderRadius,
      ),
      child: Material(
        type: MaterialType.transparency,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Semantics(
              button: true,
              expanded: _expanded,
              label: actionLabel,
              child: Tooltip(
                message: actionLabel,
                excludeFromSemantics: true,
                child: InkWell(
                  onTap: _toggle,
                  borderRadius: borderRadius,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 42),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                      child: Row(
                        children: [
                          Icon(
                            active ? Icons.psychology_outlined : Icons.auto_awesome_rounded,
                            size: 17,
                            color: scheme.primary,
                          ),
                          const SizedBox(width: 8),
                          if (active) ...[
                            SizedBox(
                              width: 12,
                              height: 12,
                              child: CircularProgressIndicator(strokeWidth: 1.8, color: scheme.primary),
                            ),
                            const SizedBox(width: 7),
                          ],
                          Expanded(
                            child: Text(
                              title,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w600,
                                height: 1.2,
                                color: scheme.onSurfaceVariant,
                              ),
                            ),
                          ),
                          if (widget.elapsed != null) ...[
                            const SizedBox(width: 8),
                            Text(
                              formatTurnElapsed(widget.elapsed!),
                              style: TextStyle(
                                fontSize: 12,
                                height: 1.2,
                                color: colors.textTertiary,
                                fontFeatures: const [FontFeature.tabularFigures()],
                              ),
                            ),
                          ],
                          if (showTokens) ...[
                            const SizedBox(width: 8),
                            Text(
                              '${tokens.toStringAsFixed(1)} tok/s',
                              style: TextStyle(
                                fontSize: 12,
                                height: 1.2,
                                color: colors.textTertiary,
                                fontFeatures: const [FontFeature.tabularFigures()],
                              ),
                            ),
                          ],
                          const SizedBox(width: 4),
                          AnimatedRotation(
                            turns: _expanded ? 0.5 : 0,
                            duration: const Duration(milliseconds: 180),
                            curve: Curves.easeOutCubic,
                            child: Icon(Icons.expand_more_rounded, size: 18, color: scheme.onSurfaceVariant),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
            AnimatedSize(
              duration: const Duration(milliseconds: 180),
              curve: Curves.easeOutCubic,
              alignment: Alignment.topCenter,
              child: _expanded
                  ? Padding(
                      padding: const EdgeInsets.fromLTRB(12, 0, 12, 12),
                      child: Container(
                        padding: const EdgeInsets.only(left: 10),
                        decoration: BoxDecoration(
                          border: Border(left: BorderSide(color: scheme.primary.withValues(alpha: 0.55), width: 2)),
                        ),
                        child: hasText
                            ? SelectableText(
                                widget.text,
                                style: TextStyle(fontSize: 13, height: 1.55, color: scheme.onSurfaceVariant),
                              )
                            : Padding(
                                padding: const EdgeInsets.symmetric(vertical: 2),
                                child: Text(
                                  active ? '思考中…' : '暂无思考内容',
                                  style: TextStyle(fontSize: 13, height: 1.4, color: colors.textTertiary),
                                ),
                              ),
                      ),
                    )
                  : const SizedBox(width: double.infinity, height: 0),
            ),
          ],
        ),
      ),
    );
  }
}
