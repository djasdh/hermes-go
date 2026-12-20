import 'package:flutter/material.dart';

import '../theme/theme.dart';

/// 一轮回复中的一个过程步骤：思考或工具调用。
class HermesProcessStep {
  const HermesProcessStep.thought({this.active = false})
    : isThought = true,
      toolName = null,
      running = false,
      failed = false;

  const HermesProcessStep.tool({
    required this.toolName,
    this.running = false,
    this.failed = false,
  }) : isThought = false,
       active = false;

  final bool isThought;

  /// 思考是否正在进行中。
  final bool active;

  final String? toolName;
  final bool running;
  final bool failed;
}

/// 根据工具名选择摘要行中显示的小图标。
IconData hermesToolIcon(String? toolName) {
  final name = (toolName ?? '').toLowerCase();
  if (name.contains('terminal') ||
      name.contains('shell') ||
      name.contains('bash') ||
      name.contains('exec') ||
      name.contains('command') ||
      name.contains('run')) {
    return Icons.terminal_rounded;
  }
  if (name.contains('python') ||
      name.contains('code') ||
      name.contains('script')) {
    return Icons.code_rounded;
  }
  if (name.contains('web') ||
      name.contains('browser') ||
      name.contains('fetch') ||
      name.contains('http') ||
      name.contains('url')) {
    return Icons.language_rounded;
  }
  if (name.contains('search') ||
      name.contains('grep') ||
      name.contains('find') ||
      name.contains('query')) {
    return Icons.search_rounded;
  }
  if (name.contains('image') ||
      name.contains('photo') ||
      name.contains('vision') ||
      name.contains('screenshot')) {
    return Icons.image_outlined;
  }
  if (name.contains('file') ||
      name.contains('read') ||
      name.contains('write') ||
      name.contains('edit') ||
      name.contains('patch')) {
    return Icons.description_outlined;
  }
  if (name.contains('memory') ||
      name.contains('remember') ||
      name.contains('skill') ||
      name.contains('todo') ||
      name.contains('plan')) {
    return Icons.psychology_alt_outlined;
  }
  return Icons.build_circle_outlined;
}

/// 回合过程摘要行：把思考与工具调用合并成一行。
///
/// 折叠时只占一行，用一串小图标表示本回合经历过的思考 / 工具步骤；点击后由父组件
/// 展开原有的思考面板与工具卡片，再次点击即最小化。
class HermesProcessSummary extends StatelessWidget {
  const HermesProcessSummary({
    super.key,
    required this.steps,
    required this.label,
    required this.expanded,
    required this.onToggle,
    this.running = false,
  });

  final List<HermesProcessStep> steps;
  final String label;
  final bool expanded;
  final bool running;
  final VoidCallback onToggle;

  /// 折叠行最多直接显示的图标数量，超出部分用 `+N` 表示。
  static const int maxVisibleIcons = 5;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final visible = steps.take(maxVisibleIcons).toList(growable: false);
    final overflow = steps.length - visible.length;
    final active = running || steps.any((step) => step.running || step.active);
    final action = expanded ? '最小化思考与工具调用' : '展开思考与工具调用';
    final radius = BorderRadius.circular(14);

    return Semantics(
      button: true,
      expanded: expanded,
      label: action,
      child: Tooltip(
        message: action,
        excludeFromSemantics: true,
        child: GlassSurface(
          key: const ValueKey('hermes-process-summary'),
          tier: GlassTier.card,
          borderRadius: radius,
          padding: EdgeInsets.zero,
          child: Material(
            type: MaterialType.transparency,
            child: InkWell(
              key: const ValueKey('hermes-process-summary-toggle'),
              onTap: onToggle,
              borderRadius: radius,
              child: ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 36),
                child: Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 7,
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      for (var i = 0; i < visible.length; i++) ...[
                        if (i > 0) const SizedBox(width: 5),
                        _StepIcon(
                          key: ValueKey('hermes-process-step-$i'),
                          step: visible[i],
                          scheme: scheme,
                          colors: colors,
                        ),
                      ],
                      if (overflow > 0) ...[
                        const SizedBox(width: 5),
                        Text(
                          '+$overflow',
                          style: TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            height: 1.2,
                            color: scheme.onSurfaceVariant,
                          ),
                        ),
                      ],
                      const SizedBox(width: 8),
                      Flexible(
                        child: Text(
                          label,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppType.mono(
                            size: 12,
                            color: scheme.onSurfaceVariant.withValues(
                              alpha: 0.9,
                            ),
                            height: 1.2,
                          ),
                        ),
                      ),
                      if (active) ...[
                        const SizedBox(width: 7),
                        SizedBox(
                          width: 11,
                          height: 11,
                          child: CircularProgressIndicator(
                            strokeWidth: 1.6,
                            color: scheme.primary,
                          ),
                        ),
                      ],
                      const SizedBox(width: 5),
                      Icon(
                        expanded
                            ? Icons.minimize_rounded
                            : Icons.expand_more_rounded,
                        size: 17,
                        color: scheme.onSurfaceVariant,
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _StepIcon extends StatelessWidget {
  const _StepIcon({
    super.key,
    required this.step,
    required this.scheme,
    required this.colors,
  });

  final HermesProcessStep step;
  final ColorScheme scheme;
  final AppColors colors;

  @override
  Widget build(BuildContext context) {
    final IconData icon;
    final Color color;
    if (step.isThought) {
      icon = step.active
          ? Icons.psychology_outlined
          : Icons.auto_awesome_rounded;
      color = step.active
          ? scheme.primary
          : scheme.primary.withValues(alpha: 0.78);
    } else if (step.failed) {
      icon = Icons.error_outline_rounded;
      color = colors.danger;
    } else if (step.running) {
      icon = hermesToolIcon(step.toolName);
      color = scheme.primary;
    } else {
      icon = hermesToolIcon(step.toolName);
      color = colors.success;
    }
    return Icon(icon, size: 15, color: color);
  }
}
