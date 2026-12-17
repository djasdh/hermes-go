import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';

import '../../runtime/hermes_gateway_client.dart';
import '../../runtime/hermes_runtime_api.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../state/hermes_runtime_state.dart';

/// Runtime capability browser and action console.
///
/// The top section manages the local runtime installation and its installed
/// versions (install / start / stop / select). Every other card calls the
/// upstream Hermes Gateway method through [HermesRuntimeApi] and renders the
/// raw JSON response. It exists to verify and operate Hermes' base runtime
/// features (tools, skills, MCP, cron, projects, profiles, session
/// rollback/subagents) without duplicating each feature's full UI in Dart.
/// Anything not covered by a card can be invoked from the custom RPC section
/// at the bottom.
class HermesRuntimePanel extends StatelessWidget {
  const HermesRuntimePanel({super.key, required this.api, this.sessionId, this.runtimeClient});

  final HermesRuntimeApi api;
  final String? sessionId;

  /// Optional runtime channel client override (used by widget tests and hosts
  /// that already own a [HermesRuntimeClient]).
  final HermesRuntimeClient? runtimeClient;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final session = (sessionId == null || sessionId!.isEmpty) ? null : sessionId;
    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
      children: [
        const _SectionTitle('本机运行时'),
        _RuntimeVersionSection(client: runtimeClient),
        const _SectionTitle('运行时调试'),
        Text(
          '以下入口直接调用 Hermes Gateway RPC，展示上游运行时的原始返回。'
          '工具集、技能、MCP、定时任务、项目、档案和会话操作都可直接执行；'
          '其余任意方法可在底部「自定义 RPC」调用。',
          style: TextStyle(fontSize: 11.5, height: 1.45, color: scheme.onSurfaceVariant),
        ),
        const _SectionTitle('工具集'),
        _ToolsSection(api: api, sessionId: session),
        const _SectionTitle('技能'),
        _SkillsSection(api: api),
        const _SectionTitle('MCP 服务器'),
        _McpSection(api: api),
        const _SectionTitle('定时任务'),
        _CronSection(api: api),
        const _SectionTitle('项目与工作区'),
        _ProjectsSection(api: api),
        const _SectionTitle('配置档案'),
        _ProfilesSection(api: api),
        const _SectionTitle('当前会话'),
        _SessionActionsSection(api: api, sessionId: session),
        const _SectionTitle('配置与维护'),
        _MaintenanceSection(api: api),
        const _SectionTitle('运行时探针'),
        _ProbesSection(api: api, sessionId: session),
        const _SectionTitle('自定义 RPC'),
        _RawRpcSection(api: api),
      ],
    );
  }
}

// ------------------------------------------------------------------ shared helpers

Map<String, Object?> _asMap(Object? value) {
  if (value is Map) {
    return <String, Object?>{
      for (final entry in value.entries) '${entry.key}': entry.value,
    };
  }
  return const <String, Object?>{};
}

List<Object?> _asList(Object? value) => value is List ? value : const <Object?>[];

List<Map<String, Object?>> _asRowList(Object? value) => [
  for (final item in _asList(value))
    if (item is Map) _asMap(item),
];

String _text(Object? value) {
  if (value == null) return '';
  if (value is String) return value;
  if (value is num || value is bool) return '$value';
  try {
    return const JsonEncoder.withIndent('  ').convert(value);
  } catch (_) {
    return '$value';
  }
}

bool _truthy(Object? value) {
  if (value is bool) return value;
  if (value is num) return value != 0;
  if (value is String) {
    final word = value.trim().toLowerCase();
    return word == '1' || word == 'true' || word == 'on' || word == 'yes';
  }
  return false;
}

String _errorText(Object failure) {
  if (failure is HermesRuntimeException) {
    final detail = hermesRpcData(failure)['detail'];
    if (detail is String && detail.trim().isNotEmpty) return detail;
    return failure.message ?? hermesRpcReason(failure) ?? failure.code;
  }
  return failure.toString();
}

String _pretty(Object? value) {
  try {
    return const JsonEncoder.withIndent('  ').convert(value);
  } catch (_) {
    return '$value';
  }
}

void _showSnack(BuildContext context, String message, {bool error = false}) {
  final messenger = ScaffoldMessenger.maybeOf(context);
  if (messenger == null) return;
  final scheme = Theme.of(context).colorScheme;
  messenger.hideCurrentSnackBar();
  messenger.showSnackBar(
    SnackBar(
      content: Text(message),
      backgroundColor: error ? scheme.error : null,
    ),
  );
}

Future<void> _showJsonDialog(BuildContext context, String title, Object? data) {
  return showDialog<void>(
    context: context,
    builder: (dialogContext) => AlertDialog(
      title: Text(title),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: SelectableText(
            _pretty(data),
            style: const TextStyle(fontSize: 11.5, height: 1.35, fontFamily: 'monospace'),
          ),
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(dialogContext).pop(), child: const Text('关闭')),
      ],
    ),
  );
}

Future<bool> _confirmDialog(BuildContext context, String title, String message, {String confirmLabel = '确定'}) async {
  final result = await showDialog<bool>(
    context: context,
    builder: (dialogContext) => AlertDialog(
      title: Text(title),
      content: Text(message),
      actions: [
        TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
        FilledButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: Text(confirmLabel)),
      ],
    ),
  );
  return result == true;
}

class _FieldSpec {
  const _FieldSpec(
    this.key,
    this.label, {
    this.hint = '',
    this.required = false,
    this.multiline = false,
    this.number = false,
    this.obscure = false,
  });

  final String key;
  final String label;
  final String hint;
  final bool required;
  final bool multiline;
  final bool number;
  final bool obscure;
}

Future<Map<String, String>?> _showFormDialog(
  BuildContext context, {
  required String title,
  required List<_FieldSpec> fields,
  String confirmLabel = '确定',
}) {
  return showDialog<Map<String, String>>(
    context: context,
    builder: (dialogContext) => _HermesFormDialog(title: title, fields: fields, confirmLabel: confirmLabel),
  );
}

class _HermesFormDialog extends StatefulWidget {
  const _HermesFormDialog({required this.title, required this.fields, required this.confirmLabel});

  final String title;
  final List<_FieldSpec> fields;
  final String confirmLabel;

  @override
  State<_HermesFormDialog> createState() => _HermesFormDialogState();
}

class _HermesFormDialogState extends State<_HermesFormDialog> {
  late final Map<String, TextEditingController> _controllers = {
    for (final field in widget.fields) field.key: TextEditingController(),
  };
  String? _error;

  @override
  void dispose() {
    for (final controller in _controllers.values) {
      controller.dispose();
    }
    super.dispose();
  }

  void _submit() {
    final values = <String, String>{};
    for (final field in widget.fields) {
      final value = _controllers[field.key]!.text.trim();
      if (field.required && value.isEmpty) {
        setState(() => _error = '请填写「${field.label}」');
        return;
      }
      values[field.key] = value;
    }
    Navigator.of(context).pop(values);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.title),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              for (final field in widget.fields) ...[
                TextField(
                  controller: _controllers[field.key],
                  obscureText: field.obscure,
                  minLines: field.multiline ? 3 : 1,
                  maxLines: field.multiline ? 6 : 1,
                  keyboardType: field.number ? TextInputType.number : TextInputType.text,
                  decoration: InputDecoration(
                    labelText: field.required ? '${field.label} *' : field.label,
                    hintText: field.hint.isEmpty ? null : field.hint,
                    border: const OutlineInputBorder(),
                    isDense: true,
                  ),
                ),
                const SizedBox(height: 10),
              ],
              if (_error != null)
                Align(
                  alignment: Alignment.centerLeft,
                  child: Text(_error!, style: TextStyle(color: Theme.of(context).colorScheme.error, fontSize: 12)),
                ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('取消')),
        FilledButton(onPressed: _submit, child: Text(widget.confirmLabel)),
      ],
    );
  }
}

class _SectionTitle extends StatelessWidget {
  const _SectionTitle(this.title);

  final String title;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 16, 4, 6),
      child: Text(
        title,
        style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
      ),
    );
  }
}

class _SectionCard extends StatelessWidget {
  const _SectionCard({required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(12),
      ),
      child: child,
    );
  }
}

class _SectionHeader extends StatelessWidget {
  const _SectionHeader({
    required this.title,
    required this.subtitle,
    this.loading = false,
    this.onRefresh,
    this.actionLabel,
    this.onAction,
  });

  final String title;
  final String subtitle;
  final bool loading;
  final VoidCallback? onRefresh;
  final String? actionLabel;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(title, style: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700)),
                if (subtitle.isNotEmpty)
                  Text(subtitle, style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant)),
              ],
            ),
          ),
          if (loading)
            const Padding(
              padding: EdgeInsets.symmetric(horizontal: 8),
              child: SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
            ),
          if (onAction != null && actionLabel != null)
            TextButton(onPressed: onAction, child: Text(actionLabel!)),
          if (onRefresh != null)
            IconButton(
              tooltip: '刷新',
              visualDensity: VisualDensity.compact,
              onPressed: onRefresh,
              icon: const Icon(Icons.refresh, size: 20),
            ),
        ],
      ),
    );
  }
}

class _MessageBox extends StatelessWidget {
  const _MessageBox(this.message, {this.error = false});

  final String message;
  final bool error;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: error ? scheme.errorContainer : scheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(8),
      ),
      child: Text(
        message,
        style: TextStyle(fontSize: 11.5, height: 1.4, color: error ? scheme.onErrorContainer : scheme.onSurfaceVariant),
      ),
    );
  }
}

Widget _actionButton(BuildContext context, String label, VoidCallback? onPressed, {bool danger = false}) {
  final scheme = Theme.of(context).colorScheme;
  return Padding(
    padding: const EdgeInsets.only(left: 6),
    child: TextButton(
      onPressed: onPressed,
      style: TextButton.styleFrom(
        visualDensity: VisualDensity.compact,
        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
        foregroundColor: danger ? scheme.error : scheme.primary,
      ),
      child: Text(label, style: const TextStyle(fontSize: 12)),
    ),
  );
}

// ------------------------------------------------------------------ local runtime versions

String _runtimePhaseLabel(HermesRuntimeStatus? status, {required bool loading}) {
  if (status == null) return loading ? '正在读取运行时状态…' : '运行时状态未知';
  return switch (status.phase) {
    HermesRuntimePhase.notInstalled => '未安装',
    HermesRuntimePhase.installing => '正在安装',
    HermesRuntimePhase.starting => '正在启动',
    HermesRuntimePhase.running => status.connection == 'connected' ? '运行中 · 已连接' : '运行中 · 连接中',
    HermesRuntimePhase.stopping => '正在停止',
    HermesRuntimePhase.stopped => '已停止',
    HermesRuntimePhase.error => '运行出错',
  };
}

IconData _runtimePhaseIcon(HermesRuntimePhase phase) => switch (phase) {
  HermesRuntimePhase.notInstalled => Icons.download_for_offline_outlined,
  HermesRuntimePhase.installing => Icons.downloading,
  HermesRuntimePhase.starting => Icons.hourglass_top,
  HermesRuntimePhase.running => Icons.check_circle_outline,
  HermesRuntimePhase.stopping => Icons.hourglass_bottom,
  HermesRuntimePhase.stopped => Icons.stop_circle_outlined,
  HermesRuntimePhase.error => Icons.error_outline,
};

Color _runtimePhaseColor(ColorScheme scheme, HermesRuntimeStatus? status) {
  final phase = status?.phase ?? HermesRuntimePhase.notInstalled;
  return switch (phase) {
    HermesRuntimePhase.running when status?.connection == 'connected' => scheme.primary,
    HermesRuntimePhase.installing || HermesRuntimePhase.starting => scheme.tertiary,
    HermesRuntimePhase.error => scheme.error,
    _ => scheme.onSurfaceVariant,
  };
}

String _runtimeVersionMeta(Map<String, Object?> row) {
  final parts = <String>[];
  final host = _text(row['hostVersion']).trim();
  if (host.isNotEmpty) parts.add('宿主 $host');
  final hermes = _text(row['hermesVersion']).trim();
  if (hermes.isNotEmpty) parts.add('Hermes $hermes');
  final node = _text(row['nodeVersion']).trim();
  if (node.isNotEmpty) parts.add('Node $node');
  final abi = _text(row['abi']).trim();
  if (abi.isNotEmpty) parts.add(abi);
  return parts.join(' · ');
}

class _RuntimeVersionSection extends StatefulWidget {
  const _RuntimeVersionSection({this.client});

  final HermesRuntimeClient? client;

  @override
  State<_RuntimeVersionSection> createState() => _RuntimeVersionSectionState();
}

class _RuntimeVersionSectionState extends State<_RuntimeVersionSection> {
  late HermesRuntimeController _controller;
  String? _pendingVersion;

  @override
  void initState() {
    super.initState();
    _attach();
  }

  void _attach() {
    _controller = HermesRuntimeController(widget.client ?? HermesRuntimeClient());
    unawaited(_controller.startListening());
  }

  @override
  void didUpdateWidget(covariant _RuntimeVersionSection oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.client != widget.client) {
      _controller.dispose();
      _attach();
    }
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  ButtonStyle _buttonStyle() => OutlinedButton.styleFrom(
    visualDensity: VisualDensity.compact,
    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
    textStyle: const TextStyle(fontSize: 12),
  );

  Future<void> _run(Future<bool> Function() operation, String success) async {
    final ok = await operation();
    if (!mounted) return;
    _showSnack(context, ok ? success : (_controller.error ?? '操作失败'), error: !ok);
  }

  Future<void> _selectVersion(String version) async {
    if (_pendingVersion != null) return;
    setState(() => _pendingVersion = version);
    try {
      await _run(() => _controller.selectVersion(version), '已切换到运行时版本 $version');
    } finally {
      if (mounted) setState(() => _pendingVersion = null);
    }
  }

  String? _activeVersionOf(HermesRuntimeStatus? status, List<Map<Object?, Object?>> versions) {
    final fromStatus = status?.runtimeVersion?.trim();
    if (fromStatus != null && fromStatus.isNotEmpty) return fromStatus;
    for (final row in versions) {
      if (!_truthy(row['active'])) continue;
      final id = _text(row['id']).trim();
      if (id.isNotEmpty) return id;
      final runtimeVersion = _text(row['runtimeVersion']).trim();
      if (runtimeVersion.isNotEmpty) return runtimeVersion;
    }
    return null;
  }

  Widget _infoLine(BuildContext context, String label, String value) {
    final scheme = Theme.of(context).colorScheme;
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        SizedBox(
          width: 64,
          child: Text(label, style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
        ),
        Expanded(
          child: Text(value, style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _controller,
      builder: (context, _) {
        final scheme = Theme.of(context).colorScheme;
        final controller = _controller;
        final status = controller.status;
        final phase = status?.phase ?? HermesRuntimePhase.notInstalled;
        final busy = controller.busy;
        final refreshing = controller.loading;
        final switching = controller.action == 'select';
        final activeVersion = _activeVersionOf(status, controller.versions);
        final statusError = status == null ? null : runtimeStatusErrorText(status);
        final canManage =
            !busy &&
            !refreshing &&
            status != null &&
            (phase == HermesRuntimePhase.stopped ||
                phase == HermesRuntimePhase.error ||
                phase == HermesRuntimePhase.notInstalled);
        final canInstall = canManage;
        final canStart = canManage;
        final canStop =
            !busy &&
            !refreshing &&
            status != null &&
            (phase == HermesRuntimePhase.running ||
                phase == HermesRuntimePhase.starting ||
                phase == HermesRuntimePhase.error);
        final canSwitch = canManage;
        final phaseColor = _runtimePhaseColor(scheme, status);
        final phaseLabel = _runtimePhaseLabel(status, loading: controller.loading);

        return Column(
          children: [
            _SectionHeader(
              title: '运行时状态',
              subtitle: phaseLabel,
              loading: controller.loading,
              onRefresh: busy || controller.loading ? null : () => unawaited(controller.refresh()),
            ),
            if (controller.error != null) ...[
              _MessageBox(controller.error!, error: true),
              const SizedBox(height: 8),
            ],
            if (statusError != null && statusError != controller.error) ...[
              _MessageBox('运行时错误：$statusError', error: true),
              const SizedBox(height: 8),
            ],
            _SectionCard(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(_runtimePhaseIcon(phase), size: 18, color: phaseColor),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          phaseLabel,
                          style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: phaseColor),
                        ),
                      ),
                      if (busy && !switching)
                        const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
                    ],
                  ),
                  const SizedBox(height: 8),
                  _infoLine(
                    context,
                    '当前版本',
                    activeVersion == null || activeVersion.isEmpty
                        ? (phase == HermesRuntimePhase.installing ? '安装完成后显示' : '未安装 / 未记录')
                        : activeVersion,
                  ),
                  if (status?.runtimeHostVersion != null) ...[
                    const SizedBox(height: 4),
                    _infoLine(context, '宿主版本', status!.runtimeHostVersion!),
                  ],
                  if (phase == HermesRuntimePhase.installing) ...[
                    const SizedBox(height: 8),
                    LinearProgressIndicator(
                      value: status?.installProgress == null ? null : status!.installProgress!.clamp(0, 100) / 100,
                    ),
                    if (status?.installProgress != null) ...[
                      const SizedBox(height: 4),
                      Text(
                        '安装进度 ${status!.installProgress}%',
                        style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                      ),
                    ],
                  ],
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    children: [
                      OutlinedButton.icon(
                        style: _buttonStyle(),
                        onPressed: canInstall
                            ? () => _run(
                                  controller.install,
                                  status.installed ? '已开始更新运行时' : '已开始安装运行时',
                                )
                            : null,
                        icon: const Icon(Icons.download_outlined, size: 16),
                        label: Text(status?.installed == true ? '安装 / 更新' : '安装'),
                      ),
                      OutlinedButton.icon(
                        style: _buttonStyle(),
                        onPressed: canStart ? () => _run(controller.start, '正在启动运行时') : null,
                        icon: const Icon(Icons.play_circle_outline, size: 16),
                        label: const Text('启动'),
                      ),
                      OutlinedButton.icon(
                        style: _buttonStyle(),
                        onPressed: canStop ? () => _run(controller.stop, '已请求停止运行时') : null,
                        icon: const Icon(Icons.stop_circle_outlined, size: 16),
                        label: const Text('停止'),
                      ),
                    ],
                  ),
                ],
              ),
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 8, 4, 6),
              child: Row(
                children: [
                  Text(
                    '已安装版本',
                    style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
                  ),
                  const SizedBox(width: 8),
                  Text(
                    '${controller.versions.length} 个',
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
                  const Spacer(),
                  if (controller.versionsLoading)
                    const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
                ],
              ),
            ),
            if (controller.versionsError != null) ...[
              _MessageBox('读取版本列表失败：${controller.versionsError}', error: true),
              const SizedBox(height: 8),
            ],
            if (!busy && !refreshing && status != null && !canSwitch && controller.versions.isNotEmpty) ...[
              const _MessageBox('切换版本前请先停止运行时。'),
              const SizedBox(height: 8),
            ],
            if (controller.versionsLoading && controller.versions.isEmpty)
              const _MessageBox('正在读取已安装版本…')
            else if (controller.versions.isEmpty && controller.versionsError == null)
              _MessageBox(
                status?.installed == true
                    ? '未发现可切换的版本目录（可能是旧版单版本安装）。'
                    : '暂无已安装版本，点「安装」获取内置运行时。',
              )
            else
              for (final row in controller.versions)
                _versionCard(
                  context,
                  row,
                  activeVersion: activeVersion,
                  canSwitch: canSwitch,
                  switching: switching && _pendingVersion == _versionId(row),
                ),
          ],
        );
      },
    );
  }

  String _versionId(Map<Object?, Object?> row) {
    final id = _text(row['id']).trim();
    return id.isNotEmpty ? id : _text(row['runtimeVersion']).trim();
  }

  Widget _versionCard(
    BuildContext context,
    Map<Object?, Object?> raw, {
    required String? activeVersion,
    required bool canSwitch,
    required bool switching,
  }) {
    final scheme = Theme.of(context).colorScheme;
    final row = <String, Object?>{
      for (final entry in raw.entries) '${entry.key}': entry.value,
    };
    final id = _versionId(row);
    final active = _truthy(row['active']) || (id.isNotEmpty && activeVersion != null && id == activeVersion);
    final meta = _runtimeVersionMeta(row);
    return _SectionCard(
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Flexible(
                      child: Text(
                        id.isEmpty ? '未知版本' : id,
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                      ),
                    ),
                    if (active) ...[
                      const SizedBox(width: 6),
                      Container(
                        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: scheme.secondaryContainer,
                          borderRadius: BorderRadius.circular(6),
                        ),
                        child: const Text('当前', style: TextStyle(fontSize: 10.5)),
                      ),
                    ],
                  ],
                ),
                if (meta.isNotEmpty) ...[
                  const SizedBox(height: 2),
                  Text(meta, style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant)),
                ],
              ],
            ),
          ),
          if (active)
            Icon(Icons.check_circle, size: 18, color: scheme.primary)
          else
            _actionButton(
              context,
              switching ? '切换中…' : '切换',
              canSwitch && id.isNotEmpty ? () => _selectVersion(id) : null,
            ),
        ],
      ),
    );
  }
}

// ------------------------------------------------------------------ workspaces: tools

class _ToolsSection extends StatefulWidget {
  const _ToolsSection({required this.api, this.sessionId});

  final HermesRuntimeApi api;
  final String? sessionId;

  @override
  State<_ToolsSection> createState() => _ToolsSectionState();
}

class _ToolsSectionState extends State<_ToolsSection> {
  bool _loading = true;
  String? _error;
  String? _busyName;
  List<Map<String, Object?>> _rows = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.tools.list(sessionId: widget.sessionId);
      if (!mounted) return;
      setState(() => _rows = _asRowList(result['toolsets']));
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _toggle(Map<String, Object?> row, bool enabled) async {
    final name = _text(row['name']);
    if (name.isEmpty || _busyName != null) return;
    setState(() => _busyName = name);
    try {
      final result = await widget.api.tools.configure(
        enabled ? 'enable' : 'disable',
        [name],
        sessionId: widget.sessionId,
      );
      final changed = _asList(result['changed']);
      final unknown = _asList(result['unknown']);
      final missing = _asList(result['missing_servers']);
      final parts = <String>[];
      if (changed.isNotEmpty) parts.add('已${enabled ? '启用' : '停用'} ${changed.join('、')}');
      if (unknown.isNotEmpty) parts.add('未知工具集 ${unknown.join('、')}');
      if (missing.isNotEmpty) parts.add('缺少 MCP 服务器 ${missing.join('、')}');
      if (mounted) _showSnack(context, parts.isEmpty ? '操作完成' : parts.join('；'));
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyName = null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        _SectionHeader(
          title: '工具开关',
          subtitle: widget.sessionId == null ? '修改默认配置（未绑定当前会话）' : '修改当前会话所在档案并重建代理',
          loading: _loading,
          onRefresh: _loading ? null : _load,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        if (!_loading && _error == null && _rows.isEmpty) const _MessageBox('暂无工具集数据'),
        for (final row in _rows)
          _SectionCard(
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Text(_text(row['name']), style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600)),
                          const SizedBox(width: 6),
                          Text(
                            '${_text(row['tool_count'])} 个工具',
                            style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                          ),
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        _text(row['description']),
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant, height: 1.35),
                      ),
                    ],
                  ),
                ),
                Switch.adaptive(
                  value: _truthy(row['enabled']),
                  onChanged: _loading || _busyName != null ? null : (value) => _toggle(row, value),
                ),
              ],
            ),
          ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: skills

class _SkillsSection extends StatefulWidget {
  const _SkillsSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_SkillsSection> createState() => _SkillsSectionState();
}

class _SkillsSectionState extends State<_SkillsSection> {
  final _searchController = TextEditingController();
  bool _loading = true;
  bool _searching = false;
  bool _busy = false;
  String? _error;
  String? _message;
  Map<String, List<String>> _categories = const {};
  List<Map<String, Object?>> _results = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.tools.skillsManage(action: 'list');
      final raw = _asMap(result['skills']);
      if (!mounted) return;
      setState(() {
        _categories = {
          for (final entry in raw.entries)
            entry.key: [for (final item in _asList(entry.value)) _text(item)],
        };
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _search() async {
    final query = _searchController.text.trim();
    if (query.isEmpty) return;
    setState(() {
      _searching = true;
      _error = null;
      _results = const [];
    });
    try {
      final result = await widget.api.tools.skillsManage(action: 'search', query: query);
      if (!mounted) return;
      setState(() => _results = _asRowList(result['results']));
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _searching = false);
    }
  }

  Future<void> _install(String name) async {
    if (name.isEmpty || _busy) return;
    setState(() => _busy = true);
    try {
      final result = await widget.api.tools.skillsManage(action: 'install', query: name);
      if (!mounted) return;
      final installed = _truthy(result['installed']);
      _showSnack(context, installed ? '已安装技能 $name' : '未安装技能 $name');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _reload() async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final result = await widget.api.tools.skillsReload();
      if (!mounted) return;
      setState(() => _message = _text(result['output']));
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final total = _categories.values.fold<int>(0, (sum, names) => sum + names.length);
    return Column(
      children: [
        _SectionHeader(
          title: '已安装技能',
          subtitle: '共 $total 个技能',
          loading: _loading,
          onRefresh: _busy ? null : _load,
          actionLabel: '重新加载',
          onAction: _busy ? null : _reload,
        ),
        if (_message != null) ...[
          _MessageBox(_message!),
          const SizedBox(height: 8),
        ],
        if (_error != null) ...[
          _MessageBox(_error!, error: true),
          const SizedBox(height: 8),
        ],
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _searchController,
                      textInputAction: TextInputAction.search,
                      onSubmitted: (_) => _search(),
                      decoration: const InputDecoration(
                        labelText: '搜索技能中心',
                        hintText: '输入关键词，如 git、pdf',
                        border: OutlineInputBorder(),
                        isDense: true,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  FilledButton(
                    onPressed: _searching ? null : _search,
                    child: _searching
                        ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                        : const Text('搜索'),
                  ),
                ],
              ),
              if (_results.isNotEmpty) ...[
                const SizedBox(height: 8),
                for (final row in _results)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 6),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(_text(row['name']), style: const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600)),
                              Text(
                                _text(row['description']),
                                maxLines: 3,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                              ),
                            ],
                          ),
                        ),
                        _actionButton(context, '安装', _busy ? null : () => _install(_text(row['name']))),
                      ],
                    ),
                  ),
              ],
            ],
          ),
        ),
        if (!_loading && _categories.isEmpty && _error == null)
          const _MessageBox('暂无已安装技能')
        else
          for (final entry in _categories.entries)
            _SectionCard(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(entry.key, style: const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700)),
                  const SizedBox(height: 4),
                  Text(
                    entry.value.join(' · '),
                    style: TextStyle(fontSize: 11.5, height: 1.4, color: scheme.onSurfaceVariant),
                  ),
                ],
              ),
            ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: MCP

class _McpSection extends StatefulWidget {
  const _McpSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_McpSection> createState() => _McpSectionState();
}

class _McpSectionState extends State<_McpSection> {
  bool _loading = true;
  String? _busyName;
  String? _error;
  List<Map<String, Object?>> _servers = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.tools.mcpServersList();
      if (!mounted) return;
      setState(() => _servers = _asRowList(result['servers']));
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _add() async {
    final values = await _showFormDialog(
      context,
      title: '添加 MCP 服务器',
      fields: const [
        _FieldSpec('name', '名称', required: true, hint: '例如 notion、github'),
        _FieldSpec('preset', '预设（可选）', hint: 'CLI 预设名'),
        _FieldSpec('url', 'HTTP / SSE 地址', hint: 'https://example.com/mcp'),
        _FieldSpec('command', 'stdio 命令', hint: 'npx、uvx 或可执行文件'),
        _FieldSpec('args', '命令参数（空格分隔）'),
        _FieldSpec('bearer_token', 'Bearer Token（可选）', obscure: true),
      ],
    );
    if (values == null || !mounted) return;
    final name = values['name']!.trim();
    if (name.isEmpty) return;
    final config = <String, Object?>{};
    if (values['url']!.isNotEmpty) config['url'] = values['url']!.trim();
    if (values['command']!.isNotEmpty) {
      config['command'] = values['command']!.trim();
      final args = values['args']!.trim();
      if (args.isNotEmpty) config['args'] = args.split(RegExp(r'\s+'));
    }
    setState(() => _busyName = name);
    try {
      await widget.api.tools.mcpServersAdd({
        'name': name,
        'preset': values['preset']!.isEmpty ? null : values['preset']!.trim(),
        'config': config.isEmpty ? null : config,
        'bearer_token': values['bearer_token']!.isEmpty ? null : values['bearer_token']!.trim(),
      });
      if (!mounted) return;
      _showSnack(context, '已添加 MCP 服务器 $name');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyName = null);
    }
  }

  Future<void> _test(String name) async {
    if (_busyName != null) return;
    setState(() => _busyName = name);
    try {
      final result = await widget.api.tools.mcpServersTest(name);
      if (!mounted) return;
      final ok = _truthy(result['ok']);
      _showSnack(context, ok ? '$name 连接正常，可用工具 ${_asList(result['tools']).length} 个' : '$name 连接失败：${_text(result['error'])}', error: !ok);
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyName = null);
    }
  }

  Future<void> _remove(String name) async {
    if (_busyName != null) return;
    final confirmed = await _confirmDialog(context, '移除 MCP 服务器？', '将从当前配置移除「$name」。', confirmLabel: '移除');
    if (!confirmed || !mounted) return;
    setState(() => _busyName = name);
    try {
      await widget.api.tools.mcpServersRemove(name);
      if (!mounted) return;
      _showSnack(context, '已移除 $name');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyName = null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        _SectionHeader(
          title: 'MCP 服务器管理',
          subtitle: '共 ${_servers.length} 个服务器',
          loading: _loading,
          onRefresh: _loading ? null : _load,
          actionLabel: '添加',
          onAction: _loading ? null : _add,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        if (!_loading && _error == null && _servers.isEmpty) const _MessageBox('尚未配置 MCP 服务器，点「添加」创建'),
        for (final server in _servers)
          _SectionCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        _text(server['name']),
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                      ),
                    ),
                    Text(
                      _text(server['transport']),
                      style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                    ),
                    const SizedBox(width: 8),
                    Icon(
                      _truthy(server['enabled']) ? Icons.check_circle_outline : Icons.remove_circle_outline,
                      size: 16,
                      color: _truthy(server['enabled']) ? scheme.primary : scheme.onSurfaceVariant,
                    ),
                  ],
                ),
                const SizedBox(height: 2),
                Text(
                  _text(server['url'] ?? server['command']).isEmpty
                      ? '（无地址信息）'
                      : '${_text(server['url'] ?? server['command'])} ${_asList(server['args']).map(_text).join(' ')}'.trim(),
                  style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                ),
                const SizedBox(height: 4),
                Row(
                  mainAxisAlignment: MainAxisAlignment.end,
                  children: [
                    _actionButton(context, '测试', _busyName != null ? null : () => _test(_text(server['name']))),
                    _actionButton(
                      context,
                      '移除',
                      _busyName != null ? null : () => _remove(_text(server['name'])),
                      danger: true,
                    ),
                  ],
                ),
              ],
            ),
          ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: cron

class _CronSection extends StatefulWidget {
  const _CronSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_CronSection> createState() => _CronSectionState();
}

class _CronSectionState extends State<_CronSection> {
  bool _loading = true;
  String? _busyId;
  String? _error;
  List<Map<String, Object?>> _jobs = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.cron.manage(params: const {'include_disabled': true});
      if (!mounted) return;
      setState(() => _jobs = _asRowList(result['jobs']));
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  String _jobId(Map<String, Object?> row) {
    final id = _text(row['job_id']);
    return id.isNotEmpty ? id : _text(row['name']);
  }

  String _jobTitle(Map<String, Object?> row) {
    final name = _text(row['name']);
    return name.isNotEmpty ? name : _jobId(row);
  }

  Future<void> _add() async {
    final values = await _showFormDialog(
      context,
      title: '新建定时任务',
      fields: const [
        _FieldSpec('name', '名称', required: true, hint: '例如 nightly-report'),
        _FieldSpec('schedule', '调度', required: true, hint: 'cron 表达式或间隔，如 0 3 * * *'),
        _FieldSpec('prompt', '任务提示词', required: true, multiline: true),
        _FieldSpec('repeat', '重复次数（可选）', number: true, hint: '留空表示持续重复'),
        _FieldSpec('deliver', '投递目标（可选）', hint: '如 bot-chat、local'),
      ],
    );
    if (values == null || !mounted) return;
    final name = values['name']!.trim();
    if (name.isEmpty) return;
    setState(() => _busyId = name);
    try {
      final params = <String, Object?>{
        'action': 'add',
        'name': name,
        'schedule': values['schedule']!.trim(),
        'prompt': values['prompt']!.trim(),
        if (values['repeat']!.trim().isNotEmpty) 'repeat': int.tryParse(values['repeat']!.trim()) ?? values['repeat']!.trim(),
        if (values['deliver']!.trim().isNotEmpty) 'deliver': values['deliver']!.trim(),
      };
      final result = await widget.api.cron.manage(params: params);
      if (!mounted) return;
      final err = _text(result['error']);
      _showSnack(context, err.isEmpty ? '已创建定时任务 $name' : '创建失败：$err', error: err.isNotEmpty);
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  Future<void> _jobAction(Map<String, Object?> row, String action) async {
    final id = _jobId(row);
    if (id.isEmpty || _busyId != null) return;
    if (action == 'remove') {
      final confirmed = await _confirmDialog(context, '删除定时任务？', '将删除「${_jobTitle(row)}」，无法恢复。', confirmLabel: '删除');
      if (!confirmed || !mounted) return;
    }
    setState(() => _busyId = id);
    try {
      final result = await widget.api.cron.manage(params: {'action': action, 'name': id});
      if (!mounted) return;
      final err = _text(result['error']);
      const labels = {'pause': '已暂停', 'resume': '已恢复', 'remove': '已删除'};
      _showSnack(context, err.isEmpty ? '${labels[action] ?? '操作完成'} ${_jobTitle(row)}' : '操作失败：$err', error: err.isNotEmpty);
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        _SectionHeader(
          title: '定时任务管理',
          subtitle: '共 ${_jobs.length} 个任务（含已暂停）',
          loading: _loading,
          onRefresh: _loading ? null : _load,
          actionLabel: '新建任务',
          onAction: _loading ? null : _add,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        if (!_loading && _error == null && _jobs.isEmpty) const _MessageBox('暂无定时任务'),
        for (final job in _jobs)
          _SectionCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        _jobTitle(job),
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                      ),
                    ),
                    Container(
                      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                      decoration: BoxDecoration(
                        color: _truthy(job['enabled']) ? scheme.secondaryContainer : scheme.surfaceContainerHighest,
                        borderRadius: BorderRadius.circular(6),
                      ),
                      child: Text(
                        _truthy(job['enabled']) ? '启用' : '暂停',
                        style: TextStyle(fontSize: 10.5, color: scheme.onSurfaceVariant),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 3),
                Text(
                  '调度 ${_text(job['schedule'])}'
                  '${_text(job['next_run_at']).isNotEmpty ? ' · 下次 ${_text(job['next_run_at'])}' : ''}',
                  style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                ),
                if (_text(job['prompt_preview']).isNotEmpty) ...[
                  const SizedBox(height: 2),
                  Text(
                    _text(job['prompt_preview']),
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
                ],
                Row(
                  mainAxisAlignment: MainAxisAlignment.end,
                  children: [
                    _actionButton(
                      context,
                      _truthy(job['enabled']) ? '暂停' : '恢复',
                      _busyId != null ? null : () => _jobAction(job, _truthy(job['enabled']) ? 'pause' : 'resume'),
                    ),
                    _actionButton(
                      context,
                      '删除',
                      _busyId != null ? null : () => _jobAction(job, 'remove'),
                      danger: true,
                    ),
                  ],
                ),
              ],
            ),
          ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: projects

class _ProjectsSection extends StatefulWidget {
  const _ProjectsSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_ProjectsSection> createState() => _ProjectsSectionState();
}

class _ProjectsSectionState extends State<_ProjectsSection> {
  bool _loading = true;
  bool _busy = false;
  String? _error;
  String? _activeId;
  List<Map<String, Object?>> _projects = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.projects.list();
      if (!mounted) return;
      setState(() {
        _activeId = _text(result['active_id']);
        _projects = _asRowList(result['projects']);
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _create() async {
    final values = await _showFormDialog(
      context,
      title: '新建项目',
      fields: const [
        _FieldSpec('name', '项目名称', required: true),
        _FieldSpec('folders', '工作目录（可选，多个用换行分隔）', multiline: true, hint: '/root/workspace'),
      ],
    );
    if (values == null || !mounted) return;
    final name = values['name']!.trim();
    if (name.isEmpty) return;
    final folders = [
      for (final line in values['folders']!.split('\n'))
        if (line.trim().isNotEmpty) line.trim(),
    ];
    setState(() => _busy = true);
    try {
      await widget.api.projects.create({
        'name': name,
        if (folders.isNotEmpty) 'folders': folders,
      });
      if (!mounted) return;
      _showSnack(context, '已创建项目 $name');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _run(Future<void> Function() action, String success, {bool reload = true}) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await action();
      if (!mounted) return;
      _showSnack(context, success);
      if (reload) await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _addFolder(Map<String, Object?> project) async {
    final values = await _showFormDialog(
      context,
      title: '添加文件夹',
      fields: const [_FieldSpec('path', '文件夹路径', required: true, hint: '/root/workspace/...')],
    );
    if (values == null || !mounted) return;
    final path = values['path']!.trim();
    if (path.isEmpty) return;
    await _run(() => widget.api.projects.addFolder(_text(project['id']), path), '已添加文件夹');
  }

  Future<void> _delete(Map<String, Object?> project) async {
    final id = _text(project['id']);
    final confirmed = await _confirmDialog(
      context,
      '删除项目？',
      '将删除项目「${_text(project['name'])}」；项目内的会话与文件不会被删除。',
      confirmLabel: '删除',
    );
    if (!confirmed || !mounted) return;
    await _run(() => widget.api.projects.delete(id), '已删除项目');
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        _SectionHeader(
          title: '项目管理',
          subtitle: '共 ${_projects.length} 个项目',
          loading: _loading || _busy,
          onRefresh: _loading || _busy ? null : _load,
          actionLabel: '新建项目',
          onAction: _loading || _busy ? null : _create,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        if (!_loading && _error == null && _projects.isEmpty) const _MessageBox('暂无项目，点「新建」创建'),
        for (final project in _projects)
          _SectionCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        _text(project['name']),
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                      ),
                    ),
                    if (_text(project['id']) == _activeId)
                      Container(
                        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: scheme.secondaryContainer,
                          borderRadius: BorderRadius.circular(6),
                        ),
                        child: const Text('当前', style: TextStyle(fontSize: 10.5)),
                      ),
                    if (_truthy(project['archived'])) ...[
                      const SizedBox(width: 6),
                      Text('已归档', style: TextStyle(fontSize: 10.5, color: scheme.onSurfaceVariant)),
                    ],
                  ],
                ),
                if (_text(project['description']).isNotEmpty) ...[
                  const SizedBox(height: 3),
                  Text(
                    _text(project['description']),
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
                ],
                const SizedBox(height: 4),
                for (final folder in _asRowList(project['folders']))
                  Text(
                    '📁 ${_text(folder['path'])}${_truthy(folder['is_primary']) ? '（主目录）' : ''}',
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
                Row(
                  mainAxisAlignment: MainAxisAlignment.end,
                  children: [
                    if (_text(project['id']) != _activeId && !_truthy(project['archived']))
                      _actionButton(
                        context,
                        '设为当前',
                        _busy
                            ? null
                            : () => _run(
                                  () => widget.api.projects.setActive(_text(project['id'])),
                                  '已切换到项目 ${_text(project['name'])}',
                                ),
                      ),
                    if (!_truthy(project['archived']))
                      _actionButton(context, '添加文件夹', _busy ? null : () => _addFolder(project)),
                    _actionButton(
                      context,
                      _truthy(project['archived']) ? '恢复' : '归档',
                      _busy
                          ? null
                          : () => _run(
                                () => widget.api.projects.archive(_text(project['id']), restore: _truthy(project['archived'])),
                                _truthy(project['archived']) ? '已恢复项目' : '已归档项目',
                              ),
                    ),
                    _actionButton(context, '删除', _busy ? null : () => _delete(project), danger: true),
                  ],
                ),
              ],
            ),
          ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: profiles

class _ProfilesSection extends StatefulWidget {
  const _ProfilesSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_ProfilesSection> createState() => _ProfilesSectionState();
}

class _ProfilesSectionState extends State<_ProfilesSection> {
  bool _loading = true;
  bool _busy = false;
  String? _error;
  List<Map<String, Object?>> _profiles = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final result = await widget.api.profiles.list();
      if (!mounted) return;
      setState(() => _profiles = _asRowList(result['profiles']));
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _describe(String name) async {
    try {
      final result = await widget.api.profiles.describe(name);
      if (mounted) await _showJsonDialog(context, '档案 $name', result);
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    }
  }

  Future<void> _create() async {
    final values = await _showFormDialog(
      context,
      title: '新建配置档案',
      fields: const [
        _FieldSpec('name', '档案名称', required: true),
        _FieldSpec('model', '模型（可选）', hint: '如 deepseek-chat'),
        _FieldSpec('provider', '服务商（可选）', hint: '如 deepseek'),
        _FieldSpec('description', '描述（可选）'),
      ],
    );
    if (values == null || !mounted) return;
    final name = values['name']!.trim();
    if (name.isEmpty) return;
    setState(() => _busy = true);
    try {
      final result = await widget.api.profiles.create({
        'name': name,
        if (values['model']!.trim().isNotEmpty) 'model': values['model']!.trim(),
        if (values['provider']!.trim().isNotEmpty) 'provider': values['provider']!.trim(),
        if (values['description']!.trim().isNotEmpty) 'description': values['description']!.trim(),
      });
      if (!mounted) return;
      final ok = result['ok'];
      _showSnack(context, ok == false ? '创建档案失败' : '已创建档案 $name', error: ok == false);
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        _SectionHeader(
          title: '配置档案管理',
          subtitle: '共 ${_profiles.length} 个档案',
          loading: _loading || _busy,
          onRefresh: _loading || _busy ? null : _load,
          actionLabel: '新建档案',
          onAction: _loading || _busy ? null : _create,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        if (!_loading && _error == null && _profiles.isEmpty) const _MessageBox('暂无配置档案'),
        for (final profile in _profiles)
          _SectionCard(
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Text(
                            _text(profile['name']),
                            style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                          ),
                          if (_truthy(profile['is_default'])) ...[
                            const SizedBox(width: 6),
                            Container(
                              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                              decoration: BoxDecoration(
                                color: scheme.secondaryContainer,
                                borderRadius: BorderRadius.circular(6),
                              ),
                              child: const Text('默认', style: TextStyle(fontSize: 10.5)),
                            ),
                          ],
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        [
                          if (_text(profile['provider']).isNotEmpty || _text(profile['model']).isNotEmpty)
                            '${_text(profile['provider'])}${_text(profile['provider']).isNotEmpty && _text(profile['model']).isNotEmpty ? '/' : ''}${_text(profile['model'])}',
                          if (_text(profile['description']).isNotEmpty) _text(profile['description']),
                        ].join(' · '),
                        style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                      ),
                    ],
                  ),
                ),
                _actionButton(context, '详情', () => _describe(_text(profile['name']))),
              ],
            ),
          ),
      ],
    );
  }
}

// ------------------------------------------------------------------ workspaces: session actions

class _SessionActionsSection extends StatefulWidget {
  const _SessionActionsSection({required this.api, this.sessionId});

  final HermesRuntimeApi api;
  final String? sessionId;

  @override
  State<_SessionActionsSection> createState() => _SessionActionsSectionState();
}

class _SessionActionsSectionState extends State<_SessionActionsSection> {
  bool _loading = false;
  bool _busy = false;
  String? _error;
  Map<String, Object?>? _rollback;
  List<Map<String, Object?>> _worktrees = const [];
  List<Map<String, Object?>> _subagents = const [];
  List<Map<String, Object?>> _delegations = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void didUpdateWidget(covariant _SessionActionsSection oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.sessionId != widget.sessionId) _load();
  }

  Future<void> _load() async {
    final sessionId = widget.sessionId;
    if (sessionId == null) {
      setState(() {
        _rollback = null;
        _worktrees = const [];
        _subagents = const [];
        _delegations = const [];
      });
      return;
    }
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final rollback = await widget.api.rollback.list(sessionId);
      final worktrees = await widget.api.sessions.worktrees(sessionId);
      final subagents = await widget.api.subagents.list(sessionId);
      if (!mounted) return;
      setState(() {
        _rollback = rollback;
        _worktrees = _asRowList(worktrees['worktrees']);
        _subagents = _asRowList(subagents['subagents']);
        _delegations = _asRowList(subagents['delegations']);
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = _errorText(error));
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _branch() async {
    final sessionId = widget.sessionId;
    if (sessionId == null || _busy) return;
    final confirmed = await _confirmDialog(context, '复制当前会话？', '会调用 session.branch 创建一个分支会话，当前会话保持不变。', confirmLabel: '创建分支');
    if (!confirmed || !mounted) return;
    setState(() => _busy = true);
    try {
      final result = await widget.api.sessions.branch(sessionId);
      if (!mounted) return;
      _showSnack(context, '已创建分支会话 ${_text(result['stored_session_id'] ?? result['session_id'])}');
      await _showJsonDialog(context, '分支结果', result);
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _restore(String hash) async {
    final sessionId = widget.sessionId;
    if (sessionId == null || hash.isEmpty || _busy) return;
    final confirmed = await _confirmDialog(context, '恢复检查点？', '将文件恢复到检查点 ${hash.substring(0, hash.length.clamp(0, 8))}，当前未保存的改动可能丢失。', confirmLabel: '恢复');
    if (!confirmed || !mounted) return;
    setState(() => _busy = true);
    try {
      final result = await widget.api.rollback.restore(sessionId, hash);
      if (!mounted) return;
      final ok = result['success'];
      _showSnack(context, ok == false ? '恢复失败：${_text(result['error'] ?? result['reason'])}' : '已恢复检查点', error: ok == false);
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _steer(String subagentId) async {
    final sessionId = widget.sessionId;
    if (sessionId == null || subagentId.isEmpty) return;
    final values = await _showFormDialog(
      context,
      title: '引导子代理',
      fields: const [_FieldSpec('text', '指令', required: true, multiline: true)],
    );
    if (values == null || !mounted) return;
    final text = values['text']!.trim();
    if (text.isEmpty) return;
    setState(() => _busy = true);
    try {
      await widget.api.subagents.steer(sessionId, subagentId, text);
      if (mounted) _showSnack(context, '已发送引导指令');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _tail(String subagentId) async {
    final sessionId = widget.sessionId;
    if (sessionId == null || subagentId.isEmpty) return;
    try {
      final result = await widget.api.subagents.tail(sessionId, subagentId);
      if (mounted) await _showJsonDialog(context, '子代理输出 $subagentId', result);
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    }
  }

  Future<void> _interrupt(String subagentId) async {
    final sessionId = widget.sessionId;
    if (sessionId == null || subagentId.isEmpty) return;
    final confirmed = await _confirmDialog(context, '中断子代理？', '将调用 subagent.interrupt 停止「$subagentId」。', confirmLabel: '中断');
    if (!confirmed || !mounted) return;
    setState(() => _busy = true);
    try {
      await widget.api.subagents.interrupt(sessionId, subagentId);
      if (mounted) _showSnack(context, '已中断子代理');
      await _load();
    } catch (error) {
      if (mounted) _showSnack(context, _errorText(error), error: true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final sessionId = widget.sessionId;
    if (sessionId == null) {
      return const _MessageBox('当前没有活动会话，先发送一条消息后可使用会话级操作（分支、检查点、子代理）。');
    }
    final checkpoints = _asRowList(_rollback?['checkpoints']);
    final rollbackEnabled = _backEnabled(_rollback);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _SectionHeader(
          title: '会话操作',
          subtitle: '当前会话 $sessionId',
          loading: _loading || _busy,
          onRefresh: _loading || _busy ? null : _load,
          actionLabel: '创建分支',
          onAction: _busy ? null : _branch,
        ),
        if (_error != null) _MessageBox(_error!, error: true),
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('回滚检查点', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: scheme.onSurface)),
              const SizedBox(height: 4),
              if (_loading)
                Text('加载中…', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else if (_rollback == null)
                Text('未加载', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else if (!rollbackEnabled)
                Text('当前运行时未启用检查点（rollback.enabled=false）', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else if (checkpoints.isEmpty)
                Text('暂无检查点', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else
                for (final checkpoint in checkpoints)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 4),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                _text(checkpoint['message']).isEmpty ? '(无描述)' : _text(checkpoint['message']),
                                style: const TextStyle(fontSize: 12),
                              ),
                              Text(
                                '${_text(checkpoint['hash'])} · ${_text(checkpoint['timestamp'])}',
                                style: TextStyle(fontSize: 10.5, color: scheme.onSurfaceVariant),
                              ),
                            ],
                          ),
                        ),
                        _actionButton(
                          context,
                          '恢复',
                          _busy ? null : () => _restore(_text(checkpoint['hash'])),
                        ),
                      ],
                    ),
                  ),
            ],
          ),
        ),
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('工作区 Worktree', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: scheme.onSurface)),
              const SizedBox(height: 4),
              if (_loading)
                Text('加载中…', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else if (_worktrees.isEmpty)
                Text('当前会话没有关联的 Worktree', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else
                for (final worktree in _worktrees)
                  Text(
                    _pretty(worktree).replaceAll('\n', ' '),
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant, fontFamily: 'monospace'),
                  ),
            ],
          ),
        ),
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('子代理', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: scheme.onSurface)),
              const SizedBox(height: 4),
              if (_loading)
                Text('加载中…', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else if (_subagents.isEmpty && _delegations.isEmpty)
                Text('当前会话没有运行中的子代理', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant))
              else ...[
                for (final agent in _subagents)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 4),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                _text(agent['subagent_id']),
                                style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
                              ),
                              Text(
                                '${_text(agent['status'])} · ${_text(agent['goal'])}',
                                maxLines: 2,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                              ),
                            ],
                          ),
                        ),
                        _actionButton(
                          context,
                          '日志',
                          _busy ? null : () => _tail(_text(agent['subagent_id'])),
                        ),
                        _actionButton(
                          context,
                          '引导',
                          _busy ? null : () => _steer(_text(agent['subagent_id'])),
                        ),
                        _actionButton(
                          context,
                          '中断',
                          _busy ? null : () => _interrupt(_text(agent['subagent_id'])),
                          danger: true,
                        ),
                      ],
                    ),
                  ),
                if (_delegations.isNotEmpty)
                  Text(
                    '最近失败的后台委派 ${_delegations.length} 条',
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
              ],
            ],
          ),
        ),
      ],
    );
  }

  bool _backEnabled(Map<String, Object?>? data) {
    if (data == null) return false;
    final enabled = data['enabled'];
    if (enabled == null) return true;
    return _truthy(enabled);
  }
}

// ------------------------------------------------------------------ maintenance

class _MaintenanceSection extends StatefulWidget {
  const _MaintenanceSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_MaintenanceSection> createState() => _MaintenanceSectionState();
}

class _MaintenanceSectionState extends State<_MaintenanceSection> {
  bool _busy = false;
  String? _output;
  bool _failed = false;

  Future<void> _run(Future<String> Function() action) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _failed = false;
    });
    try {
      final message = await action();
      if (!mounted) return;
      setState(() => _output = message);
      _showSnack(context, '操作完成');
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _failed = true;
        _output = _errorText(error);
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _reloadEnv() => _run(() async {
    final result = await widget.api.config.reloadEnv();
    final updated = result['updated'];
    return updated is List && updated.isNotEmpty ? '已重载环境变量：${updated.join('、')}' : '已重载环境变量';
  });

  Future<void> _reloadMcp() => _run(() async {
    final result = await widget.api.config.reloadMcp();
    final status = _text(result['status']);
    final message = _text(result['message']);
    return ['已重载 MCP 配置${status.isEmpty ? '' : '：$status'}', if (message.isNotEmpty) message].join(' · ');
  });

  Future<void> _setConfig() async {
    final values = await _showFormDialog(
      context,
      title: '设置配置项',
      fields: const [
        _FieldSpec('key', '配置键', required: true, hint: '如 approvals.mode、agent.max_turns'),
        _FieldSpec('value', '值', required: true, hint: 'true / false / 数字 / JSON / 字符串'),
      ],
      confirmLabel: '保存',
    );
    if (values == null || !mounted) return;
    final key = values['key']!.trim();
    if (key.isEmpty) return;
    await _run(() async {
      final result = await widget.api.config.set(key, _parseConfigValue(values['value']!));
      if (result['confirm_required'] == true) {
        if (mounted) await _showJsonDialog(context, '需要确认', result);
        final message = _text(result['confirm_message']);
        return message.isEmpty ? '配置变更需要确认' : message;
      }
      return '已更新配置 $key';
    });
  }

  Object? _parseConfigValue(String raw) {
    final text = raw.trim();
    if (text == 'true') return true;
    if (text == 'false') return false;
    final number = num.tryParse(text);
    if (number != null) return number;
    if ((text.startsWith('{') && text.endsWith('}')) || (text.startsWith('[') && text.endsWith(']'))) {
      try {
        return jsonDecode(text);
      } catch (_) {
        // Fall through to a plain string value.
      }
    }
    return text;
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '修改配置或重载 .env / MCP 后，部分变更会在下一轮对话或新会话生效；'
                '模型与审批模式也可在设置面板对应页面调整。',
                style: TextStyle(fontSize: 11, height: 1.4, color: Theme.of(context).colorScheme.onSurfaceVariant),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  OutlinedButton.icon(
                    onPressed: _busy ? null : _reloadEnv,
                    icon: const Icon(Icons.refresh, size: 16),
                    label: const Text('重载环境变量'),
                  ),
                  OutlinedButton.icon(
                    onPressed: _busy ? null : _reloadMcp,
                    icon: const Icon(Icons.sync, size: 16),
                    label: const Text('重载 MCP 配置'),
                  ),
                  FilledButton.icon(
                    onPressed: _busy ? null : _setConfig,
                    icon: const Icon(Icons.edit_outlined, size: 16),
                    label: const Text('设置配置项'),
                  ),
                ],
              ),
              if (_busy) ...[
                const SizedBox(height: 8),
                const LinearProgressIndicator(),
              ],
            ],
          ),
        ),
        if (_output != null) _MessageBox(_output!, error: _failed),
      ],
    );
  }
}

// ------------------------------------------------------------------ probes

class _Probe {
  const _Probe({
    required this.id,
    required this.title,
    required this.method,
    required this.icon,
    this.params = const {},
  });

  final String id;
  final String title;
  final String method;
  final IconData icon;
  final Map<String, Object?> params;
}

class _ProbeResult {
  const _ProbeResult({this.json, this.error});

  final String? json;
  final String? error;
}

const List<_Probe> _probes = [
  _Probe(id: 'describe', title: '运行时描述', method: 'runtime.describe', icon: Icons.info_outline),
  _Probe(id: 'capabilities', title: '网关能力', method: 'gateway.capabilities', icon: Icons.hub_outlined),
  _Probe(id: 'setup', title: '设置状态', method: 'setup.status', icon: Icons.check_circle_outline),
  _Probe(id: 'ping', title: '连通性', method: 'ping', icon: Icons.network_ping),
  _Probe(id: 'config', title: '配置摘要', method: 'config.show', icon: Icons.tune),
  _Probe(id: 'usage-bars', title: '用量概览', method: 'usage.bars', icon: Icons.data_usage),
  _Probe(
    id: 'sessions',
    title: '活动会话',
    method: 'session.list',
    icon: Icons.forum_outlined,
    params: {'scope': 'live', 'limit': 20, 'picker': true},
  ),
  _Probe(id: 'prompt-history', title: '输入历史', method: 'prompt.history.list', icon: Icons.history),
  _Probe(id: 'plugins', title: '插件列表', method: 'plugins.list', icon: Icons.add_box_outlined),
  _Probe(id: 'mcp-status', title: 'MCP 运行状态', method: 'mcp.servers.status', icon: Icons.extension_outlined),
  _Probe(id: 'subagent-roster', title: '子代理名册', method: 'subagent.roster', icon: Icons.account_tree_outlined),
  _Probe(id: 'vault-list', title: '凭证库条目', method: 'vault.list', icon: Icons.lock_outline),
  _Probe(id: 'insights', title: '使用洞察', method: 'insights.get', icon: Icons.insights_outlined),
  _Probe(
    id: 'browser',
    title: '浏览器连接状态',
    method: 'browser.manage',
    icon: Icons.public,
    params: {'action': 'status'},
  ),
];

class _ProbesSection extends StatefulWidget {
  const _ProbesSection({required this.api, this.sessionId});

  final HermesRuntimeApi api;
  final String? sessionId;

  @override
  State<_ProbesSection> createState() => _ProbesSectionState();
}

class _ProbesSectionState extends State<_ProbesSection> {
  String? _expandedId;
  final Map<String, _ProbeResult> _results = {};
  final Set<String> _loading = {};

  Future<void> _run(_Probe probe) async {
    if (_loading.contains(probe.id)) return;
    setState(() {
      _expandedId = probe.id;
      _loading.add(probe.id);
    });
    try {
      final result = await widget.api.call(probe.method, probe.params);
      if (!mounted) return;
      setState(() => _results[probe.id] = _ProbeResult(json: _pretty(result)));
    } catch (error) {
      if (!mounted) return;
      setState(() => _results[probe.id] = _ProbeResult(error: _errorText(error)));
    } finally {
      if (mounted) setState(() => _loading.remove(probe.id));
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        for (final probe in _probes) _buildProbeCard(probe, scheme),
      ],
    );
  }

  Widget _buildProbeCard(_Probe probe, ColorScheme scheme) {
    final expanded = _expandedId == probe.id;
    final loading = _loading.contains(probe.id);
    final result = _results[probe.id];
    final summary = widget.api.describeMethod(probe.method)?.summary ?? '';
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(12),
        child: InkWell(
          borderRadius: BorderRadius.circular(12),
          onTap: loading ? null : () => _run(probe),
          child: Padding(
            padding: const EdgeInsets.all(12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(probe.icon, size: 18, color: scheme.primary),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(probe.title, style: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600)),
                          const SizedBox(height: 2),
                          Text(
                            probe.method,
                            style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant, fontFamily: 'monospace'),
                          ),
                        ],
                      ),
                    ),
                    if (loading)
                      const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                    else
                      Icon(expanded ? Icons.expand_less : Icons.play_arrow_rounded, size: 20),
                  ],
                ),
                if (expanded && result != null) ...[
                  if (summary.isNotEmpty) ...[
                    const SizedBox(height: 8),
                    Text(summary, style: TextStyle(fontSize: 11.5, height: 1.4, color: scheme.onSurfaceVariant)),
                  ],
                  const SizedBox(height: 8),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: result.error != null ? scheme.errorContainer : scheme.surfaceContainerHighest,
                      borderRadius: BorderRadius.circular(8),
                    ),
                    child: SelectableText(
                      result.error != null ? '错误：${result.error}' : (result.json ?? '{}'),
                      style: TextStyle(
                        fontSize: 11,
                        height: 1.35,
                        fontFamily: 'monospace',
                        color: result.error != null ? scheme.onErrorContainer : scheme.onSurface,
                      ),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

// ------------------------------------------------------------------ raw RPC console

class _RawRpcSection extends StatefulWidget {
  const _RawRpcSection({required this.api});

  final HermesRuntimeApi api;

  @override
  State<_RawRpcSection> createState() => _RawRpcSectionState();
}

class _RawRpcSectionState extends State<_RawRpcSection> {
  final _methodController = TextEditingController(text: 'runtime.describe');
  final _paramsController = TextEditingController(text: '{}');
  bool _running = false;
  String? _output;
  bool _failed = false;

  @override
  void dispose() {
    _methodController.dispose();
    _paramsController.dispose();
    super.dispose();
  }

  Future<void> _run() async {
    final method = _methodController.text.trim();
    if (method.isEmpty || _running) return;
    Map<String, Object?> params;
    try {
      final decoded = _paramsController.text.trim().isEmpty ? <String, Object?>{} : jsonDecode(_paramsController.text);
      if (decoded is! Map) {
        setState(() {
          _failed = true;
          _output = '参数必须是 JSON 对象，例如 {"session_id": "..."}';
        });
        return;
      }
      params = {
        for (final entry in decoded.entries) '${entry.key}': entry.value,
      };
    } catch (error) {
      setState(() {
        _failed = true;
        _output = '参数不是合法 JSON：$error';
      });
      return;
    }
    setState(() {
      _running = true;
      _failed = false;
      _output = null;
    });
    try {
      final result = await widget.api.callRaw(method, params);
      if (!mounted) return;
      setState(() => _output = _pretty(result ?? const <String, Object?>{}));
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _failed = true;
        _output = _errorText(error);
      });
    } finally {
      if (mounted) setState(() => _running = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final spec = widget.api.describeMethod(_methodController.text.trim());
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _SectionCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                controller: _methodController,
                onChanged: (_) => setState(() {}),
                decoration: const InputDecoration(
                  labelText: '方法名（OpenRPC）',
                  hintText: '如 session.worktrees、vault.list、plugin.demo.ping',
                  border: OutlineInputBorder(),
                  isDense: true,
                ),
              ),
              if (spec != null && spec.summary.isNotEmpty) ...[
                const SizedBox(height: 4),
                Text(
                  spec.summary,
                  style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant, height: 1.35),
                ),
                const SizedBox(height: 4),
                Text(
                  '参数：${spec.params.isEmpty ? (spec.openParams ? '任意 JSON' : '无') : spec.params.join(', ')}'
                  '${spec.requiredParams.isEmpty ? '' : '（必填：${spec.requiredParams.join(', ')}）'}',
                  style: TextStyle(fontSize: 10.5, color: scheme.onSurfaceVariant, fontFamily: 'monospace'),
                ),
              ],
              const SizedBox(height: 10),
              TextField(
                controller: _paramsController,
                minLines: 3,
                maxLines: 6,
                style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                decoration: const InputDecoration(
                  labelText: '参数 JSON 对象',
                  hintText: '{"session_id": "..."}',
                  border: OutlineInputBorder(),
                  isDense: true,
                ),
              ),
              const SizedBox(height: 10),
              Align(
                alignment: Alignment.centerRight,
                child: FilledButton.icon(
                  onPressed: _running ? null : _run,
                  icon: _running
                      ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                      : const Icon(Icons.play_arrow_rounded, size: 18),
                  label: const Text('执行 RPC'),
                ),
              ),
            ],
          ),
        ),
        if (_output != null)
          Container(
            width: double.infinity,
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: _failed ? scheme.errorContainer : scheme.surfaceContainerHighest,
              borderRadius: BorderRadius.circular(8),
            ),
            child: SelectableText(
              _failed ? '错误：$_output' : _output!,
              style: TextStyle(
                fontSize: 11,
                height: 1.35,
                fontFamily: 'monospace',
                color: _failed ? scheme.onErrorContainer : scheme.onSurface,
              ),
            ),
          ),
      ],
    );
  }
}
