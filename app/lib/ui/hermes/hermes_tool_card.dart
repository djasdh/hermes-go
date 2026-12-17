import 'package:flutter/material.dart';

import '../theme/theme.dart';

/// 取预览文本：优先 [preview] 的非空值，否则回退 [detail]；取首行并压缩连续空白。
String _toolCardPreview(String? preview, String? detail) {
  final String? source = (preview != null && preview.trim().isNotEmpty) ? preview : detail;
  if (source == null) return '';
  final trimmed = source.trim();
  if (trimmed.isEmpty) return '';
  final firstLine = trimmed.split('\n').first.trim();
  return firstLine.replaceAll(RegExp(r'\s+'), ' ');
}

/// 可折叠的工具调用卡片。
///
/// - 卡片外层使用与聊天气泡一致的 [GlassSurface] 玻璃卡片；
/// - header 常驻并可点击切换展开 / 收起，默认折叠（[initiallyExpanded]）；
/// - 仅展开时显示 [detail]，运行中 / 失败 / 完成各有对应状态图标；
/// - 展开状态由组件自身维护，后续属性更新不会重置用户手动切换的结果。
class HermesToolCard extends StatefulWidget {
  const HermesToolCard({
    super.key,
    required this.toolName,
    this.detail,
    this.running = false,
    this.failed = false,
    this.initiallyExpanded = false,
    this.expanded,
    this.onExpandedChanged,
    this.preview,
    this.showPreview = true,
  });

  /// 工具名称。
  final String toolName;

  /// 工具参数 / 结果详情。
  final String? detail;

  /// 工具是否正在运行。
  final bool running;

  /// 工具是否执行失败。
  final bool failed;

  /// 初始是否展开；默认 `false`：折叠，只显示 header。
  final bool initiallyExpanded;

  /// 受控展开状态；非 null 时由父组件决定展开 / 收起（例如一键折叠全部）。
  final bool? expanded;

  /// 受控模式下用户点击 header 时回调目标状态。
  final ValueChanged<bool>? onExpandedChanged;

  /// 折叠态单行预览；为空时回退到 [detail] 的首行。
  final String? preview;

  /// 折叠态是否在 header 中显示单行预览。
  final bool showPreview;

  @override
  State<HermesToolCard> createState() => _HermesToolCardState();
}

class _HermesToolCardState extends State<HermesToolCard> {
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
    final detail = widget.detail;
    final hasDetail = detail != null && detail.trim().isNotEmpty;
    final expanded = widget.expanded ?? _expanded;
    final actionLabel = expanded ? '收起工具详情' : '展开工具详情';
    final preview = widget.showPreview ? _toolCardPreview(widget.preview, detail) : '';
    final showPreview = !expanded && preview.isNotEmpty;

    final IconData statusIcon;
    final Color statusColor;
    if (widget.running) {
      statusIcon = Icons.build_circle_outlined;
      statusColor = scheme.primary;
    } else if (widget.failed) {
      statusIcon = Icons.error_outline_rounded;
      statusColor = colors.danger;
    } else {
      statusIcon = Icons.check_circle_outline_rounded;
      statusColor = colors.success;
    }

    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(16),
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
                  borderRadius: BorderRadius.circular(16),
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 44),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                      child: LayoutBuilder(
                        builder: (context, constraints) {
                          final maxNameWidth = constraints.maxWidth.isFinite
                              ? constraints.maxWidth * 0.45
                              : 200.0;
                          return Row(
                            children: [
                              Icon(statusIcon, size: 18, color: statusColor),
                              const SizedBox(width: 8),
                              ConstrainedBox(
                                constraints: BoxConstraints(maxWidth: maxNameWidth),
                                child: Text(
                                  widget.toolName,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    fontSize: 13,
                                    fontWeight: FontWeight.w600,
                                    height: 1.25,
                                    color: scheme.onSurface,
                                  ),
                                ),
                              ),
                              Expanded(
                                child: showPreview
                                    ? Padding(
                                        padding: const EdgeInsets.only(left: 8),
                                        child: Text(
                                          preview,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            fontSize: 13,
                                            height: 1.25,
                                            color: scheme.onSurfaceVariant.withValues(alpha: 0.78),
                                          ),
                                        ),
                                      )
                                    : const SizedBox.shrink(),
                              ),
                              if (widget.running) ...[
                                const SizedBox(width: 8),
                                SizedBox(
                                  width: 14,
                                  height: 14,
                                  child: CircularProgressIndicator(strokeWidth: 2, color: scheme.primary),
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
                          );
                        },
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
                      child: hasDetail
                          ? SelectableText(
                              detail,
                              style: AppType.mono(size: 12, height: 1.45, color: scheme.onSurfaceVariant),
                            )
                          : Text('没有可显示的详情', style: TextStyle(fontSize: 12, height: 1.4, color: colors.textTertiary)),
                    )
                  : const SizedBox(width: double.infinity, height: 0),
            ),
          ],
        ),
      ),
    );
  }
}
