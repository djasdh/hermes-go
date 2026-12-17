import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../resources/resource_models.dart';
import '../../resources/resource_repository.dart';
import '../hermes/hermes_markdown.dart';
import '../theme/theme.dart';

/// 资源库页：本地保存的对话记录与上传文件。
///
/// 由聊天页以 push 方式打开，传入已经加载好的 [repository]；页面监听仓库变化
/// 并实时刷新。点击对话进入只读详情；若提供 [onOpenConversation] 且会话未被
/// 远程删除，可在详情页把会话恢复到在线对话中。
class ResourceLibraryPage extends StatefulWidget {
  const ResourceLibraryPage({super.key, required this.repository, this.onOpenConversation});

  final ResourceRepository repository;

  /// 在线恢复会话；成功返回 true，详情页随后 pop 回资源库列表。
  final Future<bool> Function(String sessionId)? onOpenConversation;

  @override
  State<ResourceLibraryPage> createState() => _ResourceLibraryPageState();
}

class _ResourceLibraryPageState extends State<ResourceLibraryPage> {
  final _search = TextEditingController();
  bool _searching = false;
  String _query = '';
  int _tab = 0; // 0 = 对话，1 = 文件

  @override
  void initState() {
    super.initState();
    widget.repository.addListener(_onRepositoryChanged);
  }

  @override
  void didUpdateWidget(covariant ResourceLibraryPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.repository, widget.repository)) {
      oldWidget.repository.removeListener(_onRepositoryChanged);
      widget.repository.addListener(_onRepositoryChanged);
    }
  }

  @override
  void dispose() {
    widget.repository.removeListener(_onRepositoryChanged);
    _search.dispose();
    super.dispose();
  }

  void _onRepositoryChanged() {
    if (mounted) setState(() {});
  }

  void _toggleSearch() {
    setState(() {
      _searching = !_searching;
      if (!_searching) {
        _search.clear();
        _query = '';
      }
    });
  }

  void _clearSearch() {
    _search.clear();
    setState(() => _query = '');
  }

  void _showSnack(String message, {bool error = false}) {
    final messenger = ScaffoldMessenger.maybeOf(context);
    if (messenger == null) return;
    final scheme = Theme.of(context).colorScheme;
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(
      SnackBar(
        content: Text(message, style: TextStyle(color: error ? scheme.onError : null)),
        backgroundColor: error ? scheme.error : null,
      ),
    );
  }

  Future<void> _openConversation(ResourceConversation conversation) {
    return Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        builder: (_) => _ConversationDetailPage(
          repository: widget.repository,
          conversation: conversation,
          onOpenConversation: widget.onOpenConversation,
        ),
      ),
    );
  }

  Future<void> _openImagePreview(ResourceFile file) {
    return Navigator.of(context).push<void>(
      MaterialPageRoute<void>(builder: (_) => _ImagePreviewPage(file: file)),
    );
  }

  Future<void> _confirmDeleteConversation(ResourceConversation conversation) async {
    final scheme = Theme.of(context).colorScheme;
    final rawTitle = conversation.title.trim();
    final title = rawTitle.isEmpty ? '未命名对话' : rawTitle;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: const Icon(Icons.delete_outline_rounded),
        title: const Text('删除对话？'),
        content: Text('将删除「$title」的本地记录，此操作无法撤销。'),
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
    try {
      await widget.repository.deleteConversation(conversation.sessionId);
      if (!mounted) return;
      _showSnack('已删除对话「$title」');
    } catch (_) {
      if (!mounted) return;
      _showSnack('删除对话失败', error: true);
    }
  }

  Future<void> _confirmDeleteFile(ResourceFile file) async {
    final scheme = Theme.of(context).colorScheme;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        icon: const Icon(Icons.delete_outline_rounded),
        title: const Text('删除文件？'),
        content: Text('将从本地资源库移除「${file.name}」，此操作无法撤销。'),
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
    try {
      final removed = await widget.repository.deleteFile(file.id);
      if (!mounted) return;
      _showSnack(removed ? '已删除文件「${file.name}」' : '删除文件失败', error: !removed);
    } catch (_) {
      if (!mounted) return;
      _showSnack('删除文件失败', error: true);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        backgroundColor: Colors.transparent,
        body: AppBackdrop(
          child: SafeArea(
            child: Column(
              children: [
                _buildTopBar(context),
                if (_searching) _buildSearchField(context),
                _buildTabs(context),
                Expanded(child: _buildContent(context)),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildTopBar(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(14, 8, 14, 6),
      child: Row(
        children: [
          _GlassCircleButton(
            icon: Icons.arrow_back_rounded,
            tooltip: '返回',
            onTap: () => Navigator.of(context).maybePop(),
          ),
          const SizedBox(width: 12),
          Expanded(
            child: Text(
              '资源库',
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: AppType.wordmark(
                size: 23,
                color: scheme.onSurface,
              ).copyWith(height: 1.15, letterSpacing: 0.2),
            ),
          ),
          _GlassCircleButton(
            icon: _searching ? Icons.close_rounded : Icons.search_rounded,
            tooltip: _searching ? '关闭搜索' : '搜索',
            onTap: _toggleSearch,
          ),
        ],
      ),
    );
  }

  Widget _buildSearchField(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 2, 16, 8),
      child: TextField(
        key: const ValueKey('resource-search-field'),
        controller: _search,
        autofocus: true,
        textInputAction: TextInputAction.search,
        onChanged: (value) => setState(() => _query = value),
        decoration: InputDecoration(
          hintText: '搜索对话、文件…',
          isDense: true,
          prefixIcon: const Icon(Icons.search_rounded, size: 20),
          suffixIcon: _query.isEmpty
              ? null
              : IconButton(
                  tooltip: '清除搜索',
                  onPressed: _clearSearch,
                  icon: const Icon(Icons.close_rounded, size: 18),
                  visualDensity: VisualDensity.compact,
                ),
        ),
      ),
    );
  }

  Widget _buildTabs(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 2, 16, 10),
      child: Container(
        height: 44,
        padding: const EdgeInsets.all(3),
        decoration: BoxDecoration(
          color: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
          borderRadius: BorderRadius.circular(999),
          border: Border.all(color: scheme.outlineVariant, width: 0.5),
        ),
        child: Row(
          children: [
            Expanded(
              child: _SegmentTab(
                label: '对话',
                icon: Icons.forum_outlined,
                selected: _tab == 0,
                onTap: () => setState(() => _tab = 0),
              ),
            ),
            const SizedBox(width: 4),
            Expanded(
              child: _SegmentTab(
                label: '文件',
                icon: Icons.folder_outlined,
                selected: _tab == 1,
                onTap: () => setState(() => _tab = 1),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildContent(BuildContext context) {
    final trimmed = _query.trim();
    final searching = trimmed.isNotEmpty;
    if (_tab == 0) {
      final rows = searching ? widget.repository.searchConversations(trimmed) : widget.repository.conversations;
      if (rows.isEmpty) {
        return _EmptyState(
          icon: searching ? Icons.search_off_rounded : Icons.forum_outlined,
          title: searching ? '没有找到匹配内容' : '还没有对话记录',
          message: searching ? '试试其他关键词' : '和 Hermes 的对话会自动保存在本地资源库',
        );
      }
      return _buildConversationList(context, rows);
    }
    final files = searching ? widget.repository.searchFiles(trimmed) : widget.repository.files;
    if (files.isEmpty) {
      return _EmptyState(
        icon: searching ? Icons.search_off_rounded : Icons.folder_open_rounded,
        title: searching ? '没有找到匹配内容' : '还没有上传文件',
        message: searching ? '试试其他关键词' : '在对话中上传的图片和文件会保存在这里',
      );
    }
    return ListView.builder(
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      itemCount: files.length,
      itemBuilder: (context, index) {
        final file = files[index];
        return Padding(
          padding: const EdgeInsets.only(bottom: 10),
          child: _FileCard(
            key: ValueKey<String>('resource-file-${file.id}'),
            file: file,
            onPreview: file.isImage ? () => unawaited(_openImagePreview(file)) : null,
            onDelete: () => unawaited(_confirmDeleteFile(file)),
          ),
        );
      },
    );
  }

  Widget _buildConversationList(BuildContext context, List<ResourceConversation> rows) {
    final now = DateTime.now();
    final today = DateTime(now.year, now.month, now.day);
    final groups = <String, List<ResourceConversation>>{};
    for (final conversation in rows) {
      final label = _conversationDayGroup(conversation.updatedAt, today);
      groups.putIfAbsent(label, () => []).add(conversation);
    }
    final entries = <({String? header, ResourceConversation? conversation})>[];
    for (final label in const ['今天', '昨天', '更早']) {
      final items = groups[label];
      if (items == null || items.isEmpty) continue;
      entries.add((header: label, conversation: null));
      for (final conversation in items) {
        entries.add((header: null, conversation: conversation));
      }
    }
    return ListView.builder(
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      itemCount: entries.length,
      itemBuilder: (context, index) {
        final entry = entries[index];
        final header = entry.header;
        if (header != null) {
          return _GroupHeader(label: header, first: index == 0);
        }
        final conversation = entry.conversation!;
        return Padding(
          padding: const EdgeInsets.only(bottom: 10),
          child: _ConversationCard(
            key: ValueKey<String>('resource-conversation-${conversation.sessionId}'),
            conversation: conversation,
            onTap: () => unawaited(_openConversation(conversation)),
            onDelete: () => unawaited(_confirmDeleteConversation(conversation)),
          ),
        );
      },
    );
  }
}

// ── 通用小组件 ────────────────────────────────────────────────────────

class _GlassCircleButton extends StatelessWidget {
  const _GlassCircleButton({required this.icon, required this.tooltip, required this.onTap});

  final IconData icon;
  final String tooltip;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: Semantics(
        button: true,
        label: tooltip,
        child: GlassSurface(
          tier: GlassTier.pill,
          circle: true,
          onTap: onTap,
          child: SizedBox(
            width: 44,
            height: 44,
            child: Icon(icon, size: 21, color: scheme.onSurfaceVariant),
          ),
        ),
      ),
    );
  }
}

class _SegmentTab extends StatelessWidget {
  const _SegmentTab({required this.label, required this.icon, required this.selected, required this.onTap});

  final String label;
  final IconData icon;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final foreground = selected ? scheme.onPrimaryContainer : scheme.onSurfaceVariant;
    return Semantics(
      button: true,
      selected: selected,
      label: label,
      excludeSemantics: true,
      child: Material(
        type: MaterialType.transparency,
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(999),
          child: AnimatedContainer(
            duration: const Duration(milliseconds: 160),
            curve: Curves.easeOutCubic,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: selected ? scheme.primaryContainer : Colors.transparent,
              borderRadius: BorderRadius.circular(999),
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Icon(icon, size: 16, color: foreground),
                const SizedBox(width: 6),
                Flexible(
                  child: Text(
                    label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
                      color: foreground,
                    ),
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

class _GroupHeader extends StatelessWidget {
  const _GroupHeader({required this.label, required this.first});

  final String label;
  final bool first;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: EdgeInsets.fromLTRB(4, first ? 2 : 10, 4, 6),
      child: Text(
        label,
        style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
      ),
    );
  }
}

class _StatusBadge extends StatelessWidget {
  const _StatusBadge({required this.label, required this.background, required this.foreground});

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
        maxLines: 1,
        style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: foreground, height: 1.2),
      ),
    );
  }
}

class _EmptyState extends StatelessWidget {
  const _EmptyState({required this.icon, required this.title, required this.message});

  final IconData icon;
  final String title;
  final String message;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 32, vertical: 24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 64,
              height: 64,
              decoration: BoxDecoration(
                color: scheme.surfaceContainerHighest.withValues(alpha: 0.6),
                shape: BoxShape.circle,
              ),
              child: Icon(icon, size: 30, color: scheme.onSurfaceVariant),
            ),
            const SizedBox(height: 14),
            Text(
              title,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w600, color: scheme.onSurface),
            ),
            const SizedBox(height: 5),
            Text(
              message,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant, height: 1.4),
            ),
          ],
        ),
      ),
    );
  }
}

// ── 对话列表卡片 ──────────────────────────────────────────────────────

class _ConversationCard extends StatelessWidget {
  const _ConversationCard({super.key, required this.conversation, required this.onTap, required this.onDelete});

  final ResourceConversation conversation;
  final VoidCallback onTap;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final rawTitle = conversation.title.trim();
    final title = rawTitle.isEmpty ? '未命名对话' : rawTitle;
    final preview = conversation.preview;
    final meta = '${_formatLibraryTime(conversation.updatedAt)} · ${conversation.messageCount} 条消息';
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(18),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(12, 10, 2, 10),
        child: Row(
          children: [
            Container(
              width: 38,
              height: 38,
              decoration: BoxDecoration(
                color: conversation.pinned
                    ? scheme.primaryContainer
                    : scheme.surfaceContainerHighest.withValues(alpha: 0.75),
                shape: BoxShape.circle,
              ),
              child: Icon(
                Icons.chat_bubble_outline_rounded,
                size: 19,
                color: conversation.pinned ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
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
                          title,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: scheme.onSurface),
                        ),
                      ),
                      if (conversation.pinned) ...[
                        const SizedBox(width: 4),
                        Tooltip(
                          message: '已置顶',
                          child: Icon(Icons.push_pin_outlined, size: 14, color: scheme.onSurfaceVariant),
                        ),
                      ],
                      if (conversation.remoteDeleted) ...[
                        const SizedBox(width: 4),
                        _StatusBadge(
                          label: '远程已删除',
                          background: colors.dangerContainer,
                          foreground: colors.onDangerContainer,
                        ),
                      ],
                    ],
                  ),
                  if (preview.isNotEmpty) ...[
                    const SizedBox(height: 3),
                    Text(
                      preview,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant, height: 1.35),
                    ),
                  ],
                  const SizedBox(height: 3),
                  Text(
                    meta,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11.5, color: colors.textTertiary),
                  ),
                ],
              ),
            ),
            IconButton(
              tooltip: '删除对话',
              onPressed: onDelete,
              icon: const Icon(Icons.delete_outline_rounded),
              iconSize: 20,
              color: scheme.onSurfaceVariant,
            ),
          ],
        ),
      ),
    );
  }
}

// ── 文件列表卡片 ──────────────────────────────────────────────────────

class _FileCard extends StatelessWidget {
  const _FileCard({super.key, required this.file, this.onPreview, required this.onDelete});

  final ResourceFile file;
  final VoidCallback? onPreview;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final status = _fileStatus(file.status, scheme, colors);
    final sessionId = file.sessionId?.trim() ?? '';
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(18),
      onTap: onPreview,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(12, 10, 2, 10),
        child: Row(
          children: [
            _FileThumb(file: file),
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
                          file.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: scheme.onSurface),
                        ),
                      ),
                      const SizedBox(width: 6),
                      _StatusBadge(label: status.label, background: status.background, foreground: status.foreground),
                    ],
                  ),
                  const SizedBox(height: 3),
                  Text(
                    '${_formatFileSize(file.size)} · ${_formatLibraryTime(file.createdAt)}',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11.5, color: colors.textTertiary),
                  ),
                  if (sessionId.isNotEmpty) ...[
                    const SizedBox(height: 2),
                    Text(
                      '会话 $sessionId',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                    ),
                  ],
                ],
              ),
            ),
            IconButton(
              tooltip: '删除文件',
              onPressed: onDelete,
              icon: const Icon(Icons.delete_outline_rounded),
              iconSize: 20,
              color: scheme.onSurfaceVariant,
            ),
          ],
        ),
      ),
    );
  }
}

class _FileThumb extends StatelessWidget {
  const _FileThumb({required this.file});

  final ResourceFile file;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final icon = _fileIcon(file);
    return Container(
      width: 44,
      height: 44,
      clipBehavior: Clip.antiAlias,
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.75),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: scheme.outlineVariant, width: 0.5),
      ),
      child: file.isImage
          ? Image.file(
              File(file.localPath),
              fit: BoxFit.cover,
              errorBuilder: (context, error, stackTrace) => Center(
                child: Icon(Icons.image_outlined, size: 22, color: scheme.onSurfaceVariant),
              ),
            )
          : Center(child: Icon(icon, size: 22, color: scheme.onSurfaceVariant)),
    );
  }
}

class _FileStatusView {
  const _FileStatusView(this.label, this.background, this.foreground);

  final String label;
  final Color background;
  final Color foreground;
}

_FileStatusView _fileStatus(String status, ColorScheme scheme, AppColors colors) {
  switch (status) {
    case 'sent':
      return _FileStatusView('已发送', colors.successContainer, colors.onSuccessContainer);
    case 'failed':
      return _FileStatusView('发送失败', colors.dangerContainer, colors.onDangerContainer);
    default:
      return _FileStatusView('本地', scheme.secondaryContainer, scheme.onSecondaryContainer);
  }
}

IconData _fileIcon(ResourceFile file) {
  final mime = file.mime.toLowerCase();
  if (mime.startsWith('text/') ||
      mime.contains('json') ||
      mime.contains('pdf') ||
      mime.contains('markdown') ||
      mime.contains('word') ||
      mime.contains('document')) {
    return Icons.description_outlined;
  }
  return Icons.insert_drive_file_outlined;
}

// ── 对话详情页 ────────────────────────────────────────────────────────

class _ConversationDetailPage extends StatefulWidget {
  const _ConversationDetailPage({required this.repository, required this.conversation, this.onOpenConversation});

  final ResourceRepository repository;
  final ResourceConversation conversation;
  final Future<bool> Function(String sessionId)? onOpenConversation;

  @override
  State<_ConversationDetailPage> createState() => _ConversationDetailPageState();
}

class _ConversationDetailPageState extends State<_ConversationDetailPage> {
  bool _opening = false;

  @override
  void initState() {
    super.initState();
    widget.repository.addListener(_onRepositoryChanged);
  }

  @override
  void didUpdateWidget(covariant _ConversationDetailPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.repository, widget.repository)) {
      oldWidget.repository.removeListener(_onRepositoryChanged);
      widget.repository.addListener(_onRepositoryChanged);
    }
  }

  @override
  void dispose() {
    widget.repository.removeListener(_onRepositoryChanged);
    super.dispose();
  }

  void _onRepositoryChanged() {
    if (mounted) setState(() {});
  }

  ResourceConversation get _conversation {
    for (final item in widget.repository.conversations) {
      if (item.sessionId == widget.conversation.sessionId) return item;
    }
    return widget.conversation;
  }

  void _showSnack(String message, {bool error = false}) {
    final messenger = ScaffoldMessenger.maybeOf(context);
    if (messenger == null) return;
    final scheme = Theme.of(context).colorScheme;
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(
      SnackBar(
        content: Text(message, style: TextStyle(color: error ? scheme.onError : null)),
        backgroundColor: error ? scheme.error : null,
      ),
    );
  }

  Future<void> _openInChat() async {
    final callback = widget.onOpenConversation;
    if (callback == null || _opening) return;
    setState(() => _opening = true);
    try {
      final ok = await callback(widget.conversation.sessionId);
      if (!mounted) return;
      if (ok) {
        Navigator.of(context).pop();
        return;
      }
      _showSnack('无法在对话中打开，会话可能已被远程删除');
    } catch (_) {
      if (!mounted) return;
      _showSnack('无法在对话中打开，请稍后重试', error: true);
    }
    if (mounted) setState(() => _opening = false);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final conversation = _conversation;
    final messages = _orderedMessages(conversation.messages);
    final canOpen = widget.onOpenConversation != null && !conversation.remoteDeleted;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        backgroundColor: Colors.transparent,
        body: AppBackdrop(
          child: SafeArea(
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(14, 8, 14, 6),
                  child: Row(
                    children: [
                      _GlassCircleButton(
                        icon: Icons.arrow_back_rounded,
                        tooltip: '返回',
                        onTap: () => Navigator.of(context).maybePop(),
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Text(
                          '对话详情',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppType.wordmark(
                            size: 21,
                            color: scheme.onSurface,
                          ).copyWith(height: 1.15, letterSpacing: 0.2),
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: ListView(
                    padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                    keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
                    children: [
                      _ConversationHeaderCard(
                        conversation: conversation,
                        canOpen: canOpen,
                        opening: _opening,
                        onOpen: () => unawaited(_openInChat()),
                      ),
                      if (messages.isEmpty)
                        Padding(
                          padding: const EdgeInsets.fromLTRB(16, 48, 16, 16),
                          child: Column(
                            children: [
                              Icon(Icons.chat_bubble_outline_rounded, size: 34, color: scheme.onSurfaceVariant),
                              const SizedBox(height: 10),
                              Text(
                                '这条对话还没有消息',
                                style: TextStyle(fontSize: 13.5, color: scheme.onSurfaceVariant),
                              ),
                            ],
                          ),
                        )
                      else
                        for (final message in messages)
                          _MessageEntry(key: ValueKey<String>('resource-message-${message.id}'), message: message),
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

class _ConversationHeaderCard extends StatelessWidget {
  const _ConversationHeaderCard({
    required this.conversation,
    required this.canOpen,
    required this.opening,
    required this.onOpen,
  });

  final ResourceConversation conversation;
  final bool canOpen;
  final bool opening;
  final VoidCallback onOpen;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    final rawTitle = conversation.title.trim();
    final title = rawTitle.isEmpty ? '未命名对话' : rawTitle;
    final model = conversation.model?.trim() ?? '';
    final metaParts = <String>[
      _formatLibraryTime(conversation.updatedAt),
      '${conversation.messageCount} 条消息',
      if (model.isNotEmpty) model,
    ];
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(20),
      padding: const EdgeInsets.fromLTRB(16, 14, 16, 14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                child: Text(
                  title,
                  style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, height: 1.3, color: scheme.onSurface),
                ),
              ),
              if (conversation.pinned)
                Padding(
                  padding: const EdgeInsets.only(left: 6, top: 3),
                  child: Tooltip(
                    message: '已置顶',
                    child: Icon(Icons.push_pin_outlined, size: 16, color: scheme.onSurfaceVariant),
                  ),
                ),
              if (conversation.remoteDeleted)
                Padding(
                  padding: const EdgeInsets.only(left: 6, top: 1),
                  child: _StatusBadge(
                    label: '远程已删除',
                    background: colors.dangerContainer,
                    foreground: colors.onDangerContainer,
                  ),
                ),
            ],
          ),
          const SizedBox(height: 6),
          Text(metaParts.join(' · '), style: TextStyle(fontSize: 12, color: colors.textTertiary, height: 1.35)),
          if (conversation.remoteDeleted) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
              decoration: BoxDecoration(color: colors.dangerContainer, borderRadius: BorderRadius.circular(10)),
              child: Row(
                children: [
                  Icon(Icons.cloud_off_rounded, size: 16, color: colors.onDangerContainer),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      '远程已删除，仅本地可查看',
                      style: TextStyle(fontSize: 12, color: colors.onDangerContainer, height: 1.35),
                    ),
                  ),
                ],
              ),
            ),
          ],
          if (canOpen) ...[
            const SizedBox(height: 12),
            SizedBox(
              width: double.infinity,
              child: FilledButton.icon(
                onPressed: opening ? null : onOpen,
                icon: opening
                    ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.open_in_new_rounded, size: 18),
                label: const Text('在对话中打开'),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

class _MessageEntry extends StatelessWidget {
  const _MessageEntry({super.key, required this.message});

  final ResourceMessage message;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final surfaces = AppSurfaces.of(context);
    final colors = AppColors.of(context);
    final role = message.role.trim().toLowerCase();
    final text = message.text;
    final label = (message.label ?? '').trim();
    final time = _formatLibraryTime(message.createdAt);

    switch (role) {
      case 'user':
        return Padding(
          padding: const EdgeInsets.only(top: 12, left: 40),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 9),
                decoration: BoxDecoration(color: surfaces.userBubble, borderRadius: BorderRadius.circular(20)),
                child: Text(
                  text,
                  style: TextStyle(fontSize: 15.5, height: 1.45, color: surfaces.onUserBubble),
                ),
              ),
              Padding(
                padding: const EdgeInsets.only(top: 5, right: 4),
                child: Text(time, style: TextStyle(fontSize: 11.5, color: colors.textTertiary)),
              ),
            ],
          ),
        );
      case 'tool':
        return _MessageNoteCard(
          icon: Icons.build_circle_outlined,
          label: label.isEmpty ? '工具' : label,
          time: time,
          text: text,
          background: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
          foreground: scheme.onSurface,
          border: scheme.outlineVariant,
        );
      case 'command':
        return _MessageNoteCard(
          icon: Icons.terminal_rounded,
          label: label.isEmpty ? '命令' : label,
          time: time,
          text: text,
          background: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
          foreground: scheme.onSurface,
          border: scheme.outlineVariant,
          mono: true,
        );
      case 'error':
        return _MessageNoteCard(
          icon: Icons.error_outline_rounded,
          label: label.isEmpty ? '错误' : label,
          time: time,
          text: text,
          background: colors.dangerContainer,
          foreground: colors.onDangerContainer,
          border: colors.danger.withValues(alpha: 0.35),
        );
      case 'notice':
        return _MessageNoteCard(
          icon: Icons.info_outline_rounded,
          label: label.isEmpty ? '提示' : label,
          time: time,
          text: text,
          background: scheme.secondaryContainer,
          foreground: scheme.onSecondaryContainer,
          border: scheme.outlineVariant,
        );
      default:
        return Padding(
          padding: const EdgeInsets.only(top: 14, right: 8, left: 2),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (label.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Text(
                    label,
                    style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: scheme.onSurfaceVariant),
                  ),
                ),
              if (text.trim().isNotEmpty)
                HermesMarkdown(text, style: TextStyle(fontSize: 15.5, height: 1.6, color: scheme.onSurface))
              else
                Text('（空消息）', style: TextStyle(fontSize: 13, color: colors.textTertiary)),
              Padding(
                padding: const EdgeInsets.only(top: 4, left: 2),
                child: Text(time, style: TextStyle(fontSize: 11.5, color: colors.textTertiary)),
              ),
            ],
          ),
        );
    }
  }
}

class _MessageNoteCard extends StatelessWidget {
  const _MessageNoteCard({
    required this.icon,
    required this.label,
    required this.time,
    required this.text,
    required this.background,
    required this.foreground,
    required this.border,
    this.mono = false,
  });

  final IconData icon;
  final String label;
  final String time;
  final String text;
  final Color background;
  final Color foreground;
  final Color border;
  final bool mono;

  @override
  Widget build(BuildContext context) {
    final bodyStyle = mono
        ? AppType.mono(size: 12.5, color: foreground).copyWith(height: 1.5)
        : TextStyle(fontSize: 13, height: 1.45, color: foreground);
    return Padding(
      padding: const EdgeInsets.only(top: 10),
      child: Container(
        width: double.infinity,
        padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
        decoration: BoxDecoration(
          color: background,
          borderRadius: BorderRadius.circular(14),
          border: Border.all(color: border, width: 0.5),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(icon, size: 16, color: foreground),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: foreground),
                  ),
                ),
                const SizedBox(width: 8),
                Text(time, style: TextStyle(fontSize: 11, color: foreground.withValues(alpha: 0.72))),
              ],
            ),
            if (text.trim().isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(text, style: bodyStyle),
            ],
          ],
        ),
      ),
    );
  }
}

// ── 图片预览页 ────────────────────────────────────────────────────────

class _ImagePreviewPage extends StatelessWidget {
  const _ImagePreviewPage({required this.file});

  final ResourceFile file;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final colors = AppColors.of(context);
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        backgroundColor: Colors.transparent,
        body: AppBackdrop(
          child: SafeArea(
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(14, 8, 14, 6),
                  child: Row(
                    children: [
                      _GlassCircleButton(
                        icon: Icons.arrow_back_rounded,
                        tooltip: '返回',
                        onTap: () => Navigator.of(context).maybePop(),
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Text(
                          file.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 16.5, fontWeight: FontWeight.w600, color: scheme.onSurface),
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(12, 4, 12, 12),
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(18),
                      child: InteractiveViewer(
                        minScale: 0.8,
                        maxScale: 5,
                        child: SizedBox.expand(
                          child: Image.file(
                            File(file.localPath),
                            fit: BoxFit.contain,
                            errorBuilder: (context, error, stackTrace) => ColoredBox(
                              color: scheme.surfaceContainerHighest.withValues(alpha: 0.5),
                              child: Center(
                                child: Column(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Icon(Icons.broken_image_outlined, size: 40, color: scheme.onSurfaceVariant),
                                    const SizedBox(height: 8),
                                    Text(
                                      '无法加载图片',
                                      style: TextStyle(fontSize: 13, color: scheme.onSurfaceVariant),
                                    ),
                                  ],
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 0, 16, 10),
                  child: Text(
                    '${_formatFileSize(file.size)} · ${_formatLibraryTime(file.createdAt)}',
                    style: TextStyle(fontSize: 12, color: colors.textTertiary),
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

// ── 纯函数辅助 ────────────────────────────────────────────────────────

String _twoDigits(int value) => value.toString().padLeft(2, '0');

String _formatLibraryTime(DateTime time) {
  final local = time.toLocal();
  final now = DateTime.now();
  final today = DateTime(now.year, now.month, now.day);
  final day = DateTime(local.year, local.month, local.day);
  final delta = today.difference(day).inDays;
  final hm = '${_twoDigits(local.hour)}:${_twoDigits(local.minute)}';
  if (delta == 0) return '今天 $hm';
  if (delta == 1) return '昨天 $hm';
  return '${_twoDigits(local.month)}-${_twoDigits(local.day)} $hm';
}

String _conversationDayGroup(DateTime time, DateTime today) {
  final local = time.toLocal();
  final day = DateTime(local.year, local.month, local.day);
  final delta = today.difference(day).inDays;
  if (delta <= 0) return '今天';
  if (delta == 1) return '昨天';
  return '更早';
}

String _trimTrailingZero(double value) {
  final fixed = value >= 100 ? value.toStringAsFixed(0) : value.toStringAsFixed(1);
  return fixed.endsWith('.0') ? fixed.substring(0, fixed.length - 2) : fixed;
}

String _formatFileSize(int bytes) {
  if (bytes < 1024) return '$bytes B';
  final kb = bytes / 1024;
  if (kb < 1024) return '${_trimTrailingZero(kb)} KB';
  return '${_trimTrailingZero(kb / 1024)} MB';
}

List<ResourceMessage> _orderedMessages(List<ResourceMessage> messages) {
  var ordered = true;
  for (var i = 1; i < messages.length; i++) {
    if (messages[i].createdAt.isBefore(messages[i - 1].createdAt)) {
      ordered = false;
      break;
    }
  }
  if (ordered) return messages;
  return [...messages]..sort((a, b) => a.createdAt.compareTo(b.createdAt));
}
