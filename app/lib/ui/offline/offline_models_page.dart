import 'dart:async';

import 'package:flutter/material.dart';

import '../../offline/offline_channel.dart';
import 'offline_common.dart';

/// 离线模型管理页：列表、下载/暂停/继续/取消、导入、详情、测试、校验、卸载与删除。
class OfflineModelsPage extends StatefulWidget {
  const OfflineModelsPage({super.key, this.channel});

  final OfflineChannel? channel;

  @override
  State<OfflineModelsPage> createState() => _OfflineModelsPageState();
}

class _OfflineModelsPageState extends State<OfflineModelsPage> {
  late final OfflineChannel _api = widget.channel ?? OfflineChannel();
  final TextEditingController _downloadUrl = TextEditingController();
  late final AppLifecycleListener _lifecycle;

  List<OfflineModel> _models = const [];
  final Map<String, OfflineModelTestResult> _testResults = {};
  final Set<String> _busy = {};
  bool _loading = true;
  String? _loadError;
  Timer? _pollTimer;
  bool _refreshing = false;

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
    _downloadUrl.dispose();
    super.dispose();
  }

  Future<void> _load({bool silent = false}) async {
    if (_refreshing) return;
    _refreshing = true;
    if (!silent && mounted) {
      setState(() {
        _loading = true;
        _loadError = null;
      });
    }
    try {
      final models = await _api.listModels();
      if (!mounted) return;
      setState(() {
        _models = models;
        _loading = false;
        _loadError = null;
      });
      _syncPollTimer();
    } catch (error) {
      if (!mounted) return;
      final message = describeOfflineError(error);
      if (silent) {
        // Keep the last snapshot visible during a failed background refresh.
        _syncPollTimer();
      } else {
        setState(() {
          _loading = false;
          _loadError = message;
        });
      }
    } finally {
      _refreshing = false;
    }
  }

  void _syncPollTimer() {
    final active = _models.any((model) => model.downloading);
    if (active) {
      _pollTimer ??= Timer.periodic(const Duration(milliseconds: 1500), (_) => unawaited(_load(silent: true)));
    } else {
      _pollTimer?.cancel();
      _pollTimer = null;
    }
  }

  void _replaceModel(OfflineModel updated) {
    final index = _models.indexWhere((model) => model.id == updated.id);
    setState(() {
      if (index < 0) {
        _models = [..._models, updated];
      } else {
        _models = [..._models]..[index] = updated;
      }
    });
    _syncPollTimer();
  }

  Future<void> _perform(String id, Future<OfflineModel> Function() action, {String? success}) async {
    if (_busy.contains(id)) return;
    setState(() => _busy.add(id));
    try {
      final updated = await action();
      if (!mounted) return;
      _replaceModel(updated);
      if (updated.status == 'error' && updated.errorMessage != null) {
        showOfflineSnackBar(context, updated.errorMessage!, error: true);
      } else if (success != null) {
        showOfflineSnackBar(context, success);
      }
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(id));
    }
  }

  Future<void> _download(OfflineModel model) async {
    final url = _downloadUrl.text.trim();
    await _perform(model.id, () => _api.downloadModel(model.id, url: url.isEmpty ? null : url));
  }

  Future<void> _showDetails(OfflineModel model) async {
    if (_busy.contains(model.id)) return;
    setState(() => _busy.add(model.id));
    try {
      final detail = await _api.modelInfo(model.id);
      if (!mounted) return;
      _replaceModel(detail);
      await showDialog<void>(
        context: context,
        builder: (dialogContext) {
          final scheme = Theme.of(dialogContext).colorScheme;
          return AlertDialog(
            title: const Text('模型详情'),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(detail.name, style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w700)),
                  const SizedBox(height: 10),
                  _detailLine(dialogContext, '标识', detail.id),
                  _detailLine(dialogContext, '版本', detail.version),
                  _detailLine(dialogContext, '状态', _statusLabel(detail)),
                  _detailLine(dialogContext, '后端', detail.backend),
                  _detailLine(dialogContext, '大小', formatBytes(detail.sizeBytes)),
                  _detailLine(dialogContext, '已下载', formatBytes(detail.downloadedBytes)),
                  _detailLine(dialogContext, '已安装', detail.installed ? '是' : '否', color: scheme.onSurface),
                  _detailLine(dialogContext, '已加载', detail.loaded ? '是' : '否', color: scheme.onSurface),
                  if (detail.errorMessage != null) ...[
                    const SizedBox(height: 8),
                    Text(detail.errorMessage!, style: TextStyle(color: scheme.error, fontSize: 12.5)),
                  ],
                ],
              ),
            ),
            actions: [TextButton(onPressed: () => Navigator.of(dialogContext).pop(), child: const Text('关闭'))],
          );
        },
      );
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(model.id));
    }
  }

  Widget _detailLine(BuildContext context, String label, String value, {Color? color}) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 56,
            child: Text(label, style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant)),
          ),
          Expanded(
            child: Text(
              value.isEmpty ? '—' : value,
              style: TextStyle(fontSize: 12.5, color: color ?? scheme.onSurface),
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _test(OfflineModel model) async {
    if (_busy.contains(model.id)) return;
    setState(() => _busy.add(model.id));
    try {
      final result = await _api.testModel(model.id);
      if (!mounted) return;
      setState(() => _testResults[model.id] = result);
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(model.id));
    }
  }

  Future<void> _confirmDelete(OfflineModel model) async {
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: Icon(Icons.delete_outline_rounded, color: scheme.error),
        title: const Text('删除模型？'),
        content: Text('将删除「${model.name}」的本地模型文件，此操作无法撤销。'),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: scheme.error, foregroundColor: scheme.onError),
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('删除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    setState(() => _testResults.remove(model.id));
    await _perform(model.id, () => _api.deleteModel(model.id), success: '已删除模型「${model.name}」');
  }

  String _statusLabel(OfflineModel model) {
    return switch (model.status) {
      'ready' => '已就绪',
      'not_installed' => '未安装',
      'downloading' => '下载中',
      'paused' => '已暂停',
      'verifying' => '校验中',
      'importing' => '导入中',
      'error' => '错误',
      _ => model.status,
    };
  }

  Color _statusColor(BuildContext context, OfflineModel model) {
    final scheme = Theme.of(context).colorScheme;
    return switch (model.status) {
      'ready' => scheme.primary,
      'downloading' => scheme.primary,
      'paused' => scheme.tertiary,
      'error' => scheme.error,
      _ => scheme.onSurfaceVariant,
    };
  }

  List<Widget> _actionsFor(BuildContext context, OfflineModel model) {
    final busy = _busy.contains(model.id);
    final children = <Widget>[];
    void add(String label, VoidCallback onTap, {bool danger = false, bool primary = false}) {
      final color = danger ? Theme.of(context).colorScheme.error : null;
      children.add(
        TextButton(
          onPressed: busy ? null : onTap,
          style: TextButton.styleFrom(
            foregroundColor: color,
            padding: const EdgeInsets.symmetric(horizontal: 8),
            minimumSize: const Size(0, 36),
            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            visualDensity: VisualDensity.compact,
            textStyle: TextStyle(fontWeight: primary ? FontWeight.w700 : FontWeight.w600, fontSize: 13),
          ),
          child: Text(label),
        ),
      );
    }

    if (model.downloading) {
      add('暂停', () => unawaited(_perform(model.id, () => _api.pauseModel(model.id))));
      add('取消', () => unawaited(_perform(model.id, () => _api.cancelModel(model.id))), danger: true);
      add('详情', () => unawaited(_showDetails(model)));
      return children;
    }
    if (model.paused) {
      add('继续', () => unawaited(_perform(model.id, () => _api.resumeModel(model.id))), primary: true);
      add('取消', () => unawaited(_perform(model.id, () => _api.cancelModel(model.id))), danger: true);
      add('详情', () => unawaited(_showDetails(model)));
      return children;
    }
    if (!model.installed) {
      add('下载', () => unawaited(_download(model)), primary: true);
      add('导入', () => unawaited(_perform(model.id, () => _api.importModel(model.id), success: '已导入模型')));
      add('详情', () => unawaited(_showDetails(model)));
      return children;
    }

    add('详情', () => unawaited(_showDetails(model)));
    add('测试', () => unawaited(_test(model)));
    add('校验', () => unawaited(_perform(model.id, () => _api.verifyModel(model.id), success: '校验完成')));
    if (model.loaded) {
      add('卸载', () => unawaited(_perform(model.id, () => _api.unloadModel(model.id), success: '已卸载模型')));
    }
    add('删除', () => unawaited(_confirmDelete(model)), danger: true);
    return children;
  }

  Widget _buildModelCard(BuildContext context, OfflineModel model) {
    final scheme = Theme.of(context).colorScheme;
    final test = _testResults[model.id];
    final meta = <String>[
      if (model.version.isNotEmpty) '版本 ${model.version}',
      if (model.backend.isNotEmpty) model.backend,
      formatBytes(model.sizeBytes),
    ].join(' · ');
    return Card(
      key: ValueKey('offline_model_${model.id}'),
      elevation: 0,
      margin: const EdgeInsets.only(bottom: 10),
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 10, 8),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(model.name, style: const TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700)),
            const SizedBox(height: 2),
            Text(meta, style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 4,
              children: [
                OfflineStatusBadge(label: _statusLabel(model), color: _statusColor(context, model)),
                if (model.installed && !model.loaded) OfflineStatusBadge(label: '未加载', color: scheme.onSurfaceVariant),
              ],
            ),
            if (model.downloading || model.paused) ...[
              const SizedBox(height: 10),
              ClipRRect(
                borderRadius: BorderRadius.circular(999),
                child: LinearProgressIndicator(value: model.progress, minHeight: 6),
              ),
              const SizedBox(height: 6),
              Row(
                children: [
                  Text(
                    formatPercent(model.progress),
                    style: const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700),
                  ),
                  if (model.downloading && model.speedBytesPerSecond > 0) ...[
                    const SizedBox(width: 8),
                    Text(
                      formatTransferSpeed(model.speedBytesPerSecond),
                      style: TextStyle(fontSize: 12, color: scheme.primary, fontWeight: FontWeight.w600),
                    ),
                  ],
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      '${formatBytes(model.downloadedBytes)} / ${formatBytes(model.sizeBytes)}',
                      textAlign: TextAlign.end,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                    ),
                  ),
                ],
              ),
            ],
            if (model.errorMessage != null) ...[
              const SizedBox(height: 8),
              Text(model.errorMessage!, style: TextStyle(fontSize: 12, color: scheme.error)),
            ],
            if (test != null) ...[
              const SizedBox(height: 8),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: test.ok ? scheme.primaryContainer : scheme.errorContainer,
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Text(
                  _describeTestResult(test),
                  style: TextStyle(fontSize: 12, color: test.ok ? scheme.onPrimaryContainer : scheme.onErrorContainer),
                ),
              ),
            ],
            const SizedBox(height: 4),
            Wrap(alignment: WrapAlignment.end, spacing: 0, runSpacing: 0, children: _actionsFor(context, model)),
          ],
        ),
      ),
    );
  }

  String _describeTestResult(OfflineModelTestResult result) {
    if (!result.ok) {
      return result.message == null ? '测试失败' : '测试失败：${result.message}';
    }
    final parts = <String>[
      '测试通过',
      if (result.elapsedMs != null) '${result.elapsedMs} ms',
      if (result.throughputPerSecond != null) formatMetric(result.throughputPerSecond, unit: 'tok/s'),
      if (result.backend.isNotEmpty) result.backend,
    ];
    return parts.join(' · ');
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return OfflinePageScaffold(
      title: '模型',
      onRefresh: () => unawaited(_load()),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(14, 10, 14, 26),
        children: [
          Card(
            elevation: 0,
            margin: const EdgeInsets.only(bottom: 12),
            color: scheme.surfaceContainerLow,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: scheme.outlineVariant),
            ),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(12, 10, 12, 8),
              child: TextField(
                controller: _downloadUrl,
                keyboardType: TextInputType.url,
                autocorrect: false,
                enableSuggestions: false,
                decoration: InputDecoration(
                  labelText: '自定义下载地址（可选）',
                  hintText: '留空使用默认地址并自动测速',
                  prefixIcon: const Icon(Icons.link_rounded, size: 20),
                  isDense: true,
                  border: OutlineInputBorder(borderRadius: BorderRadius.circular(12)),
                ),
              ),
            ),
          ),
          if (_loadError != null) OfflineErrorBanner(message: _loadError!, onRetry: () => unawaited(_load())),
          if (_loading && _models.isEmpty)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (!_loading && _models.isEmpty && _loadError == null)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 40),
              child: Center(
                child: Text('暂无离线模型', style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant)),
              ),
            )
          else
            for (final model in _models) _buildModelCard(context, model),
        ],
      ),
    );
  }
}
