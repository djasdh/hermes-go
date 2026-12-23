import 'dart:async';

import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_control_models.dart';
import '../common/selective_builder.dart';
import 'hermes_share.dart';

/// Opens the Hermes session history sheet, where previous conversations can be
/// searched, resumed, renamed or deleted.
Future<void> showHermesHistorySheet(BuildContext context, HermesChatController controller) {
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
          child: HermesHistoryPanel(controller: controller),
        ),
      );
    },
  );
}

/// Mobile-first list of Hermes sessions with search, resume, rename and delete.
///
/// Public so it can be embedded or tested without opening the bottom sheet.
class HermesHistoryPanel extends StatefulWidget {
  const HermesHistoryPanel({super.key, required this.controller});

  final HermesChatController controller;

  @override
  State<HermesHistoryPanel> createState() => _HermesHistoryPanelState();
}

class _HermesHistoryPanelState extends State<HermesHistoryPanel> {
  final _search = TextEditingController();
  Timer? _debounce;
  String _query = '';
  String? _busyId;
  static const _provisionalBusyId = '__provisional__';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(widget.controller.loadSessions(query: ''));
    });
  }

  @override
  void dispose() {
    _debounce?.cancel();
    _search.dispose();
    super.dispose();
  }

  void _onSearchChanged(String value) {
    _debounce?.cancel();
    setState(() => _query = value);
    final trimmed = value.trim();
    if (trimmed.isEmpty) {
      unawaited(widget.controller.loadSessions(query: ''));
      return;
    }
    _debounce = Timer(const Duration(milliseconds: 300), () {
      if (!mounted) return;
      unawaited(widget.controller.loadSessions(query: trimmed));
    });
  }

  void _onSearchSubmitted(String value) {
    _debounce?.cancel();
    if (_query != value) setState(() => _query = value);
    unawaited(widget.controller.loadSessions(query: value.trim()));
  }

  void _clearSearch() {
    _debounce?.cancel();
    _search.clear();
    setState(() => _query = '');
    unawaited(widget.controller.loadSessions(query: ''));
  }

  void _refresh() {
    _debounce?.cancel();
    unawaited(widget.controller.loadSessions(query: _query.trim()));
  }

  Future<void> _refreshConnection() async {
    final controller = widget.controller;
    await controller.refreshStatus();
    if (!mounted) return;
    if (controller.status.connection == 'connected') {
      await controller.loadSessions(query: _query.trim());
    }
  }

  void _startNewConversation() {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    final navigator = Navigator.of(context);
    unawaited(navigator.maybePop());
    unawaited(controller.runNewConversation());
  }

  Future<void> _resume(HermesSessionSummary row) async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    final navigator = Navigator.of(context);
    if (controller.isCurrentSession(row)) {
      unawaited(navigator.maybePop());
      return;
    }
    if (controller.turnRunning) return;
    setState(() => _busyId = row.targetId);
    var ok = false;
    try {
      ok = await controller.resumeSession(row.targetId);
    } catch (_) {
      // The controller reports failures through sessionActionError.
      ok = false;
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
    if (!mounted) return;
    if (ok) unawaited(navigator.maybePop());
  }

  Future<void> _rename(HermesSessionSummary row) async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    final title = await showDialog<String>(
      context: context,
      builder: (_) => _RenameSessionDialog(initialTitle: row.title),
    );
    if (title == null || !mounted) return;
    if (controller.sessionBusy) return;
    setState(() => _busyId = row.targetId);
    try {
      await controller.renameSession(row.targetId, title);
    } catch (_) {
      // The controller reports failures through sessionActionError.
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  Future<void> _renameProvisional() async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    final currentTitle = controller.provisionalTitle;
    final title = await showDialog<String>(
      context: context,
      builder: (_) => _RenameSessionDialog(initialTitle: currentTitle == '新会话' ? '' : currentTitle),
    );
    if (title == null || !mounted) return;
    if (controller.sessionBusy) return;
    setState(() => _busyId = _provisionalBusyId);
    try {
      await controller.renameProvisionalSession(title);
    } catch (_) {
      // The controller reports failures through sessionActionError.
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  Future<void> _togglePin(HermesSessionSummary row) async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    setState(() => _busyId = row.targetId);
    try {
      await controller.setSessionPinned(row.targetId, !row.pinned);
    } catch (_) {
      // The controller reports failures through sessionActionError.
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  Future<void> _export(HermesSessionSummary row) async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    setState(() => _busyId = row.targetId);
    try {
      await shareSessionExport(context, controller, sessionId: row.targetId, title: row.displayTitle);
    } catch (_) {
      // The controller reports failures through sessionActionError.
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  Future<void> _delete(HermesSessionSummary row) async {
    final controller = widget.controller;
    if (controller.sessionBusy) return;
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: const Icon(Icons.delete_outline),
        title: const Text('删除会话？'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('将删除「${row.displayTitle}」。'),
            const SizedBox(height: 8),
            const Text('会话记录会从 Hermes 服务器移除，无法恢复。'),
          ],
        ),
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
    if (controller.sessionBusy) return;
    setState(() => _busyId = row.targetId);
    try {
      await controller.deleteSession(row.targetId);
    } catch (_) {
      // The controller reports failures through sessionActionError.
    } finally {
      if (mounted) setState(() => _busyId = null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final scheme = Theme.of(context).colorScheme;
    return SelectiveListenableBuilder(
      listenable: controller,
      selector: () => (
        controller.sessionsLoading,
        controller.sessionBusy,
        controller.sessions,
        controller.hasProvisionalSession,
        controller.provisionalTitle,
        controller.status.connection,
        controller.sessionActionError,
        controller.sessionsError,
        controller.turnRunning,
        controller.sessionId,
        controller.storedSessionId,
        controller.sessionsNextCursor,
      ),
      builder: (context) {
        final loading = controller.sessionsLoading;
        final busy = controller.sessionBusy;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 0, 8, 6),
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const Text('历史会话', style: TextStyle(fontSize: 19, fontWeight: FontWeight.w700)),
                        const SizedBox(height: 2),
                        Text('从 Hermes 恢复之前的对话', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                      ],
                    ),
                  ),
                  IconButton(
                    tooltip: '刷新会话列表',
                    onPressed: loading || busy ? null : _refresh,
                    icon: loading
                        ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                        : const Icon(Icons.refresh),
                  ),
                ],
              ),
            ),
            if (loading) const LinearProgressIndicator(minHeight: 2),
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 0, 20, 8),
              child: TextField(
                controller: _search,
                onChanged: _onSearchChanged,
                onSubmitted: _onSearchSubmitted,
                textInputAction: TextInputAction.search,
                decoration: InputDecoration(
                  hintText: '搜索标题或会话 ID',
                  prefixIcon: const Icon(Icons.search),
                  isDense: true,
                  filled: true,
                  border: OutlineInputBorder(borderRadius: BorderRadius.circular(14)),
                  enabledBorder: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(14),
                    borderSide: BorderSide(color: scheme.outlineVariant),
                  ),
                  focusedBorder: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(14),
                    borderSide: BorderSide(color: scheme.primary, width: 1.6),
                  ),
                  suffixIcon: _query.isEmpty
                      ? null
                      : IconButton(tooltip: '清除', onPressed: _clearSearch, icon: const Icon(Icons.close)),
                ),
              ),
            ),
            Expanded(child: _buildBody(context, controller)),
          ],
        );
      },
    );
  }

  Widget _buildBody(BuildContext context, HermesChatController controller) {
    final scheme = Theme.of(context).colorScheme;
    final connected = controller.status.connection == 'connected';
    final rows = controller.sessions;
    final query = _query.trim();
    final actionError = controller.sessionActionError;
    final listError = controller.sessionsError;

    if (!connected) {
      return ListView(
        padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
        children: [
          if (actionError != null) ...[
            _HistoryBanner(
              color: scheme.errorContainer,
              foreground: scheme.onErrorContainer,
              icon: Icons.error_outline,
              text: actionError,
            ),
            const SizedBox(height: 12),
          ],
          _HistoryBanner(
            color: scheme.surfaceContainerHighest,
            foreground: scheme.onSurfaceVariant,
            icon: Icons.link_off,
            text: '请先在设置中连接本机或服务器 Hermes，再查看历史会话。',
          ),
          const SizedBox(height: 16),
          Center(
            child: OutlinedButton.icon(
              onPressed: () => unawaited(_refreshConnection()),
              icon: const Icon(Icons.refresh, size: 18),
              label: const Text('刷新连接'),
            ),
          ),
        ],
      );
    }

    final showErrorBanner = listError != null && rows.isNotEmpty;
    final showTurnBanner = controller.turnRunning && rows.isNotEmpty;
    return Column(
      children: [
        if (actionError != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 4, 16, 0),
            child: _HistoryBanner(
              color: scheme.errorContainer,
              foreground: scheme.onErrorContainer,
              icon: Icons.error_outline,
              text: actionError,
            ),
          ),
        if (showErrorBanner)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
            child: _HistoryBanner(
              color: scheme.errorContainer,
              foreground: scheme.onErrorContainer,
              icon: Icons.error_outline,
              text: '读取历史会话失败：$listError',
              actionLabel: '重试',
              onAction: _refresh,
            ),
          ),
        if (showTurnBanner)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
            child: _HistoryBanner(
              color: scheme.surfaceContainerHighest,
              foreground: scheme.onSurfaceVariant,
              icon: Icons.info_outline,
              text: '当前任务运行中，停止或等待完成后再切换会话（仍可重命名或新建会话）。',
            ),
          ),
        Expanded(
          child: rows.isEmpty && !controller.hasProvisionalSession
              ? _buildEmpty(context, controller, query: query, error: listError)
              : _buildList(controller),
        ),
      ],
    );
  }

  Widget _buildEmpty(
    BuildContext context,
    HermesChatController controller, {
    required String query,
    required String? error,
  }) {
    final scheme = Theme.of(context).colorScheme;
    if (controller.sessionsLoading) {
      return Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const CircularProgressIndicator(),
            const SizedBox(height: 12),
            Text('正在加载历史会话…', style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant)),
          ],
        ),
      );
    }
    if (error != null) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.error_outline, size: 40, color: scheme.error),
              const SizedBox(height: 10),
              Text(
                '读取历史会话失败',
                style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: scheme.onSurface),
              ),
              const SizedBox(height: 4),
              Text(
                error,
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant, height: 1.4),
              ),
              const SizedBox(height: 14),
              OutlinedButton.icon(
                onPressed: _refresh,
                icon: const Icon(Icons.refresh, size: 18),
                label: const Text('重试'),
              ),
            ],
          ),
        ),
      );
    }
    final searching = query.isNotEmpty;
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(searching ? Icons.search_off : Icons.forum_outlined, size: 40, color: scheme.onSurfaceVariant),
            const SizedBox(height: 10),
            Text(
              searching ? '没有匹配的会话' : '还没有历史会话',
              style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: scheme.onSurface),
            ),
            const SizedBox(height: 4),
            Text(
              searching ? '试试其他标题或会话 ID' : '发送第一条消息后，会话会保存在 Hermes 中',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant, height: 1.4),
            ),
          ],
        ),
      ),
    );
  }

  String _dateBucket(DateTime? timestamp, DateTime today) {
    if (timestamp == null) return '更早';
    final local = timestamp.toLocal();
    final date = DateTime(local.year, local.month, local.day);
    final days = today.difference(date).inDays;
    if (days <= 0) return '今天';
    if (days == 1) return '昨天';
    if (days < 7) return '7 天内';
    if (days < 30) return '30 天内';
    return '更早';
  }

  List<({String? header, HermesSessionSummary? row})> _buildEntries(HermesChatController controller) {
    final entries = <({String? header, HermesSessionSummary? row})>[];
    final now = DateTime.now();
    final today = DateTime(now.year, now.month, now.day);
    final pinned = <HermesSessionSummary>[];
    final grouped = <String, List<HermesSessionSummary>>{};
    const order = ['今天', '昨天', '7 天内', '30 天内', '更早'];
    for (final row in controller.sessions) {
      if (row.pinned) {
        pinned.add(row);
      } else {
        grouped.putIfAbsent(_dateBucket(row.lastActiveDateTime, today), () => []).add(row);
      }
    }
    void addGroup(String label, List<HermesSessionSummary> rows) {
      if (rows.isEmpty) return;
      entries.add((header: label, row: null));
      for (final row in rows) {
        entries.add((header: null, row: row));
      }
    }

    addGroup('置顶', pinned);
    for (final label in order) {
      addGroup(label, grouped[label] ?? const []);
    }
    return entries;
  }

  Widget _buildList(HermesChatController controller) {
    final entries = _buildEntries(controller);
    final showProvisional = controller.hasProvisionalSession;
    final hasMore = controller.sessionsNextCursor != null && !controller.sessionsLoading;
    final headerCount = showProvisional ? 2 : 1;
    final itemCount = headerCount + entries.length + (hasMore ? 1 : 0);
    return ListView.builder(
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
      itemCount: itemCount,
      itemBuilder: (context, index) {
        if (index == 0) {
          return Padding(
            padding: const EdgeInsets.only(bottom: 10),
            child: _NewConversationTile(busy: controller.sessionBusy, onTap: _startNewConversation),
          );
        }
        if (showProvisional && index == 1) {
          return Padding(
            padding: const EdgeInsets.only(bottom: 10),
            child: _ProvisionalSessionCard(
              key: const ValueKey<String>('hermes-provisional-session'),
              title: controller.provisionalTitle,
              busy: controller.sessionBusy,
              showSpinner: _busyId == _provisionalBusyId,
              onTap: () => unawaited(Navigator.of(context).maybePop()),
              onRename: () => unawaited(_renameProvisional()),
            ),
          );
        }
        final entryIndex = index - headerCount;
        if (entryIndex < entries.length) {
          final entry = entries[entryIndex];
          final header = entry.header;
          if (header != null) {
            return _SectionHeader(label: header);
          }
          final row = entry.row!;
          return Padding(
            padding: const EdgeInsets.only(bottom: 10),
            child: _SessionCard(
              key: ValueKey<String>('hermes-session-${row.targetId}'),
              session: row,
              current: controller.isCurrentSession(row),
              busy: controller.sessionBusy,
              resumeDisabled: controller.turnRunning,
              showSpinner: _busyId == row.targetId,
              onTap: () => unawaited(_resume(row)),
              onRename: () => unawaited(_rename(row)),
              onTogglePin: () => unawaited(_togglePin(row)),
              onExport: () => unawaited(_export(row)),
              onDelete: () => unawaited(_delete(row)),
            ),
          );
        }
        return Padding(
          padding: const EdgeInsets.only(top: 4),
          child: Center(
            child: OutlinedButton.icon(
              onPressed: () => unawaited(controller.loadSessions(loadMore: true)),
              icon: const Icon(Icons.expand_more, size: 18),
              label: const Text('加载更多'),
            ),
          ),
        );
      },
    );
  }
}

class _SectionHeader extends StatelessWidget {
  const _SectionHeader({required this.label});

  final String label;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 4, 4, 6),
      child: Text(
        label,
        style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
      ),
    );
  }
}

class _RenameSessionDialog extends StatefulWidget {
  const _RenameSessionDialog({required this.initialTitle});

  final String initialTitle;

  @override
  State<_RenameSessionDialog> createState() => _RenameSessionDialogState();
}

class _RenameSessionDialogState extends State<_RenameSessionDialog> {
  late final TextEditingController _title;
  String? _error;

  @override
  void initState() {
    super.initState();
    _title = TextEditingController(text: widget.initialTitle);
  }

  @override
  void dispose() {
    _title.dispose();
    super.dispose();
  }

  void _submit() {
    final trimmed = _title.text.trim();
    if (trimmed.isEmpty) {
      setState(() => _error = '请输入会话标题');
      return;
    }
    Navigator.of(context).pop(trimmed);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('重命名会话'),
      content: TextField(
        controller: _title,
        autofocus: true,
        maxLength: 200,
        textInputAction: TextInputAction.done,
        onSubmitted: (_) => _submit(),
        decoration: InputDecoration(labelText: '会话标题', errorText: _error, border: const OutlineInputBorder()),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('取消')),
        FilledButton(onPressed: _submit, child: const Text('保存')),
      ],
    );
  }
}

class _NewConversationTile extends StatelessWidget {
  const _NewConversationTile({required this.busy, required this.onTap});

  final bool busy;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Material(
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        onTap: busy ? null : onTap,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 12, 12, 12),
          child: Row(
            children: [
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(color: scheme.primaryContainer, shape: BoxShape.circle),
                child: Icon(Icons.add_comment_outlined, size: 20, color: scheme.onPrimaryContainer),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const Text(
                      '新建会话',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      '清空当前对话，开始全新上下文',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 6),
              Icon(Icons.chevron_right, color: scheme.onSurfaceVariant.withValues(alpha: busy ? 0.4 : 1)),
            ],
          ),
        ),
      ),
    );
  }
}

class _SessionCard extends StatelessWidget {
  const _SessionCard({
    super.key,
    required this.session,
    required this.current,
    required this.busy,
    required this.resumeDisabled,
    required this.showSpinner,
    required this.onTap,
    required this.onRename,
    required this.onTogglePin,
    required this.onExport,
    required this.onDelete,
  });

  final HermesSessionSummary session;
  final bool current;
  final bool busy;
  final bool resumeDisabled;
  final bool showSpinner;
  final VoidCallback onTap;
  final VoidCallback onRename;
  final VoidCallback onTogglePin;
  final VoidCallback onExport;
  final VoidCallback onDelete;

  String _metaLabel() {
    final time = _formatLastActive(session.lastActiveDateTime);
    final source = session.sourceLabel.trim();
    final parts = <String>[
      ?time,
      if (session.messageCount > 0) '${session.messageCount} 条消息',
      if (source.isNotEmpty) source,
    ];
    return parts.join(' · ');
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final preview = session.displayPreview;
    final meta = _metaLabel();
    final background = current ? scheme.primaryContainer.withValues(alpha: 0.4) : scheme.surfaceContainerLow;
    final borderColor = current ? scheme.primary : scheme.outlineVariant;
    final leadingIconColor = session.running
        ? scheme.tertiary
        : current
        ? scheme.onPrimaryContainer
        : scheme.onSurfaceVariant;

    return Material(
      color: background,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: borderColor, width: current ? 1.2 : 1),
      ),
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        onTap: busy || (resumeDisabled && !current) ? null : onTap,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 10, 4, 10),
          child: Row(
            children: [
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(
                  color: current ? scheme.primaryContainer : scheme.surfaceContainerHighest,
                  shape: BoxShape.circle,
                ),
                child: Icon(
                  session.running ? Icons.sync : Icons.chat_bubble_outline,
                  size: 20,
                  color: leadingIconColor,
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            session.displayTitle,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600),
                          ),
                        ),
                        if (current) ...[
                          const SizedBox(width: 4),
                          _SessionBadge(
                            label: '当前',
                            background: scheme.primaryContainer,
                            foreground: scheme.onPrimaryContainer,
                          ),
                        ],
                        if (session.running) ...[
                          const SizedBox(width: 4),
                          _SessionBadge(
                            label: '运行中',
                            background: scheme.tertiaryContainer,
                            foreground: scheme.onTertiaryContainer,
                          ),
                        ],
                        if (session.pinned) ...[
                          const SizedBox(width: 4),
                          Tooltip(
                            message: '已置顶',
                            child: Icon(Icons.push_pin_outlined, size: 14, color: scheme.onSurfaceVariant),
                          ),
                        ],
                      ],
                    ),
                    if (preview != null && preview.trim().isNotEmpty) ...[
                      const SizedBox(height: 3),
                      Text(
                        preview,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant, height: 1.3),
                      ),
                    ],
                    if (meta.isNotEmpty) ...[
                      const SizedBox(height: 3),
                      Text(
                        meta,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(width: 2),
              if (showSpinner)
                const Padding(
                  padding: EdgeInsets.only(left: 4),
                  child: SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
                ),
              PopupMenuButton<String>(
                tooltip: '更多操作',
                enabled: !busy,
                icon: Icon(Icons.more_vert, color: scheme.onSurfaceVariant),
                onSelected: (value) {
                  if (busy) return;
                  if (value == 'rename') {
                    onRename();
                  } else if (value == 'pin') {
                    onTogglePin();
                  } else if (value == 'export') {
                    onExport();
                  } else if (value == 'delete') {
                    onDelete();
                  }
                },
                itemBuilder: (menuContext) => [
                  const PopupMenuItem<String>(
                    value: 'rename',
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [Icon(Icons.edit_outlined, size: 18), SizedBox(width: 8), Text('重命名')],
                    ),
                  ),
                  PopupMenuItem<String>(
                    value: 'pin',
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(session.pinned ? Icons.push_pin : Icons.push_pin_outlined, size: 18),
                        const SizedBox(width: 8),
                        Text(session.pinned ? '取消置顶' : '置顶'),
                      ],
                    ),
                  ),
                  PopupMenuItem<String>(
                    value: 'export',
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.ios_share_outlined, size: 18, color: scheme.onSurface),
                        const SizedBox(width: 8),
                        Text('导出', style: TextStyle(color: scheme.onSurface)),
                      ],
                    ),
                  ),
                  PopupMenuItem<String>(
                    value: 'delete',
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.delete_outline, size: 18, color: scheme.error),
                        const SizedBox(width: 8),
                        Text('删除', style: TextStyle(color: scheme.error)),
                      ],
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _ProvisionalSessionCard extends StatelessWidget {
  const _ProvisionalSessionCard({
    super.key,
    required this.title,
    required this.busy,
    required this.showSpinner,
    required this.onTap,
    required this.onRename,
  });

  final String title;
  final bool busy;
  final bool showSpinner;
  final VoidCallback onTap;
  final VoidCallback onRename;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Material(
      color: scheme.primaryContainer.withValues(alpha: 0.4),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.primary, width: 1.2),
      ),
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        onTap: busy ? null : onTap,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 10, 4, 10),
          child: Row(
            children: [
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(color: scheme.primaryContainer, shape: BoxShape.circle),
                child: Icon(Icons.chat_bubble_outline, size: 20, color: scheme.onPrimaryContainer),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600),
                          ),
                        ),
                        const SizedBox(width: 4),
                        _SessionBadge(
                          label: '当前',
                          background: scheme.primaryContainer,
                          foreground: scheme.onPrimaryContainer,
                        ),
                      ],
                    ),
                    const SizedBox(height: 3),
                    Text(
                      '尚未发送消息',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 2),
              if (showSpinner)
                const Padding(
                  padding: EdgeInsets.only(left: 4),
                  child: SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
                ),
              PopupMenuButton<String>(
                tooltip: '更多操作',
                enabled: !busy,
                icon: Icon(Icons.more_vert, color: scheme.onSurfaceVariant),
                onSelected: (value) {
                  if (busy) return;
                  if (value == 'rename') onRename();
                },
                itemBuilder: (menuContext) => const [
                  PopupMenuItem<String>(
                    value: 'rename',
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [Icon(Icons.edit_outlined, size: 18), SizedBox(width: 8), Text('重命名')],
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _SessionBadge extends StatelessWidget {
  const _SessionBadge({required this.label, required this.background, required this.foreground});

  final String label;
  final Color background;
  final Color foreground;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1.5),
      decoration: BoxDecoration(color: background, borderRadius: BorderRadius.circular(6)),
      child: Text(
        label,
        style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: foreground, height: 1.2),
      ),
    );
  }
}

class _HistoryBanner extends StatelessWidget {
  const _HistoryBanner({
    required this.color,
    required this.foreground,
    required this.icon,
    required this.text,
    this.actionLabel,
    this.onAction,
  });

  final Color color;
  final Color foreground;
  final IconData icon;
  final String text;
  final String? actionLabel;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.fromLTRB(12, 8, 8, 8),
      decoration: BoxDecoration(color: color, borderRadius: BorderRadius.circular(12)),
      child: Row(
        children: [
          Icon(icon, size: 18, color: foreground),
          const SizedBox(width: 8),
          Expanded(
            child: Text(text, style: TextStyle(color: foreground, fontSize: 12, height: 1.35)),
          ),
          if (actionLabel != null && onAction != null)
            TextButton(
              onPressed: onAction,
              style: TextButton.styleFrom(foregroundColor: foreground, visualDensity: VisualDensity.compact),
              child: Text(actionLabel!),
            ),
        ],
      ),
    );
  }
}

String _twoDigits(int value) => value.toString().padLeft(2, '0');

String? _formatLastActive(DateTime? time) {
  if (time == null) return null;
  final local = time.toLocal();
  final now = DateTime.now();
  final diff = now.difference(local);
  if (diff.isNegative || diff.inMinutes < 1) return '刚刚';
  if (diff.inMinutes < 60) return '${diff.inMinutes} 分钟前';
  if (diff.inHours < 6) return '${diff.inHours} 小时前';

  final today = DateTime(now.year, now.month, now.day);
  final day = DateTime(local.year, local.month, local.day);
  final dayDelta = today.difference(day).inDays;
  if (dayDelta == 0) return '今天 ${_twoDigits(local.hour)}:${_twoDigits(local.minute)}';
  if (dayDelta == 1) return '昨天 ${_twoDigits(local.hour)}:${_twoDigits(local.minute)}';
  if (local.year == now.year) return '${local.month}月${local.day}日';
  return '${local.year}年${local.month}月${local.day}日';
}
