import 'dart:async';

import 'package:flutter/material.dart';

import '../../offline/offline_channel.dart';
import 'offline_common.dart';

/// 检索索引页：后台索引进度、来源开关、后台策略、失败列表与重建/清空。
class OfflineIndexPage extends StatefulWidget {
  const OfflineIndexPage({super.key, this.channel});

  final OfflineChannel? channel;

  @override
  State<OfflineIndexPage> createState() => _OfflineIndexPageState();
}

class _OfflineIndexPageState extends State<OfflineIndexPage> {
  late final OfflineChannel _api = widget.channel ?? OfflineChannel();
  late final AppLifecycleListener _lifecycle;

  OfflineIndexStatus? _status;
  OfflineIndexPolicy _policy = OfflineIndexPolicy.defaults;
  bool _policyDirty = false;
  bool _loading = true;
  bool _refreshing = false;
  bool _busy = false;
  String? _loadError;
  Timer? _pollTimer;
  int _statusEpoch = 0;

  @override
  void initState() {
    super.initState();
    _lifecycle = AppLifecycleListener(onResume: () => unawaited(_load(silent: true)));
    unawaited(_load());
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    _lifecycle.dispose();
    super.dispose();
  }

  void _mergePolicy(OfflineIndexStatus status) {
    _policy = OfflineIndexPolicy(
      chargingOnly: status.chargingOnly ?? _policy.chargingOnly,
      lowBatteryPause: status.lowBatteryPause ?? _policy.lowBatteryPause,
      thermalPause: status.thermalPause ?? _policy.thermalPause,
      autoSync: status.autoSync ?? _policy.autoSync,
    );
  }

  void _applyStatus(OfflineIndexStatus status) {
    _status = status;
    _mergePolicy(status);
  }

  Future<void> _load({bool silent = false}) async {
    if (_refreshing) return;
    _refreshing = true;
    final epoch = _statusEpoch;
    if (!silent && mounted) {
      setState(() {
        _loading = true;
        _loadError = null;
      });
    }
    try {
      final status = await _api.indexStatus();
      if (!mounted || epoch != _statusEpoch) return;
      setState(() {
        _applyStatus(status);
        _loading = false;
        _loadError = null;
      });
      _syncPollTimer();
    } catch (error) {
      if (!mounted || epoch != _statusEpoch) return;
      if (!silent) {
        setState(() {
          _loading = false;
          _loadError = describeOfflineError(error);
        });
      }
    } finally {
      _refreshing = false;
    }
  }

  void _syncPollTimer() {
    final status = _status;
    if (status == null) {
      _pollTimer?.cancel();
      _pollTimer = null;
      return;
    }
    final waiting =
        status.state == 'waiting_model' ||
        status.state == 'permission_denied' ||
        status.waitReason != null ||
        status.sources.any((source) => source.state == 'waiting_model' || source.state == 'permission_denied');
    final active = !status.paused && (status.running || status.active || waiting);
    if (active) {
      _pollTimer ??= Timer.periodic(const Duration(seconds: 1), (_) => unawaited(_load(silent: true)));
    } else {
      _pollTimer?.cancel();
      _pollTimer = null;
    }
  }

  void _applyMutation(OfflineIndexStatus status) {
    _statusEpoch++;
    _applyStatus(status);
  }

  Future<void> _run(Future<OfflineIndexStatus> Function() action) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final status = await action();
      if (!mounted) return;
      setState(() => _applyMutation(status));
      _syncPollTimer();
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggleSource(OfflineIndexSource source, bool enabled) async {
    final status = _status;
    if (status == null || _busy) return;
    final enabledIds = <String>[
      for (final item in status.sources)
        if (item.id == source.id ? enabled : item.enabled) item.id,
    ];
    setState(() => _busy = true);
    try {
      final next = _policyDirty
          ? await _api.indexConfigure(
              enabledIds,
              chargingOnly: _policy.chargingOnly,
              lowBatteryPause: _policy.lowBatteryPause,
              thermalPause: _policy.thermalPause,
              autoSync: _policy.autoSync,
            )
          : await _api.indexConfigure(enabledIds);
      if (!mounted) return;
      setState(() => _applyMutation(next));
      _syncPollTimer();
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _togglePolicy(OfflineIndexPolicy next) async {
    final status = _status;
    if (status == null || _busy) return;
    final previous = _policy;
    setState(() {
      _policy = next;
      _policyDirty = true;
      _busy = true;
    });
    try {
      final updated = await _api.indexConfigure(
        status.enabledSourceIds,
        chargingOnly: next.chargingOnly,
        lowBatteryPause: next.lowBatteryPause,
        thermalPause: next.thermalPause,
        autoSync: next.autoSync,
      );
      if (!mounted) return;
      setState(() => _applyMutation(updated));
      _syncPollTimer();
    } catch (error) {
      if (!mounted) return;
      setState(() => _policy = previous);
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _confirmRebuild() async {
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: const Icon(Icons.restart_alt_rounded),
        title: const Text('重建索引？'),
        content: const Text('将清除现有向量并重新扫描已启用的来源，期间检索结果可能不完整。'),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: scheme.error, foregroundColor: scheme.onError),
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('重建'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    await _run(_api.indexRebuild);
  }

  Future<void> _confirmClear() async {
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: Icon(Icons.delete_sweep_outlined, color: scheme.error),
        title: const Text('清空索引？'),
        content: const Text('将清空全部本地向量索引，不会删除系统原件或通知历史。'),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: scheme.error, foregroundColor: scheme.onError),
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('清空'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    await _run(_api.indexClear);
  }

  Future<void> _showFailures() async {
    try {
      final failures = await _api.indexFailures();
      if (!mounted) return;
      final scheme = Theme.of(context).colorScheme;
      await showDialog<void>(
        context: context,
        builder: (dialogContext) => AlertDialog(
          title: const Text('索引失败'),
          content: SizedBox(
            width: double.maxFinite,
            child: failures.isEmpty
                ? const Text('没有记录到失败条目')
                : SingleChildScrollView(
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        for (final failure in failures)
                          Container(
                            margin: const EdgeInsets.only(bottom: 8),
                            padding: const EdgeInsets.all(10),
                            decoration: BoxDecoration(
                              color: scheme.surfaceContainerLow,
                              borderRadius: BorderRadius.circular(12),
                              border: Border.all(color: scheme.outlineVariant),
                            ),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  failure.message.isEmpty ? failure.reason : failure.message,
                                  style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600, height: 1.35),
                                ),
                                const SizedBox(height: 4),
                                Text(
                                  '${failure.source} · ${failure.sourceId}',
                                  style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  '${failure.reason}${failure.retryable ? ' · 可重试' : ''}',
                                  style: TextStyle(fontSize: 11.5, color: scheme.error),
                                ),
                                if (failure.occurredAt != null) ...[
                                  const SizedBox(height: 2),
                                  Text(
                                    _formatTime(failure.occurredAt!),
                                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                                  ),
                                ],
                              ],
                            ),
                          ),
                      ],
                    ),
                  ),
          ),
          actions: [TextButton(onPressed: () => Navigator.of(dialogContext).pop(), child: const Text('关闭'))],
        ),
      );
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    }
  }

  String _formatTime(int milliseconds) {
    final time = DateTime.fromMillisecondsSinceEpoch(milliseconds).toLocal();
    String two(int value) => value.toString().padLeft(2, '0');
    return '${time.year}-${two(time.month)}-${two(time.day)} ${two(time.hour)}:${two(time.minute)}';
  }

  String? _waitReasonText(OfflineIndexStatus status) {
    if (status.paused || status.running) return null;
    final raw = status.waitReason?.trim();
    final mapped = switch (raw) {
      'thermal' => '设备过热（温度过高），等待降温后继续索引',
      'low_battery' => '系统报告电量偏低，电量恢复后继续索引',
      'charging' => '等待连接电源充电后继续索引',
      'queued' => '已排队，等待开始建立索引',
      'foreground' => '正在优先处理前台查询，完成后继续索引',
      _ => null,
    };
    if (mapped != null) return mapped;
    if (raw != null && raw.isNotEmpty) return '等待条件满足后继续索引（$raw）';
    return switch (status.state) {
      'waiting_model' => '等待嵌入模型可用后继续索引',
      'permission_denied' => '缺少来源权限，授权后继续索引',
      _ when status.active => '后台任务已启动，等待执行条件满足后继续索引',
      _ => null,
    };
  }

  String _statusLabel(OfflineIndexStatus status) {
    if (status.paused) return '已暂停';
    final waitingWithReason = !status.running && (status.waitReason != null || status.active);
    return switch (status.state) {
      'running' => '运行中',
      'paused' => '已暂停',
      'idle' => waitingWithReason ? '等待中' : '空闲',
      'waiting_model' => '等待模型',
      'permission_denied' => '缺少权限',
      'error' => '错误',
      _ => status.running ? '运行中' : '未知状态',
    };
  }

  String _sourceStateLabel(String state) {
    return switch (state) {
      'idle' => '空闲',
      'ready' => '已就绪',
      'running' => '运行中',
      'paused' => '已暂停',
      'waiting_model' => '等待模型',
      'permission_denied' => '缺少权限',
      'error' => '错误',
      _ => '未知状态',
    };
  }

  Color _stateColor(BuildContext context, String state) {
    final scheme = Theme.of(context).colorScheme;
    return switch (state) {
      'error' => scheme.error,
      'paused' || 'waiting_model' || 'permission_denied' => scheme.tertiary,
      'running' || 'ready' => scheme.primary,
      _ => scheme.onSurfaceVariant,
    };
  }

  Widget _buildSummaryCard(BuildContext context, OfflineIndexStatus status) {
    final scheme = Theme.of(context).colorScheme;
    final paused = status.paused;
    final running = status.running;
    final waitReasonText = _waitReasonText(status);
    final scanning = running && status.total <= 0;
    final hasProgress = status.total > 0;
    final stateColor = _stateColor(context, paused || waitReasonText != null ? 'paused' : status.state);
    return Card(
      elevation: 0,
      margin: const EdgeInsets.only(bottom: 12),
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 14, 10),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    _statusLabel(status),
                    style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700, color: stateColor),
                  ),
                ),
                if (hasProgress)
                  Text(
                    formatPercent(status.progress),
                    style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
                  ),
              ],
            ),
            const SizedBox(height: 8),
            ClipRRect(
              borderRadius: BorderRadius.circular(999),
              child: LinearProgressIndicator(
                value: scanning ? null : (hasProgress ? status.progress : 0.0),
                minHeight: 8,
              ),
            ),
            if (waitReasonText != null) ...[
              const SizedBox(height: 8),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
                decoration: BoxDecoration(
                  color: scheme.tertiary.withValues(alpha: 0.10),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Padding(
                      padding: const EdgeInsets.only(top: 1),
                      child: Icon(Icons.hourglass_top_rounded, size: 15, color: scheme.tertiary),
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        waitReasonText,
                        style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: scheme.tertiary),
                      ),
                    ),
                  ],
                ),
              ),
            ],
            const SizedBox(height: 8),
            Row(
              children: [
                Expanded(
                  child: Text(
                    hasProgress
                        ? '已建立 ${status.completed} / ${status.total}'
                        : scanning
                        ? '扫描中'
                        : waitReasonText != null
                        ? '等待建立索引'
                        : paused
                        ? '已暂停索引'
                        : '尚未建立索引',
                    style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant, fontWeight: FontWeight.w600),
                  ),
                ),
                if (status.failedCount > 0)
                  Text(
                    '失败 ${status.failedCount}',
                    style: TextStyle(fontSize: 12, color: scheme.error, fontWeight: FontWeight.w600),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                if (paused)
                  FilledButton.tonal(
                    onPressed: _busy ? null : () => unawaited(_run(_api.indexResume)),
                    style: _compactButtonStyle,
                    child: const Text('继续'),
                  )
                else if (running) ...[
                  OutlinedButton(
                    onPressed: _busy ? null : () => unawaited(_run(_api.indexPause)),
                    style: _compactButtonStyle,
                    child: const Text('暂停'),
                  ),
                  OutlinedButton(
                    onPressed: _busy ? null : () => unawaited(_run(_api.indexSync)),
                    style: _compactButtonStyle,
                    child: const Text('同步'),
                  ),
                ] else
                  FilledButton(
                    onPressed: _busy ? null : () => unawaited(_run(_api.indexSync)),
                    style: _compactButtonStyle,
                    child: const Text('立即建立索引'),
                  ),
                OutlinedButton(
                  onPressed: _busy ? null : () => unawaited(_confirmRebuild()),
                  style: _compactButtonStyle,
                  child: const Text('重建'),
                ),
                OutlinedButton(
                  onPressed: _busy ? null : () => unawaited(_confirmClear()),
                  style: _compactButtonStyle.merge(OutlinedButton.styleFrom(foregroundColor: scheme.error)),
                  child: const Text('清空'),
                ),
                TextButton(
                  onPressed: () => unawaited(_showFailures()),
                  style: _compactButtonStyle,
                  child: Text('查看失败 (${status.failedCount})'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  static final ButtonStyle _compactButtonStyle = ButtonStyle(
    visualDensity: VisualDensity.compact,
    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
    padding: const WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: 12)),
    minimumSize: const WidgetStatePropertyAll(Size(0, 36)),
    textStyle: const WidgetStatePropertyAll(TextStyle(fontSize: 13, fontWeight: FontWeight.w600)),
  );

  Widget _buildPolicyCard(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    Widget row(String title, String subtitle, bool value, ValueChanged<bool> onChanged) {
      return SwitchListTile(
        contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 0),
        title: Text(title, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
        subtitle: Text(subtitle, style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
        value: value,
        onChanged: _busy ? null : onChanged,
      );
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 4, 4, 8),
          child: Text(
            '后台策略',
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              color: scheme.onSurfaceVariant,
              letterSpacing: 0.4,
            ),
          ),
        ),
        Card(
          elevation: 0,
          margin: const EdgeInsets.only(bottom: 12),
          color: scheme.surfaceContainerLow,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(16),
            side: BorderSide(color: scheme.outlineVariant),
          ),
          clipBehavior: Clip.antiAlias,
          child: Column(
            children: [
              row(
                '仅充电时索引',
                '未连接电源时暂不进行后台建库',
                _policy.chargingOnly,
                (value) => unawaited(_togglePolicy(_policy.copyWith(chargingOnly: value))),
              ),
              const Divider(height: 1),
              row(
                '低电量时暂停',
                '电量过低时自动暂停后台任务',
                _policy.lowBatteryPause,
                (value) => unawaited(_togglePolicy(_policy.copyWith(lowBatteryPause: value))),
              ),
              const Divider(height: 1),
              row(
                '过热时暂停',
                '设备温度过高时暂停，降温后继续',
                _policy.thermalPause,
                (value) => unawaited(_togglePolicy(_policy.copyWith(thermalPause: value))),
              ),
              const Divider(height: 1),
              row(
                '自动同步',
                '有新内容时在后台自动增量索引',
                _policy.autoSync,
                (value) => unawaited(_togglePolicy(_policy.copyWith(autoSync: value))),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildSourceCard(BuildContext context, OfflineIndexSource source) {
    final scheme = Theme.of(context).colorScheme;
    return Card(
      key: ValueKey('offline_index_source_${source.id}'),
      elevation: 0,
      margin: const EdgeInsets.only(bottom: 8),
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 8, 6, 10),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              source.name,
                              style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w700),
                            ),
                          ),
                          const SizedBox(width: 6),
                          OfflineStatusBadge(
                            label: _sourceStateLabel(source.state),
                            color: _stateColor(context, source.state),
                          ),
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        source.total > 0
                            ? '已建立 ${source.completed} / ${source.total} · ${formatPercent(source.progress)}'
                            : '尚未建立 · ${formatPercent(source.progress)}',
                        style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                      ),
                    ],
                  ),
                ),
                Switch(
                  value: source.enabled,
                  onChanged: _busy ? null : (value) => unawaited(_toggleSource(source, value)),
                ),
              ],
            ),
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  ClipRRect(
                    borderRadius: BorderRadius.circular(999),
                    child: LinearProgressIndicator(
                      value: source.progress,
                      minHeight: 4,
                      backgroundColor: scheme.surfaceContainerHighest,
                    ),
                  ),
                  if (source.failed > 0) ...[
                    const SizedBox(height: 4),
                    Text(
                      '失败 ${source.failed}',
                      style: TextStyle(fontSize: 11, color: scheme.error, fontWeight: FontWeight.w600),
                    ),
                  ],
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final status = _status;
    return OfflinePageScaffold(
      title: '索引',
      onRefresh: () => unawaited(_load()),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(14, 10, 14, 26),
        children: [
          if (_loadError != null) OfflineErrorBanner(message: _loadError!, onRetry: () => unawaited(_load())),
          if (_loading && status == null)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else ...[
            if (status != null) _buildSummaryCard(context, status),
            _buildPolicyCard(context),
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 4, 4, 8),
              child: Text(
                '来源',
                style: TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                  color: scheme.onSurfaceVariant,
                  letterSpacing: 0.4,
                ),
              ),
            ),
            if (status != null)
              for (final source in status.sources) _buildSourceCard(context, source),
          ],
        ],
      ),
    );
  }
}
