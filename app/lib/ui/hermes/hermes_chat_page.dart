import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import 'hermes_markdown.dart';

class HermesChatPage extends StatefulWidget {
  const HermesChatPage({super.key, this.onFocus});
  final VoidCallback? onFocus;

  @override
  State<HermesChatPage> createState() => _HermesChatPageState();
}

class _HermesChatPageState extends State<HermesChatPage> {
  late final HermesChatController _controller;
  final _composer = TextEditingController();
  final _scroll = ScrollController();

  @override
  void initState() {
    super.initState();
    _controller = HermesChatController(onFocus: () => widget.onFocus?.call());
    _controller.addListener(_scrollToEnd);
    unawaited(_controller.initialize());
  }

  @override
  void dispose() {
    _controller.removeListener(_scrollToEnd);
    _controller.dispose();
    _composer.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _scrollToEnd() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!_scroll.hasClients) return;
      _scroll.animateTo(
        _scroll.position.maxScrollExtent,
        duration: const Duration(milliseconds: 160),
        curve: Curves.easeOut,
      );
    });
  }

  Future<void> _send() async {
    final text = _composer.text;
    if (text.trim().isEmpty) return;
    _composer.clear();
    await _controller.send(text);
  }

  String _statusText(HermesRuntimeStatus status) {
    final progress = status.installProgress;
    return switch (status.phase) {
      HermesRuntimePhase.notInstalled => '本机运行时未安装',
      HermesRuntimePhase.installing => progress == null ? '正在安装本机运行时' : '正在安装 $progress%',
      HermesRuntimePhase.starting => '正在启动本机 Hermes',
      HermesRuntimePhase.running => status.connection == 'connected' ? '本机 Hermes · 已连接' : '本机 Hermes · 连接中',
      HermesRuntimePhase.stopping => '正在停止',
      HermesRuntimePhase.stopped => '本机 Hermes 已停止',
      HermesRuntimePhase.error => status.error ?? '本机 Hermes 错误',
    };
  }

  Color _statusColor(BuildContext context, HermesRuntimeStatus status) {
    final scheme = Theme.of(context).colorScheme;
    return switch (status.phase) {
      HermesRuntimePhase.running when status.connection == 'connected' => scheme.primary,
      HermesRuntimePhase.installing || HermesRuntimePhase.starting => scheme.tertiary,
      HermesRuntimePhase.error => scheme.error,
      _ => scheme.outline,
    };
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _controller,
      builder: (context, _) {
        final status = _controller.status;
        final scheme = Theme.of(context).colorScheme;
        final busy = _controller.turnRunning || _controller.starting;
        return SafeArea(
          child: Column(
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(20, 14, 12, 8),
                child: Row(
                  children: [
                    CircleAvatar(
                      backgroundColor: scheme.primaryContainer,
                      child: Icon(Icons.auto_awesome, color: scheme.onPrimaryContainer),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          const Text('Hermes', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700)),
                          Text(
                            _statusText(status),
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(fontSize: 12, color: _statusColor(context, status)),
                          ),
                        ],
                      ),
                    ),
                    IconButton(
                      tooltip: '通知与实时活动设置',
                      onPressed: () => const MethodChannel('hermes/app').invokeMethod<void>('notificationSettings'),
                      icon: const Icon(Icons.notifications_outlined),
                    ),
                    if (status.phase == HermesRuntimePhase.installing || status.phase == HermesRuntimePhase.starting)
                      const SizedBox(width: 22, height: 22, child: CircularProgressIndicator(strokeWidth: 2))
                    else
                      IconButton(
                        tooltip: status.phase == HermesRuntimePhase.running ? '停止本机 Hermes' : '启动本机 Hermes',
                        onPressed: _controller.starting
                            ? null
                            : () async {
                                if (status.phase == HermesRuntimePhase.running ||
                                    status.phase == HermesRuntimePhase.starting) {
                                  await _controller.stopRuntime();
                                } else {
                                  await _controller.startRuntime();
                                }
                              },
                        icon: Icon(
                          status.phase == HermesRuntimePhase.running
                              ? Icons.power_settings_new
                              : Icons.play_circle_outline,
                        ),
                      ),
                  ],
                ),
              ),
              if (status.phase == HermesRuntimePhase.installing)
                LinearProgressIndicator(value: (status.installProgress ?? 0) / 100),
              Expanded(
                child: _controller.messages.isEmpty
                    ? _welcome(context)
                    : ListView.builder(
                        controller: _scroll,
                        padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
                        itemCount: _controller.messages.length,
                        itemBuilder: (context, index) => _message(context, _controller.messages[index]),
                      ),
              ),
              if (_controller.error != null)
                Container(
                  width: double.infinity,
                  margin: const EdgeInsets.fromLTRB(16, 0, 16, 8),
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
                  child: Text(_controller.error!, style: TextStyle(color: scheme.onErrorContainer, fontSize: 12)),
                ),
              if (_controller.pendingPrompt != null)
                Flexible(child: SingleChildScrollView(child: _promptCard(context, _controller.pendingPrompt!))),
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 6, 12, 12),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _composer,
                        minLines: 1,
                        maxLines: 5,
                        textInputAction: TextInputAction.send,
                        onSubmitted: (_) => unawaited(_send()),
                        decoration: InputDecoration(
                          hintText: '给 Hermes 发消息…',
                          filled: true,
                          isDense: true,
                          border: OutlineInputBorder(
                            borderRadius: BorderRadius.circular(22),
                            borderSide: BorderSide.none,
                          ),
                          contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 11),
                        ),
                      ),
                    ),
                    const SizedBox(width: 6),
                    IconButton.filled(
                      tooltip: busy && _controller.turnRunning ? '停止任务' : '发送',
                      onPressed: busy && _controller.turnRunning
                          ? () => unawaited(_controller.stopTurn())
                          : () => unawaited(_send()),
                      icon: Icon(busy && _controller.turnRunning ? Icons.stop : Icons.arrow_upward),
                    ),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _welcome(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.auto_awesome, size: 52, color: scheme.primary),
            const SizedBox(height: 14),
            const Text('Hermes Go', style: TextStyle(fontSize: 26, fontWeight: FontWeight.w700)),
            const SizedBox(height: 8),
            Text(
              '本机 Hermes 运行在手机内部，可以读取工作区、执行命令和调用工具。',
              textAlign: TextAlign.center,
              style: TextStyle(color: scheme.onSurfaceVariant, height: 1.5),
            ),
            const SizedBox(height: 22),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              alignment: WrapAlignment.center,
              children: [
                for (final prompt in const ['查看当前工作区', '运行 uname -a', '写一个 hello.py 并运行'])
                  ActionChip(
                    label: Text(prompt),
                    onPressed: () {
                      _composer.text = prompt;
                      unawaited(_send());
                    },
                  ),
              ],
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
            margin: const EdgeInsets.only(top: 10, left: 36),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(color: scheme.primaryContainer, borderRadius: BorderRadius.circular(16)),
            child: SelectableText(message.text),
          ),
        );
      case HermesChatRole.assistant:
        return Padding(
          padding: const EdgeInsets.only(top: 12, right: 20),
          child: message.text.isEmpty
              ? Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
                    const SizedBox(width: 8),
                    Text('思考中…', style: TextStyle(color: scheme.onSurfaceVariant)),
                  ],
                )
              : HermesMarkdown(message.text, style: const TextStyle(fontSize: 15, height: 1.55)),
        );
      case HermesChatRole.tool:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: scheme.surfaceContainerHighest,
            borderRadius: BorderRadius.circular(14),
            border: Border.all(color: scheme.outlineVariant),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(
                    message.running
                        ? Icons.build_circle_outlined
                        : message.failed
                        ? Icons.error_outline
                        : Icons.check_circle_outline,
                    size: 18,
                    color: message.running
                        ? scheme.tertiary
                        : message.failed
                        ? scheme.error
                        : scheme.primary,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      message.toolName ?? 'tool',
                      style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 13),
                    ),
                  ),
                  if (message.running)
                    const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
                ],
              ),
              if (message.detail != null && message.detail!.isNotEmpty) ...[
                const SizedBox(height: 8),
                Text(
                  message.detail!,
                  maxLines: 8,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 12,
                    color: scheme.onSurfaceVariant,
                    fontFamily: 'JetBrainsMono',
                    height: 1.4,
                  ),
                ),
              ],
              if (message.running && message.progress != null) ...[
                const SizedBox(height: 8),
                LinearProgressIndicator(value: message.progress! / 100),
              ],
            ],
          ),
        );
      case HermesChatRole.error:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(12)),
          child: Text(message.text, style: TextStyle(color: scheme.onErrorContainer, fontSize: 13)),
        );
      case HermesChatRole.notice:
        return Padding(
          padding: const EdgeInsets.only(top: 10),
          child: Center(
            child: Text(message.text, style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
          ),
        );
    }
  }

  Widget _promptCard(BuildContext context, HermesPendingPrompt prompt) {
    final scheme = Theme.of(context).colorScheme;
    final approval = prompt.kind == HermesPromptKind.approval;
    return Container(
      margin: const EdgeInsets.fromLTRB(16, 0, 16, 8),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(approval ? Icons.shield_outlined : Icons.help_outline, size: 20),
              const SizedBox(width: 8),
              Text(approval ? '需要授权' : '需要补充信息', style: const TextStyle(fontWeight: FontWeight.w700)),
            ],
          ),
          if (prompt.command != null) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(color: scheme.surface, borderRadius: BorderRadius.circular(10)),
              child: SelectableText(prompt.command!, style: const TextStyle(fontFamily: 'JetBrainsMono', fontSize: 12)),
            ),
          ],
          if (prompt.description != null || (prompt.question != null && prompt.questions.isEmpty)) ...[
            const SizedBox(height: 8),
            Text(prompt.description ?? prompt.question ?? ''),
          ],
          const SizedBox(height: 10),
          if (approval)
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final choice in prompt.choices)
                  FilledButton.tonal(
                    onPressed: () => unawaited(_controller.respondPrompt(choice)),
                    child: Text(_choiceLabel(choice)),
                  ),
              ],
            )
          else
            _Questions(key: ObjectKey(prompt), prompt: prompt, controller: _controller),
        ],
      ),
    );
  }

  String _choiceLabel(String choice) => switch (choice) {
    'once' => '允许一次',
    'session' => '本次会话',
    'always' => '始终允许',
    'deny' => '拒绝',
    _ => choice,
  };
}

class _Questions extends StatefulWidget {
  const _Questions({super.key, required this.prompt, required this.controller});
  final HermesPendingPrompt prompt;
  final HermesChatController controller;
  @override
  State<_Questions> createState() => _QuestionsState();
}

class _QuestionsState extends State<_Questions> {
  late final questions = widget.prompt.questions.isEmpty
      ? [
          {'qid': 'answer', 'choices': widget.prompt.choices, 'multi_select': widget.prompt.multiSelect},
        ]
      : widget.prompt.questions;
  late final answers = <String, String>{
    for (final e in widget.prompt.answers.entries)
      if (e.key is String && e.value is String) e.key as String: e.value as String,
  };

  Widget _question(Map<Object?, Object?> question) {
    final id = question['qid'] as String;
    final choices = question['choices'];
    final multi = question['multi_select'] == true;
    final selected = <String>{};
    if (multi && answers[id] != null) {
      try {
        final values = jsonDecode(answers[id]!);
        if (values is List) selected.addAll(values.whereType<String>());
      } on FormatException {
        selected.add(answers[id]!);
      }
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (question['question'] is String) Text(question['question'] as String),
        if (choices is List && choices.isNotEmpty)
          Wrap(
            spacing: 8,
            children: [
              for (final choice in choices.whereType<String>())
                FilterChip(
                  label: Text(choice),
                  selected: multi ? selected.contains(choice) : answers[id] == choice,
                  onSelected: (value) => setState(() {
                    if (multi) {
                      value ? selected.add(choice) : selected.remove(choice);
                      answers[id] = selected.isEmpty ? '' : jsonEncode(selected.toList());
                    } else {
                      answers[id] = value ? choice : '';
                    }
                  }),
                ),
            ],
          )
        else
          TextFormField(
            initialValue: answers[id],
            maxLines: 4,
            minLines: 1,
            decoration: const InputDecoration(hintText: '输入回答'),
            onChanged: (value) => setState(() => answers[id] = value.trim()),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final ready = questions.every((q) => answers[q['qid']]?.isNotEmpty == true);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final question in questions) _question(question),
        FilledButton(
          onPressed: !ready
              ? null
              : () => widget.controller.respondPrompt(
                  answers[questions.first['qid']]!,
                  answers: widget.prompt.questions.isEmpty ? null : answers,
                ),
          child: const Text('提交'),
        ),
      ],
    );
  }
}
