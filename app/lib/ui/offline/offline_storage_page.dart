import 'dart:async';

import 'package:flutter/material.dart';

import '../../offline/offline_channel.dart';
import 'offline_common.dart';

/// 本地存储页：展示各分类占用，仅允许定向清理由本页管理的可清理分类。
class OfflineStoragePage extends StatefulWidget {
  const OfflineStoragePage({super.key, this.channel});

  final OfflineChannel? channel;

  @override
  State<OfflineStoragePage> createState() => _OfflineStoragePageState();
}

class _OfflineStoragePageState extends State<OfflineStoragePage> {
  late final OfflineChannel _api = widget.channel ?? OfflineChannel();
  late final AppLifecycleListener _lifecycle;

  OfflineStorageSnapshot? _snapshot;
  final Set<String> _busy = {};
  bool _loading = true;
  bool _refreshing = false;
  String? _loadError;

  @override
  void initState() {
    super.initState();
    _lifecycle = AppLifecycleListener(onResume: () => unawaited(_load(silent: true)));
    unawaited(_load());
  }

  @override
  void dispose() {
    _lifecycle.dispose();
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
      final snapshot = await _api.storageStats();
      if (!mounted) return;
      setState(() {
        _snapshot = snapshot;
        _loading = false;
        _loadError = null;
      });
    } catch (error) {
      if (!mounted) return;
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

  Future<void> _confirmClear(OfflineStorageItem item) async {
    if (_busy.contains(item.id)) return;
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: Icon(Icons.delete_outline_rounded, color: scheme.error),
        title: Text('清空${item.name}？'),
        content: Text('将清除「${item.name}」占用的本地数据，此操作无法撤销。'),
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
    setState(() => _busy.add(item.id));
    try {
      final snapshot = await _api.storageClear(item.id);
      if (!mounted) return;
      setState(() => _snapshot = snapshot);
      showOfflineSnackBar(context, '已清空${item.name}');
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(item.id));
    }
  }

  Widget _buildTotalCard(BuildContext context, OfflineStorageSnapshot snapshot) {
    final scheme = Theme.of(context).colorScheme;
    return Card(
      elevation: 0,
      margin: const EdgeInsets.only(bottom: 12),
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 14, 12),
        child: Row(
          children: [
            Expanded(
              child: Text(
                '本地数据占用',
                style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
              ),
            ),
            Text(formatBytes(snapshot.totalBytes), style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w700)),
          ],
        ),
      ),
    );
  }

  Widget _buildItemCard(BuildContext context, OfflineStorageItem item) {
    final scheme = Theme.of(context).colorScheme;
    final busy = _busy.contains(item.id);
    return Card(
      key: ValueKey('offline_storage_${item.id}'),
      elevation: 0,
      margin: const EdgeInsets.only(bottom: 10),
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 10, 8),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(item.name, style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w700)),
                ),
                const SizedBox(width: 8),
                Text(
                  formatBytes(item.bytes),
                  style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
                ),
              ],
            ),
            if (item.clearable)
              Align(
                alignment: Alignment.centerRight,
                child: TextButton(
                  onPressed: busy ? null : () => unawaited(_confirmClear(item)),
                  style: TextButton.styleFrom(
                    foregroundColor: scheme.error,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 34),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                    visualDensity: VisualDensity.compact,
                  ),
                  child: const Text('清空'),
                ),
              )
            else
              Padding(
                padding: const EdgeInsets.only(top: 4, bottom: 2),
                child: Text(
                  '由对应页面管理',
                  textAlign: TextAlign.right,
                  style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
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
    final snapshot = _snapshot;
    return OfflinePageScaffold(
      title: '存储',
      onRefresh: () => unawaited(_load()),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(14, 10, 14, 26),
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 0, 4, 10),
            child: Text(
              '模型文件与向量索引由各自页面管理；这里只清理可回收的分类数据。',
              style: TextStyle(fontSize: 12, height: 1.45, color: scheme.onSurfaceVariant),
            ),
          ),
          if (_loadError != null) OfflineErrorBanner(message: _loadError!, onRetry: () => unawaited(_load())),
          if (_loading && snapshot == null)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (snapshot != null) ...[
            _buildTotalCard(context, snapshot),
            for (final item in snapshot.items) _buildItemCard(context, item),
          ],
        ],
      ),
    );
  }
}
