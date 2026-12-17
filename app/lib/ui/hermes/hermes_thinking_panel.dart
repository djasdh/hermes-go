import 'package:flutter/material.dart';

import '../theme/theme.dart';
import 'hermes_theme.dart';

/// 思考面板的默认展开规则：
/// - 开启「思考框默认隐藏」时一律默认折叠；
/// - 正在生成的当前思考默认展开；
/// - 同一回合每 [batchSize] 轮思考为一批（默认 3），新一批开始时自动折叠之前
///   批次的思考，始终只默认展开最近的至多 [batchSize] 轮；
/// - [batchSize] <= 0 时不做自动折叠。
bool defaultThinkingExpanded({
  required int ordinal,
  required int count,
  required bool active,
  bool collapseByDefault = false,
  int batchSize = 3,
}) {
  if (collapseByDefault) return false;
  if (active) return true;
  if (batchSize <= 0) return true;
  if (count <= 0 || ordinal <= 0) return true;
  final currentBatch = (count - 1) ~/ batchSize;
  final myBatch = (ordinal - 1) ~/ batchSize;
  return myBatch == currentBatch;
}

/// 取文本首行并把连续空白压缩为单个空格，用于折叠态单行预览。
String _collapsePreview(String text) {
  final trimmed = text.trim();
  if (trimmed.isEmpty) return '';
  final firstLine = trimmed.split('\n').first.trim();
  return firstLine.replaceAll(RegExp(r'\s+'), ' ');
}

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
    this.expanded,
    this.onExpandedChanged,
    this.showPreview = true,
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

  /// 受控展开状态；非 null 时由父组件决定展开 / 收起（例如批量折叠）。
  final bool? expanded;

  /// 受控模式下用户点击 header 时回调目标状态。
  final ValueChanged<bool>? onExpandedChanged;

  /// 折叠态是否在 header 中显示首行单行预览。
  final bool showPreview;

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
    if (widget.expanded != null) {
      widget.onExpandedChanged?.call(!widget.expanded!);
      return;
    }
    setState(() => _expanded = !_expanded);
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final active = widget.active;
    final hasText = widget.text.trim().isNotEmpty;
    final expanded = widget.expanded ?? _expanded;
    final title = active ? 'Thinking' : 'Thought';
    final actionLabel = expanded ? '收起思考过程' : '展开思考过程';
    final tokens = widget.tokensPerSecond;
    final showTokens = tokens != null && tokens.isFinite && tokens > 0;
    final preview = widget.showPreview ? _collapsePreview(widget.text) : '';
    final showPreview = !expanded && preview.isNotEmpty;
    final borderRadius = BorderRadius.circular(16);

    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: borderRadius,
      padding: EdgeInsets.zero,
      child: Material(
        type: MaterialType.transparency,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Semantics(
              button: true,
              expanded: expanded,
              label: actionLabel,
              child: Tooltip(
                message: actionLabel,
                excludeFromSemantics: true,
                child: InkWell(
                  onTap: _toggle,
                  borderRadius: borderRadius,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 44),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                      child: Row(
                        children: [
                          Icon(
                            active ? Icons.psychology_outlined : Icons.auto_awesome_rounded,
                            size: 18,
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
                          Text(
                            title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 13,
                              fontWeight: FontWeight.w600,
                              height: 1.2,
                              color: scheme.onSurface,
                            ),
                          ),
                          if (showPreview) ...[
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                preview,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  fontSize: 13,
                                  height: 1.2,
                                  color: scheme.onSurfaceVariant.withValues(alpha: 0.78),
                                ),
                              ),
                            ),
                          ] else
                            const Spacer(),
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
                            turns: expanded ? 0.5 : 0,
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
              child: expanded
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
