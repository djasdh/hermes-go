import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_control_models.dart';
import '../common/selective_builder.dart';
import 'hermes_history_sheet.dart';
import 'hermes_model_sheet.dart';
import 'hermes_share.dart';

/// Bottom sheet that exposes Hermes slash commands as buttons. Typing `/...`
/// is never required.
Future<void> showHermesCommandSheet(BuildContext context, HermesChatController controller, {String? initialQuery}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    showDragHandle: true,
    builder: (sheetContext) {
      final insets = MediaQuery.viewInsetsOf(sheetContext).bottom;
      final size = MediaQuery.sizeOf(sheetContext);
      final maxHeight = size.height * 0.88;
      final minHeight = maxHeight < 320.0 ? maxHeight : 320.0;
      final height = (size.height - insets - 48).clamp(minHeight, maxHeight).toDouble();
      return Padding(
        padding: EdgeInsets.only(bottom: insets),
        child: SizedBox(
          height: height,
          child: _CommandSheet(controller: controller, hostContext: context, initialQuery: initialQuery),
        ),
      );
    },
  );
}

class _PinnedAction {
  const _PinnedAction({
    required this.command,
    required this.title,
    required this.subtitle,
    required this.icon,
    required this.onRun,
  });

  final String command;
  final String title;
  final String subtitle;
  final IconData icon;
  final Future<void> Function() onRun;
}

class _CommandSheet extends StatefulWidget {
  const _CommandSheet({required this.controller, required this.hostContext, this.initialQuery});

  final HermesChatController controller;
  final BuildContext hostContext;
  final String? initialQuery;

  @override
  State<_CommandSheet> createState() => _CommandSheetState();
}

class _CommandSheetState extends State<_CommandSheet> {
  late final TextEditingController _search;
  String _query = '';

  static const _requiredArguments = {'steer', 'goal', 'learn', 'plan', 'bg', 'btw', 'review', 'refine', 'moa'};

  static const _titles = <String, String>{
    '/help': '帮助',
    '/status': '会话状态',
    '/usage': '用量统计',
    '/context': '上下文占用',
    '/undo': '撤销上一轮',
    '/retry': '重试上一条',
    '/plan': '生成计划',
    '/goal': '设置长期目标',
    '/queue': '排队消息',
    '/steer': '注入指示',
    '/resume': '恢复历史会话',
    '/branch': '创建会话分支',
    '/save': '导出当前会话',
    '/refine': '复盘并沉淀经验',
    '/review': '代码审查',
    '/learn': '学习新技能',
    '/memory': '记忆管理',
    '/skills': '技能列表',
    '/tools': '工具列表',
    '/toolsets': '工具集列表',
    '/plugins': '插件列表',
    '/mcp': 'MCP 管理',
    '/diff': '查看工作区改动',
    '/version': 'Hermes 版本',
    '/config': '查看配置',
    '/profiles': '配置档案',
    '/background': '后台任务',
    '/bg': '后台运行任务',
    '/btw': '旁支提问',
    '/loop': '循环任务',
    '/agents': '活动代理与任务',
    '/reload': '重新加载',
    '/debug': '调试报告',
    '/billing': '账户与账单',
    '/insights': '使用洞察',
    '/image': '附加图片',
    '/copy': '复制上一条回复',
    '/whoami': '当前账号权限',
    '/profile': '当前档案',
    '/platforms': '消息平台',
  };

  static const _categoryNames = <String, String>{
    'Session': '会话',
    'Configuration': '配置与模型',
    'Info': '信息与用量',
    'Tools & Skills': '工具与技能',
    'Context': '上下文',
    'Exit': '退出',
    'TUI': '终端界面',
    'User commands': '自定义命令',
    'Plugin commands': '插件命令',
    'Skills': '技能',
    'Bundled skills': '技能包',
    '其他': '其他命令',
  };

  @override
  void initState() {
    super.initState();
    _search = TextEditingController(text: widget.initialQuery ?? '');
    _query = _search.text.trim();
    // 弹层首帧构建期间控制器同步通知 loading 会触发 markNeedsBuild；
    // 延后到首帧结束再读取命令列表。
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      unawaited(widget.controller.loadCommands());
    });
  }

  @override
  void dispose() {
    _search.dispose();
    super.dispose();
  }

  void _closeSheet() {
    if (Navigator.of(context).canPop()) Navigator.of(context).pop();
  }

  String _titleFor(String command) {
    if (_titles.containsKey(command)) return _titles[command]!;
    final bare = command.startsWith('/') ? command.substring(1) : command;
    return '/$bare';
  }

  String _categoryLabel(String raw) => _categoryNames[raw] ?? raw;

  IconData _iconFor(String command) => switch (command) {
    '/new' || '/reset' => Icons.add_comment_outlined,
    '/stop' => Icons.stop_circle_outlined,
    '/model' => Icons.swap_horiz,
    '/compress' || '/compact' => Icons.compress,
    '/title' => Icons.title,
    '/status' => Icons.monitor_heart_outlined,
    '/usage' || '/context' => Icons.insights_outlined,
    '/help' => Icons.help_outline,
    '/plan' || '/goal' => Icons.flag_outlined,
    '/queue' || '/steer' || '/loop' || '/bg' || '/btw' => Icons.low_priority,
    '/resume' || '/branch' || '/save' => Icons.fork_right,
    '/memory' => Icons.psychology_outlined,
    '/skills' || '/learn' => Icons.extension_outlined,
    '/tools' || '/toolsets' || '/mcp' || '/plugins' => Icons.build_outlined,
    '/diff' => Icons.difference_outlined,
    '/undo' || '/retry' => Icons.history,
    _ => Icons.terminal,
  };

  String _argumentLabel(String bare) => switch (bare) {
    'steer' => '要注入到任务中的内容',
    'goal' => '目标描述',
    'learn' => '要从什么内容中学习',
    'plan' => '任务描述',
    'bg' => '后台任务描述',
    'btw' => '旁支问题',
    'review' => '审查指示',
    'refine' => '改进重点',
    'moa' => '问题',
    'title' => '会话标题',
    'compress' => '关注主题（可留空）',
    _ => '参数',
  };

  List<_PinnedAction> _pinnedActions() {
    final controller = widget.controller;
    return [
      _PinnedAction(
        command: '/new',
        title: '新建会话',
        subtitle: '清空当前对话，开始全新上下文',
        icon: Icons.add_comment_outlined,
        onRun: () async {
          _closeSheet();
          await controller.runNewConversation();
        },
      ),
      _PinnedAction(
        command: '/resume',
        title: '历史会话',
        subtitle: '查看、搜索并恢复之前的对话',
        icon: Icons.history,
        onRun: () async {
          _closeSheet();
          if (widget.hostContext.mounted) {
            await showHermesHistorySheet(widget.hostContext, controller);
          }
        },
      ),
      _PinnedAction(
        command: '/stop',
        title: '停止任务',
        subtitle: controller.turnRunning ? '中断正在执行的步骤' : '当前没有运行中的任务',
        icon: Icons.stop_circle_outlined,
        onRun: () async {
          _closeSheet();
          await controller.runStopCommand();
        },
      ),
      _PinnedAction(
        command: '/model',
        title: '切换模型',
        subtitle: controller.currentModelLabel,
        icon: Icons.swap_horiz,
        onRun: () async {
          _closeSheet();
          if (widget.hostContext.mounted) {
            await showHermesModelSheet(widget.hostContext, controller);
          }
        },
      ),
      _PinnedAction(
        command: '/compress',
        title: '压缩上下文',
        subtitle: '总结较早的对话，释放上下文空间',
        icon: Icons.compress,
        onRun: () async {
          if (controller.commandRunning) return;
          final focus = await showDialog<String>(
            context: context,
            builder: (_) => _ArgumentDialog(
              title: '压缩上下文',
              description: '可以留空；也可以填写一个关注主题，让摘要更聚焦。',
              label: '关注主题（可留空）',
              optional: true,
              confirmLabel: '开始压缩',
            ),
          );
          if (focus == null || !mounted) return;
          _closeSheet();
          await controller.runCompress(focus: focus);
        },
      ),
      _PinnedAction(
        command: '/title',
        title: '设置会话标题',
        subtitle: '给当前对话起一个容易辨认的名字',
        icon: Icons.title,
        onRun: () async {
          final title = await showDialog<String>(
            context: context,
            builder: (_) => const _ArgumentDialog(
              title: '设置会话标题',
              description: '标题会保存到当前 Hermes 会话。',
              label: '会话标题',
              optional: false,
              confirmLabel: '保存标题',
            ),
          );
          if (title == null || title.isEmpty || !mounted) return;
          _closeSheet();
          await controller.runSetTitle(title);
        },
      ),
      _PinnedAction(
        command: '/export',
        title: '导出会话',
        subtitle: '导出为 Markdown 并分享',
        icon: Icons.ios_share_outlined,
        onRun: () async {
          _closeSheet();
          final target = controller.storedSessionId ?? controller.sessionId;
          final host = widget.hostContext;
          if (!host.mounted) return;
          if (target == null) {
            ScaffoldMessenger.of(host).showSnackBar(const SnackBar(content: Text('当前还没有会话，先发送一条消息再导出')));
            return;
          }
          await shareSessionExport(host, controller, sessionId: target, title: controller.sessionTitle);
        },
      ),
    ];
  }

  Future<String?> _askArgument(HermesCommandInfo command) {
    final bare = command.bareName;
    final required = _requiredArguments.contains(bare);
    return showDialog<String>(
      context: context,
      builder: (_) => _ArgumentDialog(
        title: _titleFor(command.name),
        description: command.description,
        label: _argumentLabel(bare),
        optional: !required,
        confirmLabel: '运行',
      ),
    );
  }

  Future<void> _runCatalogCommand(HermesCommandInfo command) async {
    if (widget.controller.commandRunning) return;
    String? arg;
    if (command.acceptsArgument) {
      arg = await _askArgument(command);
      if (arg == null || !mounted) return;
    }
    _closeSheet();
    await widget.controller.runCatalogCommand(command, arg: arg);
  }

  List<HermesCommandInfo> _filterCommands(List<HermesCommandInfo> commands, String query) {
    if (query.isEmpty) return commands;
    final lower = query.toLowerCase();
    return commands.where((command) {
      return command.name.toLowerCase().contains(lower) ||
          _titleFor(command.name).toLowerCase().contains(lower) ||
          command.description.toLowerCase().contains(lower) ||
          _categoryLabel(command.category).toLowerCase().contains(lower);
    }).toList();
  }

  Widget _searchResultTile(HermesCommandInfo command) {
    final controller = widget.controller;
    final title = _titleFor(command.name);
    return ListTile(
      dense: true,
      enabled: !controller.commandRunning,
      leading: Icon(_iconFor(command.name), size: 20),
      title: Text(title, style: const TextStyle(fontWeight: FontWeight.w600)),
      subtitle: Text(command.description, maxLines: 2, overflow: TextOverflow.ellipsis),
      trailing: title == command.name
          ? null
          : Text(
              command.name,
              style: TextStyle(
                fontFamily: 'JetBrainsMono',
                fontSize: 11,
                color: Theme.of(context).colorScheme.onSurfaceVariant,
              ),
            ),
      onTap: controller.commandRunning ? null : () => unawaited(_runCatalogCommand(command)),
    );
  }

  Widget _coreGrid(List<_PinnedAction> pinned) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final textScaler = MediaQuery.textScalerOf(context);
        final tileWidth = (constraints.maxWidth - 8) / 2;
        final textHeight =
            textScaler.scale(13) * 1.6 + 2 + textScaler.scale(11) * 1.6 + 16;
        return GridView.builder(
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          padding: EdgeInsets.zero,
          itemCount: pinned.length,
          gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: 2,
            crossAxisSpacing: 8,
            mainAxisSpacing: 8,
            mainAxisExtent: math.max(tileWidth / 2.35, textHeight),
          ),
          itemBuilder: (context, index) {
            final action = pinned[index];
            final scheme = Theme.of(context).colorScheme;
            return Material(
              color: scheme.surfaceContainerLow,
              borderRadius: BorderRadius.circular(14),
              child: InkWell(
                borderRadius: BorderRadius.circular(14),
                onTap: () => unawaited(action.onRun()),
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
                  child: Row(
                    children: [
                      Icon(action.icon, size: 20, color: scheme.primary),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Column(
                          mainAxisAlignment: MainAxisAlignment.center,
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              action.title,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700),
                            ),
                            const SizedBox(height: 2),
                            Text(
                              action.subtitle,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            );
          },
        );
      },
    );
  }

  Widget _banner({
    required IconData icon,
    required String text,
    Color? color,
    Color? foreground,
    String? actionLabel,
    VoidCallback? onAction,
  }) {
    final scheme = Theme.of(context).colorScheme;
    final background = color ?? scheme.errorContainer;
    final fg = foreground ?? scheme.onErrorContainer;
    return Container(
      padding: const EdgeInsets.fromLTRB(12, 8, 8, 8),
      decoration: BoxDecoration(color: background, borderRadius: BorderRadius.circular(12)),
      child: Row(
        children: [
          Icon(icon, size: 18, color: fg),
          const SizedBox(width: 8),
          Expanded(
            child: Text(text, style: TextStyle(color: fg, fontSize: 12, height: 1.35)),
          ),
          if (actionLabel != null && onAction != null)
            TextButton(
              onPressed: onAction,
              style: TextButton.styleFrom(foregroundColor: fg, visualDensity: VisualDensity.compact),
              child: Text(actionLabel),
            ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final scheme = Theme.of(context).colorScheme;
    return SelectiveListenableBuilder(
      listenable: controller,
      selector: () => (
        controller.commandsCatalog,
        controller.commandsLoading,
        controller.commandsError,
        controller.commandRunning,
        controller.status.connection,
        controller.turnRunning,
        controller.currentModelLabel,
        controller.sessionTitle,
        controller.sessionId,
        controller.storedSessionId,
      ),
      builder: (context) {
        final query = _query.trim();
        final lowerQuery = query.toLowerCase();
        final pinned = _pinnedActions();
        final pinnedMatches = query.isEmpty
            ? const <_PinnedAction>[]
            : pinned
                  .where(
                    (action) =>
                        action.title.toLowerCase().contains(lowerQuery) ||
                        action.command.toLowerCase().contains(lowerQuery) ||
                        action.subtitle.toLowerCase().contains(lowerQuery),
                  )
                  .toList();
        final catalog = controller.commandsCatalog;

        return Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 0, 8, 6),
              child: Row(
                children: [
                  const Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text('命令面板', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700)),
                        SizedBox(height: 2),
                        Text('不用输入 /，点选命令即可运行', style: TextStyle(fontSize: 12)),
                      ],
                    ),
                  ),
                  IconButton(
                    tooltip: '刷新命令列表',
                    onPressed: controller.commandsLoading || controller.status.connection != 'connected'
                        ? null
                        : () => unawaited(controller.loadCommands()),
                    icon: controller.commandsLoading
                        ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                        : const Icon(Icons.refresh),
                  ),
                ],
              ),
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 0, 20, 8),
              child: TextField(
                controller: _search,
                onChanged: (value) => setState(() => _query = value),
                decoration: InputDecoration(
                  hintText: '搜索命令，例如 状态、计划、压缩',
                  prefixIcon: const Icon(Icons.search),
                  isDense: true,
                  border: const OutlineInputBorder(),
                  suffixIcon: _query.isEmpty
                      ? null
                      : IconButton(
                          tooltip: '清除',
                          onPressed: () {
                            _search.clear();
                            setState(() => _query = '');
                          },
                          icon: const Icon(Icons.close),
                        ),
                ),
              ),
            ),
            if (controller.commandRunning) const LinearProgressIndicator(minHeight: 2),
            Expanded(
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                children: [
                  if (query.isNotEmpty) ...[
                    for (final action in pinnedMatches)
                      ListTile(
                        dense: true,
                        leading: Icon(action.icon, size: 20),
                        title: Text(action.title, style: const TextStyle(fontWeight: FontWeight.w600)),
                        subtitle: Text(action.subtitle, maxLines: 2, overflow: TextOverflow.ellipsis),
                        trailing: Text(
                          action.command,
                          style: TextStyle(fontFamily: 'JetBrainsMono', fontSize: 11, color: scheme.onSurfaceVariant),
                        ),
                        onTap: () => unawaited(action.onRun()),
                      ),
                    for (final category in catalog.categories)
                      for (final command in _filterCommands(category.commands, query)) _searchResultTile(command),
                    if (pinnedMatches.isEmpty &&
                        catalog.categories.every((category) => _filterCommands(category.commands, query).isEmpty))
                      Padding(
                        padding: const EdgeInsets.symmetric(vertical: 36),
                        child: Center(
                          child: Text(
                            controller.commandsLoading ? '正在读取命令…' : '没有匹配的命令',
                            style: TextStyle(color: scheme.onSurfaceVariant),
                          ),
                        ),
                      ),
                  ] else ...[
                    Padding(
                      padding: const EdgeInsets.fromLTRB(4, 2, 4, 8),
                      child: Text(
                        '快捷操作',
                        style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
                      ),
                    ),
                    _coreGrid(pinned),
                    const SizedBox(height: 16),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
                      child: Row(
                        children: [
                          Expanded(
                            child: Text(
                              '更多命令',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w700,
                                color: scheme.onSurfaceVariant,
                              ),
                            ),
                          ),
                          if (controller.status.connection != 'connected')
                            Text('未连接 Hermes，部分命令不可用', style: TextStyle(fontSize: 11, color: scheme.error)),
                        ],
                      ),
                    ),
                    if (controller.commandsError != null) ...[
                      _banner(
                        icon: Icons.error_outline,
                        text: '读取命令列表失败：${controller.commandsError}',
                        actionLabel: '重试',
                        onAction: () => unawaited(controller.loadCommands()),
                      ),
                      const SizedBox(height: 8),
                    ],
                    if (catalog.categories.isEmpty && controller.commandsLoading)
                      const Padding(
                        padding: EdgeInsets.symmetric(vertical: 24),
                        child: Center(child: CircularProgressIndicator()),
                      )
                    else if (catalog.categories.isEmpty && controller.commandsError == null)
                      Padding(
                        padding: const EdgeInsets.symmetric(vertical: 16),
                        child: Text(
                          '没有从 Hermes 读取到更多命令，快捷操作仍可使用。',
                          style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                        ),
                      ),
                    for (var index = 0; index < catalog.categories.length; index++) ...[
                      _categorySection(catalog.categories[index], index),
                    ],
                  ],
                ],
              ),
            ),
          ],
        );
      },
    );
  }

  Widget _categorySection(HermesCommandCategory category, int index) {
    final scheme = Theme.of(context).colorScheme;
    return Card(
      elevation: 0,
      color: scheme.surfaceContainerLow,
      margin: const EdgeInsets.only(bottom: 8),
      child: ExpansionTile(
        key: PageStorageKey<String>('command-category-${category.name}'),
        initiallyExpanded: index < 3,
        shape: const Border(),
        collapsedShape: const Border(),
        title: Text(_categoryLabel(category.name), style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
        subtitle: Text('${category.commands.length} 条命令', style: const TextStyle(fontSize: 11)),
        children: [for (final command in category.commands) _searchResultTile(command)],
      ),
    );
  }
}

class _ArgumentDialog extends StatefulWidget {
  const _ArgumentDialog({
    required this.title,
    required this.description,
    required this.label,
    required this.optional,
    required this.confirmLabel,
  });

  final String title;
  final String description;
  final String label;
  final bool optional;
  final String confirmLabel;

  @override
  State<_ArgumentDialog> createState() => _ArgumentDialogState();
}

class _ArgumentDialogState extends State<_ArgumentDialog> {
  final _controller = TextEditingController();
  String? _error;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  void _submit() {
    final text = _controller.text.trim();
    if (!widget.optional && text.isEmpty) {
      setState(() => _error = '请填写${widget.label}');
      return;
    }
    Navigator.of(context).pop(text);
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return AlertDialog(
      title: Text(widget.title),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (widget.description.isNotEmpty) ...[
              Text(widget.description, style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant, height: 1.4)),
              const SizedBox(height: 12),
            ],
            TextField(
              controller: _controller,
              autofocus: true,
              minLines: 1,
              maxLines: 3,
              textInputAction: TextInputAction.done,
              onSubmitted: (_) => _submit(),
              decoration: InputDecoration(
                labelText: widget.label,
                errorText: _error,
                border: const OutlineInputBorder(),
              ),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('取消')),
        FilledButton(onPressed: _submit, child: Text(widget.confirmLabel)),
      ],
    );
  }
}
