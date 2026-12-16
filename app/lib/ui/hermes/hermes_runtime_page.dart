import 'dart:convert';

import 'package:flutter/material.dart';

import '../../runtime/hermes_gateway_client.dart';
import '../../runtime/hermes_runtime_api.dart';
import '../../runtime/hermes_runtime_client.dart';

/// Read-only runtime capability browser.
///
/// Every entry calls the upstream Hermes Gateway method through
/// [HermesRuntimeApi] and shows the raw JSON response. It exists to verify that
/// the bundled PRoot runtime (or a remote server) exposes Hermes' base
/// features, without duplicating each feature's UI in Dart.
class HermesRuntimePanel extends StatefulWidget {
  const HermesRuntimePanel({super.key, required this.api, this.sessionId});

  final HermesRuntimeApi api;
  final String? sessionId;

  @override
  State<HermesRuntimePanel> createState() => _HermesRuntimePanelState();
}

class _Probe {
  const _Probe({
    required this.id,
    required this.title,
    required this.method,
    required this.icon,
    this.params = const {},
    this.requiresSession = false,
  });

  final String id;
  final String title;
  final String method;
  final IconData icon;
  final Map<String, Object?> params;
  final bool requiresSession;
}

class _ProbeResult {
  const _ProbeResult({this.json, this.error, this.method});

  final String? json;
  final String? error;
  final String? method;
}

class _Section {
  const _Section(this.title, this.probes);

  final String title;
  final List<_Probe> probes;
}

const List<_Section> _sections = [
  _Section('连接与能力', [
    _Probe(id: 'describe', title: '运行时描述', method: 'runtime.describe', icon: Icons.info_outline),
    _Probe(id: 'capabilities', title: '网关能力', method: 'gateway.capabilities', icon: Icons.hub_outlined),
    _Probe(id: 'setup', title: '设置状态', method: 'setup.status', icon: Icons.check_circle_outline),
    _Probe(id: 'ping', title: '连通性', method: 'ping', icon: Icons.network_ping),
  ]),
  _Section('工具与扩展', [
    _Probe(id: 'tools', title: '工具集', method: 'tools.list', icon: Icons.handyman_outlined),
    _Probe(id: 'tools-show', title: '工具详情', method: 'tools.show', icon: Icons.build_outlined),
    _Probe(
      id: 'skills',
      title: '技能列表',
      method: 'skills.manage',
      icon: Icons.auto_awesome_outlined,
      params: {'action': 'list'},
    ),
    _Probe(id: 'mcp', title: 'MCP 服务器', method: 'mcp.servers.list', icon: Icons.extension_outlined),
    _Probe(id: 'mcp-catalog', title: 'MCP 目录', method: 'mcp.catalog', icon: Icons.widgets_outlined),
    _Probe(id: 'plugins', title: '插件列表', method: 'plugins.list', icon: Icons.add_box_outlined),
  ]),
  _Section('自动化与工作区', [
    _Probe(
      id: 'cron',
      title: '定时任务',
      method: 'cron.manage',
      icon: Icons.schedule_outlined,
      params: {'action': 'list'},
    ),
    _Probe(id: 'projects', title: '项目列表', method: 'projects.list', icon: Icons.folder_outlined),
    _Probe(id: 'profiles', title: '配置档案', method: 'profiles.list', icon: Icons.badge_outlined),
    _Probe(id: 'config', title: '配置摘要', method: 'config.show', icon: Icons.tune),
    _Probe(id: 'prompt-history', title: '输入历史', method: 'prompt.history.list', icon: Icons.history),
  ]),
  _Section('会话与诊断', [
    _Probe(id: 'usage-bars', title: '用量概览', method: 'usage.bars', icon: Icons.data_usage),
    _Probe(id: 'sessions', title: '活动会话', method: 'session.list', icon: Icons.forum_outlined, params: {
      'scope': 'live',
      'limit': 20,
      'picker': true,
    }),
    _Probe(
      id: 'session-usage',
      title: '当前会话用量',
      method: 'session.usage',
      icon: Icons.stacked_line_chart,
      requiresSession: true,
    ),
    _Probe(
      id: 'session-stats',
      title: '当前会话统计',
      method: 'session.stats',
      icon: Icons.analytics_outlined,
      requiresSession: true,
    ),
    _Probe(
      id: 'rollback',
      title: '回滚检查点',
      method: 'rollback.list',
      icon: Icons.restore,
      requiresSession: true,
    ),
    _Probe(id: 'subagents', title: '子代理', method: 'subagent.roster', icon: Icons.account_tree_outlined),
  ]),
];

class _HermesRuntimePanelState extends State<HermesRuntimePanel> {
  String? _expandedId;
  final Map<String, _ProbeResult> _results = {};
  final Set<String> _loading = {};

  Future<void> _run(_Probe probe) async {
    if (_loading.contains(probe.id)) return;
    setState(() {
      _expandedId = probe.id;
      _loading.add(probe.id);
    });
    final sessionId = widget.sessionId;
    try {
      if (probe.requiresSession && (sessionId == null || sessionId.isEmpty)) {
        throw const HermesRuntimeException('NO_SESSION', '当前没有活动会话，先打开或新建一个会话');
      }
      final params = <String, Object?>{
        ...probe.params,
        if (probe.requiresSession) 'session_id': sessionId,
      };
      final result = await widget.api.call(probe.method, params);
      if (!mounted) return;
      setState(() {
        _results[probe.id] = _ProbeResult(
          method: probe.method,
          json: const JsonEncoder.withIndent('  ').convert(result),
        );
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _results[probe.id] = _ProbeResult(method: probe.method, error: _describeFailure(error));
      });
    } finally {
      if (mounted) setState(() => _loading.remove(probe.id));
    }
  }

  String _describeFailure(Object failure) {
    if (failure is HermesRuntimeException) {
      final reason = hermesRpcReason(failure);
      final detail = hermesRpcData(failure)['detail'];
      final message = failure.message;
      if (detail is String && detail.trim().isNotEmpty) return detail;
      return message ?? reason ?? failure.code;
    }
    return failure.toString();
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
      children: [
        Text(
          '以下入口直接调用 Hermes Gateway RPC，展示上游运行时的原始返回。点击项目运行，用于确认本机或服务器 Hermes 的基础能力是否可用。',
          style: TextStyle(fontSize: 11.5, height: 1.45, color: scheme.onSurfaceVariant),
        ),
        for (final section in _sections) ...[
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 14, 4, 6),
            child: Text(
              section.title,
              style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
            ),
          ),
          for (final probe in section.probes) _buildProbeCard(probe),
        ],
      ],
    );
  }

  Widget _buildProbeCard(_Probe probe) {
    final scheme = Theme.of(context).colorScheme;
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
