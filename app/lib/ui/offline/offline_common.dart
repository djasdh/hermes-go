import 'package:flutter/material.dart';

import '../../offline/offline_channel.dart';

/// Binary byte formatting used by model sizes, transfer speed and storage rows.
/// Whole units keep one decimal (e.g. `1.0 GB`, `32.0 MB`, `0 B`) so sizes stay
/// stable and comparable across the offline pages.
String formatBytes(num bytes) {
  if (bytes.isNaN || bytes <= 0) return '0 B';
  const units = <String>['B', 'KB', 'MB', 'GB', 'TB'];
  var value = bytes.toDouble();
  var unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  if (unit == 0) return '${value.round()} ${units[unit]}';
  if (value >= 100) return '${value.toStringAsFixed(0)} ${units[unit]}';
  return '${value.toStringAsFixed(1)} ${units[unit]}';
}

String formatTransferSpeed(double bytesPerSecond) {
  if (bytesPerSecond <= 0) return '0 B/s';
  return '${formatBytes(bytesPerSecond.round())}/s';
}

String formatPercent(double progress) {
  final clamped = progress.isNaN ? 0.0 : progress.clamp(0.0, 1.0).toDouble();
  return '${(clamped * 100).round()}%';
}

String formatMetric(num? value, {String unit = ''}) {
  if (value == null || value.isNaN) return '—';
  final text = value is int
      ? '$value'
      : value == value.roundToDouble()
      ? value.toInt().toString()
      : value.toString();
  return unit.isEmpty ? text : '$text $unit';
}

String describeOfflineError(Object error) {
  if (error is OfflineException) return error.displayMessage;
  return error.toString();
}

void showOfflineSnackBar(BuildContext context, String message, {bool error = false}) {
  final messenger = ScaffoldMessenger.maybeOf(context);
  if (messenger == null) return;
  final scheme = Theme.of(context).colorScheme;
  messenger
    ..hideCurrentSnackBar()
    ..showSnackBar(
      SnackBar(
        content: Text(message, style: TextStyle(color: error ? scheme.onError : null)),
        backgroundColor: error ? scheme.error : null,
      ),
    );
}

class OfflineErrorBanner extends StatelessWidget {
  const OfflineErrorBanner({super.key, required this.message, this.onRetry});

  final String message;
  final VoidCallback? onRetry;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.fromLTRB(12, 10, 8, 10),
      decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(14)),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 1),
            child: Icon(Icons.error_outline_rounded, size: 18, color: scheme.onErrorContainer),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(message, style: TextStyle(color: scheme.onErrorContainer, fontSize: 12.5, height: 1.4)),
          ),
          if (onRetry != null)
            TextButton(
              onPressed: onRetry,
              style: TextButton.styleFrom(
                foregroundColor: scheme.onErrorContainer,
                visualDensity: VisualDensity.compact,
                padding: const EdgeInsets.symmetric(horizontal: 8),
              ),
              child: const Text('重试'),
            ),
        ],
      ),
    );
  }
}

class OfflineStatusBadge extends StatelessWidget {
  const OfflineStatusBadge({super.key, required this.label, required this.color, this.background});

  final String label;
  final Color color;
  final Color? background;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
      decoration: BoxDecoration(
        color: background ?? color.withValues(alpha: 0.12),
        borderRadius: BorderRadius.circular(999),
      ),
      child: Text(
        label,
        style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: color, height: 1.15),
      ),
    );
  }
}

class OfflinePageScaffold extends StatelessWidget {
  const OfflinePageScaffold({super.key, required this.title, required this.body, this.actions, this.onRefresh});

  final String title;
  final Widget body;
  final List<Widget>? actions;
  final VoidCallback? onRefresh;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text(title),
        actions: [
          ...?actions,
          if (onRefresh != null)
            IconButton(tooltip: '刷新', onPressed: onRefresh, icon: const Icon(Icons.refresh_rounded)),
        ],
      ),
      body: SafeArea(top: false, child: body),
    );
  }
}
