import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../state/interface_settings_state.dart';
import '../../runtime/hermes_runtime_api.dart';
import 'hermes_connection_sheet.dart';
import 'hermes_model_sheet.dart';
import 'hermes_runtime_page.dart';

/// Unified settings sheet: connection, model/API key, approvals and runtime.
Future<void> showHermesSettingsSheet(BuildContext context, HermesChatController controller, {int initialTab = 0}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    showDragHandle: true,
    builder: (sheetContext) {
      final insets = MediaQuery.viewInsetsOf(sheetContext).bottom;
      final size = MediaQuery.sizeOf(sheetContext);
      final height = (size.height - insets - 40).clamp(360.0, size.height * 0.92).toDouble();
      return Padding(
        padding: EdgeInsets.only(bottom: insets),
        child: SizedBox(
          height: height,
          child: _SettingsSheet(controller: controller, initialTab: initialTab),
        ),
      );
    },
  );
}

class _SettingsSheet extends StatelessWidget {
  const _SettingsSheet({required this.controller, required this.initialTab});

  final HermesChatController controller;
  final int initialTab;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return DefaultTabController(
      length: 5,
      initialIndex: initialTab.clamp(0, 4),
      child: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(20, 0, 20, 4),
            child: Row(
              children: [
                const Text('设置', style: TextStyle(fontSize: 19, fontWeight: FontWeight.w700)),
                const Spacer(),
                Text(
                  controller.connectionConfig.isRemote ? '服务器 Hermes' : '本机 Hermes',
                  style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                ),
              ],
            ),
          ),
          TabBar(
            isScrollable: true,
            tabAlignment: TabAlignment.start,
            tabs: const [
              Tab(icon: Icon(Icons.link, size: 20), text: '连接'),
              Tab(icon: Icon(Icons.memory, size: 20), text: '模型'),
              Tab(icon: Icon(Icons.shield_outlined, size: 20), text: '授权'),
              Tab(icon: Icon(Icons.widgets_outlined, size: 20), text: '运行时'),
              Tab(icon: Icon(Icons.dashboard_customize_outlined, size: 20), text: '界面'),
            ],
          ),
          Expanded(
            child: TabBarView(
              children: [
                HermesConnectionPanel(controller: controller),
                HermesModelPanel(controller: controller),
                _ApprovalPanel(controller: controller),
                _RuntimePanelHost(controller: controller),
                const _InterfacePanel(),
              ],
            ),
          ),
          const Divider(height: 1),
          Padding(
            padding: const EdgeInsets.fromLTRB(12, 2, 12, 6),
            child: ListTile(
              dense: true,
              contentPadding: const EdgeInsets.symmetric(horizontal: 8),
              leading: Icon(Icons.assistant_outlined, size: 20, color: scheme.onSurfaceVariant),
              title: const Text('系统默认数字助理', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600)),
              subtitle: Text(
                '打开系统设置选择默认数字助理，不会自动修改',
                style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
              ),
              trailing: Icon(Icons.open_in_new, size: 16, color: scheme.onSurfaceVariant),
              onTap: () => unawaited(_openAssistantSettings(context)),
            ),
          ),
        ],
      ),
    );
  }
}

const MethodChannel _appChannel = MethodChannel('hermes/app');

Future<void> _openAssistantSettings(BuildContext context) async {
  var opened = false;
  try {
    opened = await _appChannel.invokeMethod<bool>('assistantSettings') ?? false;
  } on PlatformException {
    opened = false;
  } on MissingPluginException {
    opened = false;
  }
  if (!opened && context.mounted) {
    ScaffoldMessenger.maybeOf(context)?.showSnackBar(
      const SnackBar(content: Text('无法打开系统默认助理设置')),
    );
  }
}

class _InterfacePanel extends StatelessWidget {
  const _InterfacePanel();

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Consumer(
      builder: (context, ref, _) {
        final settings = ref.watch(interfaceSettingsProvider);
        return ListView(
          padding: const EdgeInsets.fromLTRB(14, 12, 14, 18),
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
              child: Text(
                '对话界面',
                style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant, letterSpacing: 0.4),
              ),
            ),
            Container(
              decoration: BoxDecoration(
                color: scheme.surfaceContainerLow,
                borderRadius: BorderRadius.circular(16),
                border: Border.all(color: scheme.outlineVariant),
              ),
              clipBehavior: Clip.antiAlias,
              child: SwitchListTile(
                contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 2),
                title: const Text('思考框默认隐藏', style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600)),
                subtitle: Text(
                  '开启后 Thought 面板默认折叠，点击标题可展开',
                  style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                ),
                value: settings.thinkingCollapsedByDefault,
                onChanged: (value) => unawaited(
                  ref.read(interfaceSettingsProvider.notifier).setThinkingCollapsedByDefault(value),
                ),
              ),
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 12, 4, 0),
              child: Text(
                '更多界面设置后续会陆续加入。',
                style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
              ),
            ),
          ],
        );
      },
    );
  }
}

class _RuntimePanelHost extends StatefulWidget {
  const _RuntimePanelHost({required this.controller});

  final HermesChatController controller;

  @override
  State<_RuntimePanelHost> createState() => _RuntimePanelHostState();
}

class _RuntimePanelHostState extends State<_RuntimePanelHost> {
  late final HermesRuntimeApi _api = HermesRuntimeApi();

  @override
  void dispose() {
    _api.gateway.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: widget.controller,
      builder: (context, _) => HermesRuntimePanel(
        api: _api,
        sessionId: widget.controller.sessionId ?? widget.controller.storedSessionId,
      ),
    );
  }
}

class _ApprovalPanel extends StatefulWidget {
  const _ApprovalPanel({required this.controller});

  final HermesChatController controller;

  @override
  State<_ApprovalPanel> createState() => _ApprovalPanelState();
}

class _ApprovalPanelState extends State<_ApprovalPanel> {
  bool _requested = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _requested) return;
      _requested = true;
      unawaited(widget.controller.loadApprovalSettings());
    });
  }

  Future<void> _selectMode(String mode) async {
    final ok = await widget.controller.setApprovalMode(mode);
    if (!ok && mounted) {
      final message = widget.controller.approvalError ?? '切换审批模式失败';
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message)));
    }
  }

  Future<void> _toggleYolo(bool enabled) async {
    final ok = await widget.controller.setSessionYolo(enabled);
    if (!ok && mounted) {
      final message = widget.controller.approvalError ?? '设置本会话自动批准失败';
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message)));
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final scheme = Theme.of(context).colorScheme;
    return AnimatedBuilder(
      animation: controller,
      builder: (context, _) {
        final busy = controller.approvalBusy;
        final connected = controller.status.connection == 'connected';
        return ListView(
          padding: const EdgeInsets.fromLTRB(20, 16, 20, 24),
          children: [
            Row(
              children: [
                const Expanded(
                  child: Text('授权与自动批准', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700)),
                ),
                if (controller.approvalModeLoaded)
                  IconButton(
                    tooltip: '刷新授权设置',
                    onPressed: busy || !connected ? null : () => unawaited(controller.loadApprovalSettings()),
                    icon: const Icon(Icons.refresh),
                  ),
              ],
            ),
            Text(
              '需要授权时，对话页会自动弹出授权卡片；直接点「允许一次」「本会话允许」「始终允许」或「拒绝」即可，不需要输入 /approve 或 /deny。',
              style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant, height: 1.45),
            ),
            const SizedBox(height: 14),
            if (controller.approvalError != null) ...[
              Container(
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
                child: Text(controller.approvalError!, style: TextStyle(fontSize: 12, color: scheme.onErrorContainer)),
              ),
              const SizedBox(height: 12),
            ],
            if (controller.autoApproveActive) ...[
              Container(
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Icon(Icons.gpp_maybe_outlined, size: 18, color: scheme.onErrorContainer),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        controller.sessionYolo ? '当前会话已开启自动批准：危险命令将直接执行，不再询问。' : '审批模式已关闭：所有危险操作都会直接放行，不再弹出授权卡片。',
                        style: TextStyle(fontSize: 12, color: scheme.onErrorContainer, height: 1.4),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
            ],
            Text(
              '审批模式',
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
            ),
            const SizedBox(height: 2),
            Text('这是 Hermes 配置档案的全局设置，会影响之后的所有会话。', style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant)),
            const SizedBox(height: 8),
            _modeCard(
              mode: 'manual',
              title: '手动审批',
              description: '每次危险操作都弹出授权卡片，由你决定允许一次、本会话、始终或拒绝。',
              icon: Icons.verified_user_outlined,
              busy: busy,
              connected: connected,
            ),
            _modeCard(
              mode: 'smart',
              title: '智能审批',
              description: '常规操作自动放行，只有高风险或异常操作才请求授权。',
              icon: Icons.auto_awesome_outlined,
              busy: busy,
              connected: connected,
            ),
            _modeCard(
              mode: 'off',
              title: '关闭审批',
              description: '所有危险操作全部放行，不再请求授权。请只在完全信任任务时使用。',
              icon: Icons.gpp_maybe_outlined,
              busy: busy,
              connected: connected,
              danger: true,
            ),
            const SizedBox(height: 16),
            Text(
              '当前会话',
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
            ),
            const SizedBox(height: 8),
            Card(
              elevation: 0,
              color: scheme.surfaceContainerLow,
              margin: EdgeInsets.zero,
              child: SwitchListTile.adaptive(
                value: controller.sessionYolo,
                onChanged: busy || !connected ? null : (value) => unawaited(_toggleYolo(value)),
                secondary: Icon(
                  Icons.bolt_outlined,
                  color: controller.sessionYolo ? scheme.error : scheme.onSurfaceVariant,
                ),
                title: const Text('本会话自动批准（YOLO）'),
                subtitle: Text(
                  controller.sessionId == null
                      ? '仅对当前会话跳过危险命令授权；开启时会自动创建一个会话，新建会话后恢复关闭。'
                      : '仅对当前会话跳过危险命令授权；新建会话或切换连接后自动恢复关闭。',
                  style: const TextStyle(fontSize: 12, height: 1.4),
                ),
              ),
            ),
            const SizedBox(height: 10),
            Text(
              '提示：如果对话中同时出现多个授权请求，它们会依次显示在输入框上方，每个请求单独处理。',
              style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant, height: 1.4),
            ),
          ],
        );
      },
    );
  }

  Widget _modeCard({
    required String mode,
    required String title,
    required String description,
    required IconData icon,
    required bool busy,
    required bool connected,
    bool danger = false,
  }) {
    final controller = widget.controller;
    final scheme = Theme.of(context).colorScheme;
    final selected = controller.approvalMode == mode;
    final accent = danger ? scheme.error : scheme.primary;
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: selected ? scheme.secondaryContainer : scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          borderRadius: BorderRadius.circular(14),
          onTap: busy || !connected ? null : () => unawaited(_selectMode(mode)),
          child: Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(14),
              border: Border.all(color: selected ? accent : scheme.outlineVariant, width: selected ? 1.5 : 1),
            ),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(
                  padding: const EdgeInsets.only(top: 2),
                  child: Icon(
                    selected ? Icons.radio_button_checked : Icons.radio_button_unchecked,
                    size: 20,
                    color: selected ? accent : scheme.onSurfaceVariant,
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Icon(icon, size: 18, color: selected ? accent : scheme.onSurfaceVariant),
                          const SizedBox(width: 6),
                          Text(
                            title,
                            style: TextStyle(
                              fontWeight: FontWeight.w700,
                              color: selected ? scheme.onSecondaryContainer : scheme.onSurface,
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Text(
                        description,
                        style: TextStyle(
                          fontSize: 12,
                          height: 1.4,
                          color: selected ? scheme.onSecondaryContainer : scheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
