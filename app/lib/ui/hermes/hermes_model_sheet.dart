import 'dart:async';

import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_control_models.dart';
import '../common/selective_builder.dart';

/// Opens the model picker / API-key setup sheet.
Future<void> showHermesModelSheet(BuildContext context, HermesChatController controller) {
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
          child: HermesModelPanel(controller: controller, standalone: true),
        ),
      );
    },
  );
}

/// Current model, provider credentials (API keys) and model switching.
///
/// Used both inside the standalone bottom sheet and as the "模型" tab of the
/// settings sheet.
class HermesModelPanel extends StatefulWidget {
  const HermesModelPanel({super.key, required this.controller, this.standalone = false});

  final HermesChatController controller;
  final bool standalone;

  @override
  State<HermesModelPanel> createState() => _HermesModelPanelState();
}

class _HermesModelPanelState extends State<HermesModelPanel> {
  final _search = TextEditingController();
  bool _makeDefault = true;
  bool _showAllKeyProviders = false;
  bool _confirmOpen = false;
  String _query = '';

  static const _preferredProviderOrder = [
    'deepseek',
    'openai-api',
    'anthropic',
    'openrouter',
    'gemini',
    'xai',
    'alibaba-cn',
    'alibaba',
    'kimi-coding-cn',
    'kimi-coding',
    'zai',
    'minimax-cn',
    'minimax',
    'stepfun',
    'xiaomi',
    'tencent-tokenhub',
    'tencent-tokenplan',
    'fireworks',
    'nvidia',
    'huggingface',
    'lmstudio',
    'ollama-cloud',
    'opencode-zen',
    'opencode-go',
    'azure-foundry',
    'ai-gateway',
  ];

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_onControllerChanged);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      if (widget.controller.modelsLoaded || widget.controller.modelsLoading) return;
      // Wait for the sheet transition to settle before starting the network
      // load so opening the picker does not drop frames while animating.
      Future<void>.delayed(const Duration(milliseconds: 220), () {
        if (!mounted) return;
        if (widget.controller.modelsLoaded || widget.controller.modelsLoading) return;
        unawaited(widget.controller.loadModels());
      });
    });
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onControllerChanged);
    _search.dispose();
    super.dispose();
  }

  void _onControllerChanged() {
    if (!mounted) return;
    final confirmation = widget.controller.modelConfirmation;
    if (confirmation != null && !_confirmOpen) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _openConfirmation(confirmation);
      });
    }
  }

  Future<void> _openConfirmation(HermesModelConfirmation confirmation) async {
    if (_confirmOpen || !mounted) return;
    _confirmOpen = true;
    final accepted = await showDialog<bool>(
      context: context,
      barrierDismissible: true,
      builder: (dialogContext) => AlertDialog(
        icon: const Icon(Icons.warning_amber_rounded),
        title: const Text('确认切换模型'),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(confirmation.message),
              const SizedBox(height: 12),
              Text(
                '${confirmation.providerSlug} / ${confirmation.model}',
                style: const TextStyle(fontFamily: 'JetBrainsMono', fontSize: 12),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
          FilledButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: const Text('确认切换')),
        ],
      ),
    );
    _confirmOpen = false;
    if (!mounted) return;
    if (accepted == true) {
      final ok = await widget.controller.confirmModelSwitch();
      if (ok && mounted && widget.standalone) {
        final navigator = Navigator.of(context);
        if (navigator.canPop()) navigator.pop();
      }
    } else {
      widget.controller.cancelModelSwitch();
    }
  }

  Future<void> _selectModel(HermesModelProvider provider, String model) async {
    final ok = await widget.controller.selectModel(model, provider.slug, makeDefault: _makeDefault);
    if (!mounted) return;
    if (ok && widget.standalone) {
      final navigator = Navigator.of(context);
      if (navigator.canPop()) navigator.pop();
    }
  }

  bool _isCurrentProvider(HermesModelProvider provider) {
    final currentSlug = widget.controller.currentProvider?.trim() ?? '';
    if (currentSlug.isNotEmpty && currentSlug != 'auto' && currentSlug != 'unknown') {
      return currentSlug == provider.slug;
    }
    final current = widget.controller.currentModel ?? '';
    if (current.isEmpty) return provider.isCurrent;
    final slash = current.indexOf('/');
    if (slash > 0) return current.substring(0, slash) == provider.slug;
    return provider.isCurrent;
  }

  bool _isCurrentModel(HermesModelProvider provider, String model) {
    final current = widget.controller.currentModel ?? '';
    if (current.isEmpty) return false;
    if (current == model) return _isCurrentProvider(provider);
    if (current.startsWith('${provider.slug}/')) {
      return current.substring(provider.slug.length + 1) == model;
    }
    return _isCurrentProvider(provider) && current.endsWith('/$model');
  }

  Future<void> _disconnect(HermesModelProvider provider) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: Text('移除 ${provider.name} 凭据？'),
        content: Text(
          '将从当前连接的 Hermes 移除 ${provider.name} 的 API Key / 登录凭据，'
          '之后需要重新填写或重新登录。',
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
          FilledButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: const Text('移除')),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    final failure = await widget.controller.disconnectProvider(provider.slug);
    if (!mounted || failure == null) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(failure)));
  }

  List<HermesModelProvider> _sortKeyProviders(List<HermesModelProvider> input) {
    final list = [...input];
    int rank(HermesModelProvider p) {
      final index = _preferredProviderOrder.indexOf(p.slug);
      if (index >= 0) return index;
      return _preferredProviderOrder.length;
    }

    list.sort((a, b) {
      final diff = rank(a).compareTo(rank(b));
      if (rank(a) == _preferredProviderOrder.length && rank(b) == _preferredProviderOrder.length) {
        final nameDiff = a.name.toLowerCase().compareTo(b.name.toLowerCase());
        if (nameDiff != 0) return nameDiff;
      }
      return diff != 0 ? diff : a.name.compareTo(b.name);
    });
    return list;
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final scheme = Theme.of(context).colorScheme;
    return SelectiveListenableBuilder(
      listenable: controller,
      selector: () => (
        controller.status.connection,
        controller.modelProviders,
        controller.currentModel,
        controller.currentProvider,
        controller.modelsLoading,
        controller.modelsLoaded,
        controller.modelsError,
        controller.modelsNotice,
        controller.modelBusy,
        controller.currentModelLabel,
        controller.currentProviderLabel,
      ),
      builder: (context) {
        final connected = controller.status.connection == 'connected';
        final providers = controller.modelProviders;
        final configured = providers
            .where((provider) => provider.hasCredentials || provider.isCurrent || _isCurrentProvider(provider))
            .toList();
        final keyProviders = _sortKeyProviders(
          providers
              .where(
                (provider) =>
                    provider.supportsApiKey &&
                    !provider.hasCredentials &&
                    !provider.isCurrent &&
                    !_isCurrentProvider(provider),
              )
              .toList(),
        );
        final query = _query.trim().toLowerCase();
        final filteredKeyProviders = query.isEmpty
            ? keyProviders
            : keyProviders
                  .where(
                    (provider) =>
                        provider.name.toLowerCase().contains(query) ||
                        provider.slug.toLowerCase().contains(query) ||
                        (provider.keyEnv ?? '').toLowerCase().contains(query),
                  )
                  .toList();
        final visibleKeyProviders = query.isNotEmpty || _showAllKeyProviders
            ? filteredKeyProviders
            : filteredKeyProviders.take(8).toList();
        final otherProviders = providers
            .where(
              (provider) =>
                  !provider.hasCredentials &&
                  !provider.isCurrent &&
                  !provider.supportsApiKey &&
                  provider.authType.isNotEmpty &&
                  provider.slug != 'custom',
            )
            .toList();

        return ListView(
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 24),
          children: [
            Row(
              children: [
                const Expanded(
                  child: Text('模型与 API Key', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700)),
                ),
                IconButton(
                  tooltip: '刷新模型列表',
                  onPressed: controller.modelsLoading || controller.modelBusy || !connected
                      ? null
                      : () => unawaited(controller.loadModels(refresh: true)),
                  icon: controller.modelsLoading
                      ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                      : const Icon(Icons.refresh),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Container(
              padding: const EdgeInsets.all(14),
              decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(16)),
              child: Row(
                children: [
                  Icon(Icons.memory, color: scheme.onSecondaryContainer),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          controller.currentModelLabel,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontWeight: FontWeight.w700, color: scheme.onSecondaryContainer),
                        ),
                        const SizedBox(height: 2),
                        Text(
                          controller.currentProviderLabel,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 12, color: scheme.onSecondaryContainer.withValues(alpha: 0.8)),
                        ),
                      ],
                    ),
                  ),
                  if (controller.modelBusy)
                    const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2)),
                ],
              ),
            ),
            if (controller.modelBusy) ...[const SizedBox(height: 8), const LinearProgressIndicator(minHeight: 2)],
            if (controller.modelsError != null) ...[
              const SizedBox(height: 12),
              _Banner(
                color: scheme.errorContainer,
                foreground: scheme.onErrorContainer,
                icon: Icons.error_outline,
                text: controller.modelsError!,
                actionLabel: '重试',
                onAction: () => unawaited(controller.loadModels(refresh: true)),
              ),
            ],
            if (controller.modelsNotice != null) ...[
              const SizedBox(height: 12),
              _Banner(
                color: scheme.tertiaryContainer,
                foreground: scheme.onTertiaryContainer,
                icon: Icons.info_outline,
                text: controller.modelsNotice!,
              ),
            ],
            const SizedBox(height: 6),
            SwitchListTile.adaptive(
              contentPadding: EdgeInsets.zero,
              value: _makeDefault,
              onChanged: controller.modelBusy ? null : (value) => setState(() => _makeDefault = value),
              title: const Text('同时设为默认模型'),
              subtitle: const Text('关闭后只切换当前会话，新会话仍使用默认模型'),
            ),
            if (!connected) ...[
              const SizedBox(height: 8),
              _Banner(
                color: scheme.surfaceContainerHighest,
                foreground: scheme.onSurfaceVariant,
                icon: Icons.link_off,
                text: '请先在「连接」页连接本机或服务器 Hermes，再配置模型和 API Key。',
              ),
            ],
            if (connected) ...[
              const SizedBox(height: 8),
              Text(
                '已配置的服务商',
                style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
              ),
              const SizedBox(height: 4),
              if (configured.isEmpty && !controller.modelsLoading)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text(
                    '还没有已配置的服务商，请在下方填写 API Key。',
                    style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                  ),
                ),
              for (final provider in configured)
                Card(
                  elevation: 0,
                  color: scheme.surfaceContainerLow,
                  margin: const EdgeInsets.only(bottom: 8),
                  child: ExpansionTile(
                    key: PageStorageKey<String>('configured-provider-${provider.slug}'),
                    initiallyExpanded: _isCurrentProvider(provider),
                    shape: const Border(),
                    collapsedShape: const Border(),
                    title: Row(
                      children: [
                        Flexible(
                          child: Text(
                            provider.name,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(fontWeight: FontWeight.w600),
                          ),
                        ),
                        if (_isCurrentProvider(provider)) ...[
                          const SizedBox(width: 8),
                          Container(
                            padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                            decoration: BoxDecoration(
                              color: scheme.primaryContainer,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text('当前', style: TextStyle(fontSize: 11, color: scheme.onPrimaryContainer)),
                          ),
                        ],
                      ],
                    ),
                    subtitle: Text(
                      provider.keyEnv != null
                          ? '凭据：${provider.keyEnv}'
                          : provider.authType.isNotEmpty
                          ? '认证方式：${provider.authType}'
                          : '已配置',
                      style: const TextStyle(fontSize: 12),
                    ),
                    childrenPadding: const EdgeInsets.fromLTRB(16, 0, 16, 10),
                    expandedCrossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      if (provider.models.isEmpty)
                        Padding(
                          padding: const EdgeInsets.only(bottom: 6),
                          child: Text(
                            '没有返回可选模型，请点右上角刷新，或检查该服务商的凭据。',
                            style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                          ),
                        )
                      else
                        _ProviderModelChips(
                          provider: provider,
                          controller: controller,
                          isCurrent: (model) => _isCurrentModel(provider, model),
                          onSelect: (model) => unawaited(_selectModel(provider, model)),
                        ),
                      if (provider.authenticated && !controller.modelBusy) ...[
                        const SizedBox(height: 6),
                        Align(
                          alignment: Alignment.centerRight,
                          child: TextButton.icon(
                            onPressed: () => unawaited(_disconnect(provider)),
                            icon: const Icon(Icons.link_off, size: 16),
                            label: const Text('移除凭据'),
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
              const SizedBox(height: 10),
              Text(
                '添加 API Key 服务商',
                style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: scheme.onSurfaceVariant),
              ),
              const SizedBox(height: 6),
              TextField(
                controller: _search,
                onChanged: (value) => setState(() => _query = value),
                decoration: InputDecoration(
                  hintText: '搜索服务商，例如 OpenAI、DeepSeek、Kimi',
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
              const SizedBox(height: 6),
              if (keyProviders.isEmpty && !controller.modelsLoading)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text('没有可添加的 API Key 服务商。', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                )
              else if (visibleKeyProviders.isEmpty)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text('没有匹配的服务商。', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                )
              else
                for (final provider in visibleKeyProviders)
                  Card(
                    elevation: 0,
                    color: scheme.surfaceContainerLow,
                    margin: const EdgeInsets.only(bottom: 8),
                    child: _ApiKeyProviderTile(
                      key: ValueKey('key-provider-${provider.slug}'),
                      provider: provider,
                      onSave: (slug, key) => controller.saveApiKey(slug, key),
                    ),
                  ),
              if (query.isEmpty && keyProviders.length > 8)
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton(
                    onPressed: () => setState(() => _showAllKeyProviders = !_showAllKeyProviders),
                    child: Text(_showAllKeyProviders ? '收起' : '显示全部 ${keyProviders.length} 个服务商'),
                  ),
                ),
              if (otherProviders.isNotEmpty) ...[
                const SizedBox(height: 8),
                Card(
                  elevation: 0,
                  color: scheme.surfaceContainerLow,
                  margin: EdgeInsets.zero,
                  child: ExpansionTile(
                    key: const PageStorageKey<String>('other-auth-providers'),
                    shape: const Border(),
                    collapsedShape: const Border(),
                    title: Text('其他登录方式（${otherProviders.length}）'),
                    subtitle: const Text('OAuth / 云账号等，需要在 Hermes 端完成登录'),
                    childrenPadding: const EdgeInsets.fromLTRB(16, 0, 16, 10),
                    expandedCrossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      for (final provider in otherProviders)
                        Padding(
                          padding: const EdgeInsets.only(bottom: 8),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(provider.name, style: const TextStyle(fontWeight: FontWeight.w600)),
                              Text(
                                provider.warning ?? '请在 Hermes 服务器或桌面端运行 hermes model 完成登录后刷新。',
                                style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                              ),
                            ],
                          ),
                        ),
                      Text('完成登录后点右上角刷新即可看到可用模型。', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                    ],
                  ),
                ),
              ],
              if (controller.modelsLoading && !controller.modelsLoaded)
                const Padding(
                  padding: EdgeInsets.symmetric(vertical: 20),
                  child: Center(child: CircularProgressIndicator()),
                ),
            ],
          ],
        );
      },
    );
  }
}

class _ProviderModelChips extends StatelessWidget {
  const _ProviderModelChips({
    required this.provider,
    required this.controller,
    required this.isCurrent,
    required this.onSelect,
  });

  final HermesModelProvider provider;
  final HermesChatController controller;
  final bool Function(String model) isCurrent;
  final void Function(String model) onSelect;

  @override
  Widget build(BuildContext context) {
    return Wrap(
      spacing: 8,
      runSpacing: 6,
      children: [
        for (final model in provider.models)
          ChoiceChip(
            label: Text(model, style: const TextStyle(fontSize: 12)),
            selected: isCurrent(model),
            onSelected: controller.modelBusy ? null : (_) => onSelect(model),
          ),
      ],
    );
  }
}

class _ApikeyProviderState extends State<_ApiKeyProviderTile> {
  final _key = TextEditingController();
  bool _obscure = true;
  bool _saving = false;
  String? _error;

  @override
  void dispose() {
    _key.dispose();
    super.dispose();
  }

  Future<void> _save() async {
    final key = _key.text.trim();
    if (key.isEmpty) {
      setState(() => _error = '请输入 API Key');
      return;
    }
    setState(() {
      _saving = true;
      _error = null;
    });
    final failure = await widget.onSave(widget.provider.slug, key);
    if (!mounted) return;
    setState(() {
      _saving = false;
      _error = failure;
      if (failure == null) _key.clear();
    });
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final provider = widget.provider;
    return ExpansionTile(
      shape: const Border(),
      collapsedShape: const Border(),
      title: Text(provider.name, style: const TextStyle(fontWeight: FontWeight.w600)),
      subtitle: Text(
        provider.keyEnv != null ? '需要 ${provider.keyEnv}' : (provider.warning ?? '填写 API Key 后启用'),
        maxLines: 2,
        overflow: TextOverflow.ellipsis,
        style: const TextStyle(fontSize: 12),
      ),
      childrenPadding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
      expandedCrossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        TextField(
          controller: _key,
          enabled: !_saving,
          obscureText: _obscure,
          autocorrect: false,
          enableSuggestions: false,
          decoration: InputDecoration(
            labelText: 'API Key',
            hintText: provider.keyEnv ?? '粘贴 API Key',
            border: const OutlineInputBorder(),
            isDense: true,
            suffixIcon: IconButton(
              tooltip: _obscure ? '显示' : '隐藏',
              onPressed: () => setState(() => _obscure = !_obscure),
              icon: Icon(_obscure ? Icons.visibility_outlined : Icons.visibility_off_outlined),
            ),
          ),
          onSubmitted: (_) => _saving ? null : unawaited(_save()),
        ),
        if (_error != null) ...[
          const SizedBox(height: 8),
          Text(_error!, style: TextStyle(color: scheme.error, fontSize: 12)),
        ],
        const SizedBox(height: 8),
        FilledButton.icon(
          onPressed: _saving ? null : () => unawaited(_save()),
          icon: _saving
              ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
              : const Icon(Icons.vpn_key_outlined, size: 18),
          label: const Text('保存并启用'),
        ),
      ],
    );
  }
}

class _ApiKeyProviderTile extends StatefulWidget {
  const _ApiKeyProviderTile({super.key, required this.provider, required this.onSave});

  final HermesModelProvider provider;
  final Future<String?> Function(String slug, String key) onSave;

  @override
  State<_ApiKeyProviderTile> createState() => _ApikeyProviderState();
}

class _Banner extends StatelessWidget {
  const _Banner({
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
      padding: const EdgeInsets.fromLTRB(12, 10, 8, 10),
      decoration: BoxDecoration(color: color, borderRadius: BorderRadius.circular(12)),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 1),
            child: Icon(icon, size: 18, color: foreground),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(text, style: TextStyle(color: foreground, fontSize: 12, height: 1.4)),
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
