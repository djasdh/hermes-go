import 'dart:async';

import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../common/selective_builder.dart';
import '../hermes/hermes_chat_page.dart' show HermesPromptCard;
import '../hermes/hermes_markdown.dart';
import 'live_binding.dart';
import 'live_controls.dart';

/// 系统助理复用首页的聊天控制器和 Live 绑定。
class HermesAssistantPage extends StatefulWidget {
  const HermesAssistantPage({super.key, required this.live, required this.onExit});

  final LiveBinding live;
  final VoidCallback onExit;

  @override
  State<HermesAssistantPage> createState() => _HermesAssistantPageState();
}

class _HermesAssistantPageState extends State<HermesAssistantPage> {
  final _composer = TextEditingController();
  final _scroll = ScrollController();
  bool _autoScrollScheduled = false;
  HermesChatController get _controller => widget.live.chat;

  @override
  void initState() {
    super.initState();
    widget.live.attach();
    _controller.addListener(_onControllerChanged);
  }

  @override
  void dispose() {
    _controller.removeListener(_onControllerChanged);
    widget.live.detach();
    _composer.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _onControllerChanged() {
    if (_autoScrollScheduled) return;
    if (_scroll.hasClients) {
      final position = _scroll.position;
      if (position.hasContentDimensions && (position.maxScrollExtent - position.pixels) > 120) return;
    }
    _autoScrollScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _autoScrollScheduled = false;
      if (!mounted || !_scroll.hasClients) return;
      final position = _scroll.position;
      if (!position.hasContentDimensions || position.isScrollingNotifier.value) return;
      final target = position.maxScrollExtent;
      if ((target - position.pixels).abs() >= 0.5) position.jumpTo(target);
    });
  }

  String _messagesSignature() {
    final b = StringBuffer();
    for (final m in _controller.messages) {
      b
        ..write(m.id)
        ..write(':')
        ..write(m.role.index)
        ..write(':')
        ..write(m.text.hashCode)
        ..write(':')
        ..write(m.running ? 1 : 0)
        ..write(m.failed ? 1 : 0)
        ..write(m.interrupted ? 1 : 0)
        ..write('|');
    }
    return b.toString();
  }

  Future<void> _send() async {
    final controller = _controller;
    if (controller.turnRunning ||
        controller.commandRunning ||
        controller.sessionBusy ||
        controller.starting ||
        controller.submittingPrompt) {
      return;
    }
    final text = _composer.text.trim();
    if (text.isEmpty) return;
    _composer.clear();
    if (mounted) setState(() {});
    await controller.send(text);
  }

  Future<void> _stop() async {
    if (!_controller.turnRunning || _controller.starting) return;
    await _controller.stopTurn();
  }

  String get _sessionSubtitle {
    final title = _controller.sessionTitle?.trim();
    if (title != null && title.isNotEmpty) return title;
    if (_controller.sessionId != null) return '当前会话';
    return '沿用当前会话 · 无会话时自动建立';
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      backgroundColor: Colors.transparent,
      body: DecoratedBox(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: [scheme.surface, scheme.surfaceContainerLow],
          ),
        ),
        child: SafeArea(
          child: SelectiveListenableBuilder(
            listenable: _controller,
            selector: () => (
              _messagesSignature(),
              _controller.pendingPrompts,
              _controller.error,
              _controller.turnRunning,
              _controller.commandRunning,
              _controller.sessionBusy,
              _controller.starting,
              _controller.submittingPrompt,
              _controller.sessionTitle,
              _controller.sessionId,
            ),
            builder: (context) {
              final prompts = _controller.pendingPrompts;
              return Column(
                children: [
                  _header(context),
                  LiveControls(live: widget.live),
                  if (_controller.error != null) _errorBanner(context, _controller.error!),
                  Expanded(
                    child: _controller.messages.isEmpty
                        ? _welcome(context)
                        : ListView.builder(
                            controller: _scroll,
                            padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                            itemCount: _controller.messages.length,
                            itemBuilder: (context, index) => _message(context, _controller.messages[index]),
                          ),
                  ),
                  if (prompts.isNotEmpty)
                    ConstrainedBox(
                      constraints: const BoxConstraints(maxHeight: 320),
                      child: SingleChildScrollView(
                        padding: const EdgeInsets.fromLTRB(16, 0, 16, 4),
                        child: Column(
                          children: [
                            for (final prompt in prompts)
                              HermesPromptCard(
                                key: ValueKey('assistant-prompt-${prompt.key}'),
                                controller: _controller,
                                prompt: prompt,
                              ),
                          ],
                        ),
                      ),
                    ),
                  _composerBar(context),
                ],
              );
            },
          ),
        ),
      ),
    );
  }

  Widget _header(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(6, 6, 12, 4),
      child: Row(
        children: [
          IconButton(
            key: const ValueKey('assistant-exit'),
            tooltip: '退出助理',
            onPressed: widget.onExit,
            icon: const Icon(Icons.close_rounded),
          ),
          const SizedBox(width: 2),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text('助理', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700)),
                Text(
                  _sessionSubtitle,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                ),
              ],
            ),
          ),
          Icon(Icons.auto_awesome, size: 18, color: scheme.primary),
        ],
      ),
    );
  }

  Widget _errorBanner(BuildContext context, String message) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.fromLTRB(16, 0, 16, 8),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
      child: Text(message, style: TextStyle(color: scheme.onErrorContainer, fontSize: 12)),
    );
  }

  Widget _welcome(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.auto_awesome, size: 44, color: scheme.primary),
            const SizedBox(height: 12),
            Text(
              '发消息或开始 Live',
              style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: scheme.onSurface),
            ),
            const SizedBox(height: 6),
            Text(
              '沿用主界面的当前会话；需要时自动建立会话。',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant, height: 1.4),
            ),
          ],
        ),
      ),
    );
  }

  Widget _message(BuildContext context, HermesChatMessage message) {
    final scheme = Theme.of(context).colorScheme;
    switch (message.role) {
      case HermesChatRole.user:
        return Align(
          alignment: Alignment.centerRight,
          child: Container(
            margin: const EdgeInsets.only(top: 10, left: 40),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 9),
            decoration: BoxDecoration(color: scheme.primaryContainer, borderRadius: BorderRadius.circular(16)),
            child: message.text.trim().isEmpty
                ? null
                : SelectableText(message.text, style: TextStyle(color: scheme.onPrimaryContainer)),
          ),
        );
      case HermesChatRole.assistant:
        return Padding(
          padding: const EdgeInsets.only(top: 12, right: 20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (message.text.isNotEmpty)
                HermesMarkdown(message.text, style: const TextStyle(fontSize: 14.5, height: 1.5))
              else if (!message.interrupted)
                Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const SizedBox(width: 13, height: 13, child: CircularProgressIndicator(strokeWidth: 2)),
                    const SizedBox(width: 8),
                    Text('思考中…', style: TextStyle(color: scheme.onSurfaceVariant, fontSize: 13)),
                  ],
                ),
              if (message.interrupted)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text('已中断', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
                ),
            ],
          ),
        );
      case HermesChatRole.tool:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(10),
          decoration: BoxDecoration(
            color: scheme.surfaceContainerHigh,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: scheme.outlineVariant),
          ),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Icon(
                message.running
                    ? Icons.build_circle_outlined
                    : message.failed
                    ? Icons.error_outline
                    : Icons.check_circle_outline,
                size: 17,
                color: message.running
                    ? scheme.tertiary
                    : message.failed
                    ? scheme.error
                    : scheme.primary,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      message.toolName ?? 'tool',
                      style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 12.5),
                    ),
                    if (message.detail != null && message.detail!.isNotEmpty) ...[
                      const SizedBox(height: 4),
                      Text(
                        message.detail!,
                        maxLines: 4,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 11.5,
                          color: scheme.onSurfaceVariant,
                          fontFamily: 'JetBrainsMono',
                          height: 1.35,
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              if (message.running)
                const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
            ],
          ),
        );
      case HermesChatRole.command:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(10),
          decoration: BoxDecoration(
            color: scheme.surfaceContainerLow,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: scheme.outlineVariant),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.terminal, size: 16, color: scheme.primary),
                  const SizedBox(width: 6),
                  Text(message.label ?? '命令结果', style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 12.5)),
                ],
              ),
              if (message.text.trim().isNotEmpty) ...[
                const SizedBox(height: 4),
                Text(message.text, style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
              ],
            ],
          ),
        );
      case HermesChatRole.error:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(10),
          decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
          child: Text(message.text, style: TextStyle(color: scheme.onErrorContainer, fontSize: 12.5)),
        );
      case HermesChatRole.notice:
        return Padding(
          padding: const EdgeInsets.only(top: 8),
          child: Center(
            child: Text(
              message.text,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
            ),
          ),
        );
    }
  }

  Widget _composerBar(BuildContext context) {
    final controller = _controller;
    final stopping = controller.turnRunning;
    final canSend =
        !stopping &&
        !controller.commandRunning &&
        !controller.sessionBusy &&
        !controller.starting &&
        !controller.submittingPrompt &&
        _composer.text.trim().isNotEmpty;
    final canStop = stopping && !controller.starting;
    final actionEnabled = stopping ? canStop : canSend;
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 6, 12, 10),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.end,
        children: [
          Expanded(
            child: TextField(
              key: const ValueKey('assistant-composer'),
              controller: _composer,
              minLines: 1,
              maxLines: 4,
              textInputAction: TextInputAction.send,
              onChanged: (_) => setState(() {}),
              onSubmitted: (_) => unawaited(_send()),
              decoration: InputDecoration(
                hintText: '给 Hermes 发消息…',
                hintMaxLines: 1,
                filled: true,
                isDense: true,
                border: OutlineInputBorder(borderRadius: BorderRadius.circular(22), borderSide: BorderSide.none),
                contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 11),
              ),
            ),
          ),
          const SizedBox(width: 6),
          IconButton.filled(
            key: const ValueKey('assistant-send-stop'),
            tooltip: stopping ? '停止' : '发送',
            onPressed: actionEnabled ? () => unawaited(stopping ? _stop() : _send()) : null,
            icon: Icon(stopping ? Icons.stop_rounded : Icons.arrow_upward_rounded),
          ),
        ],
      ),
    );
  }
}
