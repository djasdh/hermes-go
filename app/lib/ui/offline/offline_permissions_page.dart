import 'dart:async';

import 'package:flutter/material.dart';

import '../../offline/offline_channel.dart';
import 'offline_common.dart';

/// 来源权限页：展示各离线来源授权状态，支持运行时申请与跳转系统设置。
class OfflinePermissionsPage extends StatefulWidget {
  const OfflinePermissionsPage({super.key, this.channel});

  final OfflineChannel? channel;

  @override
  State<OfflinePermissionsPage> createState() => _OfflinePermissionsPageState();
}

class _OfflinePermissionsPageState extends State<OfflinePermissionsPage> {
  late final OfflineChannel _api = widget.channel ?? OfflineChannel();
  late final AppLifecycleListener _lifecycle;

  List<OfflinePermission> _permissions = const [];
  List<OfflinePermission> _extras = const [];
  final Set<String> _busy = {};
  bool _loading = true;
  String? _loadError;
  bool _refreshing = false;

  @override
  void initState() {
    super.initState();
    // 从系统授权设置返回时自动复核每一项权限状态。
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
      final result = await _api.listPermissions();
      if (!mounted) return;
      setState(() {
        _permissions = result.items;
        _extras = result.extras;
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

  void _replace(OfflinePermission updated) {
    final index = _permissions.indexWhere((item) => item.id == updated.id);
    if (index >= 0) {
      setState(() {
        _permissions = [..._permissions]..[index] = updated;
      });
      return;
    }
    final extraIndex = _extras.indexWhere((item) => item.id == updated.id);
    if (extraIndex < 0) return;
    setState(() {
      _extras = [..._extras]..[extraIndex] = updated;
    });
  }

  Future<void> _request(OfflinePermission permission) async {
    if (_busy.contains(permission.id)) return;
    setState(() => _busy.add(permission.id));
    try {
      final updated = await _api.requestPermission(permission.id);
      if (!mounted) return;
      _replace(updated);
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(permission.id));
    }
  }

  Future<void> _openSettings(OfflinePermission permission) async {
    if (_busy.contains(permission.id)) return;
    setState(() => _busy.add(permission.id));
    try {
      final opened = await _api.openPermissionSettings(permission.id);
      if (!mounted) return;
      showOfflineSnackBar(context, opened ? '已打开系统设置' : '无法打开系统设置', error: !opened);
    } catch (error) {
      if (!mounted) return;
      showOfflineSnackBar(context, describeOfflineError(error), error: true);
    } finally {
      if (mounted) setState(() => _busy.remove(permission.id));
    }
  }

  String _statusLabel(String status) {
    return switch (status) {
      'granted' => '已授权',
      'partial' => '部分授权',
      'denied' => '未授权',
      'revoked' => '已撤销',
      _ => '未知状态',
    };
  }

  Color _statusColor(BuildContext context, String status) {
    final scheme = Theme.of(context).colorScheme;
    return switch (status) {
      'granted' => scheme.primary,
      'partial' => scheme.tertiary,
      'denied' || 'revoked' => scheme.error,
      _ => scheme.onSurfaceVariant,
    };
  }

  Widget _buildPermissionCard(BuildContext context, OfflinePermission permission) {
    final scheme = Theme.of(context).colorScheme;
    final busy = _busy.contains(permission.id);
    final showRequest = !permission.granted && permission.requestable;
    final showSettings = !permission.granted && !permission.requestable;
    return Card(
      key: ValueKey('offline_permission_${permission.id}'),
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
            Row(
              children: [
                Expanded(
                  child: Text(permission.name, style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w700)),
                ),
                const SizedBox(width: 8),
                OfflineStatusBadge(
                  label: _statusLabel(permission.status),
                  color: _statusColor(context, permission.status),
                ),
              ],
            ),
            if (showRequest || showSettings) ...[
              const SizedBox(height: 2),
              Align(
                alignment: Alignment.centerRight,
                child: TextButton(
                  onPressed: busy
                      ? null
                      : () => unawaited(showRequest ? _request(permission) : _openSettings(permission)),
                  style: TextButton.styleFrom(
                    padding: const EdgeInsets.symmetric(horizontal: 10),
                    minimumSize: const Size(0, 36),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                    visualDensity: VisualDensity.compact,
                  ),
                  child: Text(
                    showRequest ? '授权' : '打开设置',
                    style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return OfflinePageScaffold(
      title: '权限',
      onRefresh: () => unawaited(_load()),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(14, 10, 14, 26),
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 0, 4, 10),
            child: Text(
              '各来源的访问授权独立生效；从系统设置返回后会自动刷新状态。',
              style: TextStyle(fontSize: 12, height: 1.45, color: scheme.onSurfaceVariant),
            ),
          ),
          if (_loadError != null) OfflineErrorBanner(message: _loadError!, onRetry: () => unawaited(_load())),
          if (_loading && _permissions.isEmpty && _extras.isEmpty)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else ...[
            for (final permission in _permissions) _buildPermissionCard(context, permission),
            if (_extras.isNotEmpty) ...[
              Padding(
                padding: const EdgeInsets.fromLTRB(4, 6, 4, 8),
                child: Text(
                  '特殊权限',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: scheme.onSurfaceVariant,
                    letterSpacing: 0.4,
                  ),
                ),
              ),
              for (final permission in _extras) _buildPermissionCard(context, permission),
            ],
          ],
        ],
      ),
    );
  }
}
