import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../pet/pet_theme.dart';
import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import 'hermes_command_sheet.dart';
import 'hermes_history_sheet.dart';
import 'hermes_markdown.dart';
import 'hermes_model_sheet.dart';
import 'hermes_pending_images.dart';
import 'hermes_queued_prompts.dart';
import 'hermes_settings_sheet.dart';

class HermesChatPage extends StatefulWidget {
  const HermesChatPage({super.key, this.onFocus, this.promptRelay, this.onPetMood});

  final VoidCallback? onFocus;

  /// 宠物首页写入非空字符串时，本页把它当作已输入的消息直接发出（忙时放回输入框）。
  final ValueNotifier<String?>? promptRelay;

  /// 把「思考 / 待机」上报给宠物首页，作为 R-01 的环境态。
  final ValueChanged<PetMood>? onPetMood;

  @override
  State<HermesChatPage> createState() => _HermesChatPageState();
}

class _HermesChatPageState extends State<HermesChatPage> {
  late final HermesChatController _controller;
  static const _imageChannel = MethodChannel('hermes/app');
  final _composer = TextEditingController();
  final _composerFocus = FocusNode();
  final _scroll = ScrollController();

  @override
  void initState() {
    super.initState();
    _controller = HermesChatController(onFocus: () => widget.onFocus?.call());
    _controller.addListener(_onControllerChanged);
    widget.promptRelay?.addListener(_onPromptRelay);
    unawaited(_controller.initialize());
  }

  @override
  void dispose() {
    widget.promptRelay?.removeListener(_onPromptRelay);
    widget.onPetMood?.call(PetMood.idle);
    _controller.removeListener(_onControllerChanged);
    _controller.dispose();
    _composer.dispose();
    _composerFocus.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _onPromptRelay() {
    final relay = widget.promptRelay;
    if (relay == null) return;
    final text = relay.value?.trim() ?? '';
    if (text.isEmpty) return;
    relay.value = null;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final busy = _controller.commandRunning || _controller.turnRunning || _controller.sessionBusy || _controller.starting;
      _composer.text = text;
      _composer.selection = TextSelection.collapsed(offset: text.length);
      if (busy) {
        _composerFocus.requestFocus();
        setState(() {});
        _showSnackBar('Hermes 正在处理上一条，已把消息放进输入框');
        return;
      }
      unawaited(_send());
    });
  }

  void _onControllerChanged() {
    _scrollToEnd();
    final busy = _controller.turnRunning || _controller.commandRunning || _controller.starting;
    widget.onPetMood?.call(busy ? PetMood.thinking : PetMood.idle);
    final prefill = _controller.prefillText;
    if (prefill == null) return;
    final text = _controller.consumePrefill();
    if (text == null) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      _composer.text = text;
      _composer.selection = TextSelection.collapsed(offset: text.length);
      _composerFocus.requestFocus();
      setState(() {});
    });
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

  void _showSnackBar(String message) {
    if (!mounted) return;
    final messenger = ScaffoldMessenger.of(context);
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(SnackBar(content: Text(message)));
  }

  Future<void> _send() async {
    if (_controller.commandRunning || _controller.sessionBusy || _controller.starting || _controller.submittingPrompt) {
      return;
    }
    final text = _composer.text;
    final hasImages = _controller.pendingImages.isNotEmpty;
    if (text.trim().isEmpty && !hasImages) return;
    if (text.trim().isNotEmpty && _controller.isKnownSlashCommand(text)) {
      final token = text.trimLeft().split(RegExp(r'\s+')).first;
      _composer.clear();
      if (mounted) setState(() {});
      _showSnackBar('命令请从命令面板运行，不需要手动输入 /');
      await showHermesCommandSheet(context, _controller, initialQuery: token);
      return;
    }
    if (_controller.turnRunning) {
      if (_controller.status.canonical == false) return;
      _composer.clear();
      if (mounted) setState(() {});
      await _controller.queueMessage(text);
      return;
    }
    _composer.clear();
    if (mounted) setState(() {});
    await _controller.send(text);
  }

  Future<void> _pickImages() async {
    if (_controller.turnRunning || _controller.commandRunning || _controller.sessionBusy || _controller.starting) {
      return;
    }
    final remaining = HermesChatController.maxPendingImages - _controller.pendingImages.length;
    if (remaining <= 0) {
      _showSnackBar('一次最多添加 ${HermesChatController.maxPendingImages} 张图片');
      return;
    }
    try {
      final response = await _imageChannel.invokeMethod<Object?>('pickImages', {'limit': remaining});
      if (!mounted || response is! List || response.isEmpty) return;
      for (final raw in response) {
        if (raw is! Map) continue;
        final name = raw['name'];
        final bytes = raw['bytes'];
        if (name is! String || bytes is! Uint8List) continue;
        final error = _controller.addPendingImage(name: name, bytes: bytes);
        if (error != null) {
          _showSnackBar(error);
          break;
        }
      }
    } on PlatformException catch (failure) {
      if (mounted) _showSnackBar(failure.message ?? '选择图片失败，请重试');
    } on MissingPluginException {
      if (mounted) _showSnackBar('当前设备不支持选择图片');
    } catch (_) {
      if (mounted) _showSnackBar('选择图片失败，请重试');
    }
  }

  String _statusText(HermesRuntimeStatus status) {
    final remote = _controller.connectionConfig.isRemote;
    final label = remote ? '服务器 Hermes' : '本机 Hermes';
    final progress = status.installProgress;
    return switch (status.phase) {
      HermesRuntimePhase.notInstalled => remote ? 'Bridge 运行时未安装' : '本机运行时未安装',
      HermesRuntimePhase.installing => progress == null ? '正在安装运行时' : '正在安装 $progress%',
      HermesRuntimePhase.starting => remote ? '正在连接服务器 Hermes' : '正在启动本机 Hermes',
      HermesRuntimePhase.running => status.connection == 'connected' ? '$label · 已连接' : '$label · 连接中',
      HermesRuntimePhase.stopping => '正在停止',
      HermesRuntimePhase.stopped => '$label 已停止',
      HermesRuntimePhase.error => status.error ?? '$label 错误',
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
        final slashTyped = _composer.text.trimLeft().startsWith('/');
        final autoApprove = _controller.autoApproveActive;
        final canQueue =
            _controller.turnRunning &&
            _controller.status.canonical != false &&
            !_controller.sessionBusy &&
            !_controller.submittingPrompt &&
            (_composer.text.trim().isNotEmpty || _controller.pendingImages.isNotEmpty);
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
                      onPressed: () => _imageChannel.invokeMethod<void>('notificationSettings'),
                      icon: const Icon(Icons.notifications_outlined),
                    ),
                    IconButton(
                      tooltip: '历史会话',
                      onPressed: _controller.starting ? null : () => showHermesHistorySheet(context, _controller),
                      icon: const Icon(Icons.history),
                    ),
                    IconButton(
                      tooltip: '设置',
                      onPressed: _controller.starting ? null : () => showHermesSettingsSheet(context, _controller),
                      icon: const Icon(Icons.tune),
                    ),
                    if (status.phase == HermesRuntimePhase.installing || status.phase == HermesRuntimePhase.starting)
                      const SizedBox(width: 22, height: 22, child: CircularProgressIndicator(strokeWidth: 2))
                    else
                      IconButton(
                        tooltip: status.phase == HermesRuntimePhase.running ? '停止 Hermes' : '启动 Hermes',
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
                child: Column(
                  children: [
                    if (_controller.hasOlderMessages)
                      Padding(
                        padding: const EdgeInsets.only(top: 6),
                        child: TextButton(
                          onPressed: _controller.loadingOlderMessages
                              ? null
                              : () => unawaited(_controller.loadOlderMessages()),
                          child: Text(_controller.loadingOlderMessages ? '加载中…' : '加载更早消息'),
                        ),
                      ),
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
                  ],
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
              if (_controller.pendingPrompts.isNotEmpty)
                ConstrainedBox(
                  constraints: const BoxConstraints(maxHeight: 300),
                  child: SingleChildScrollView(
                    child: Column(
                      children: [
                        for (final prompt in _controller.pendingPrompts)
                          _PromptCard(key: ValueKey('prompt-${prompt.key}'), controller: _controller, prompt: prompt),
                      ],
                    ),
                  ),
                ),
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 2, 12, 2),
                child: Row(
                  children: [
                    Expanded(
                      child: Row(
                        children: [
                          Flexible(
                            child: Tooltip(
                              message: '${_controller.currentProviderLabel} · 切换模型或配置 API Key',
                              child: ActionChip(
                                avatar: const Icon(Icons.memory, size: 16),
                                label: Text(
                                  _controller.currentModelLabel,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(fontSize: 12),
                                ),
                                visualDensity: VisualDensity.compact,
                                materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                                onPressed: () => showHermesModelSheet(context, _controller),
                              ),
                            ),
                          ),
                          const SizedBox(width: 6),
                          Tooltip(
                            message: '授权与自动批准设置',
                            child: ActionChip(
                              avatar: Icon(
                                autoApprove ? Icons.gpp_maybe_outlined : Icons.shield_outlined,
                                size: 16,
                                color: autoApprove ? scheme.error : null,
                              ),
                              label: Text(
                                _controller.approvalModeLabel,
                                style: TextStyle(fontSize: 12, color: autoApprove ? scheme.onErrorContainer : null),
                              ),
                              backgroundColor: autoApprove ? scheme.errorContainer : null,
                              visualDensity: VisualDensity.compact,
                              materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                              onPressed: () => showHermesSettingsSheet(context, _controller, initialTab: 2),
                            ),
                          ),
                          if (_controller.commandRunning || _controller.modelBusy) ...[
                            const SizedBox(width: 8),
                            const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
                          ],
                        ],
                      ),
                    ),
                    const SizedBox(width: 6),
                    IconButton.filledTonal(
                      tooltip: '命令面板',
                      onPressed: _controller.commandRunning ? null : () => showHermesCommandSheet(context, _controller),
                      visualDensity: VisualDensity.compact,
                      iconSize: 20,
                      icon: const Icon(Icons.add),
                    ),
                  ],
                ),
              ),
              if (slashTyped)
                Container(
                  margin: const EdgeInsets.fromLTRB(16, 2, 16, 2),
                  padding: const EdgeInsets.fromLTRB(12, 4, 4, 4),
                  decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(12)),
                  child: Row(
                    children: [
                      Icon(Icons.info_outline, size: 16, color: scheme.onSecondaryContainer),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '命令请从命令面板点选运行；直接发送会作为普通消息。',
                          style: TextStyle(fontSize: 11, color: scheme.onSecondaryContainer),
                        ),
                      ),
                      TextButton(
                        style: TextButton.styleFrom(
                          foregroundColor: scheme.onSecondaryContainer,
                          visualDensity: VisualDensity.compact,
                        ),
                        onPressed: () {
                          final token = _composer.text.trimLeft().split(RegExp(r'\s+')).first;
                          unawaited(
                            showHermesCommandSheet(context, _controller, initialQuery: token == '/' ? null : token),
                          );
                        },
                        child: const Text('打开命令面板'),
                      ),
                    ],
                  ),
                ),
              if (_controller.queuedPrompts.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 4, 16, 2),
                  child: HermesQueuedPromptsStrip(controller: _controller),
                ),
              if (_controller.pendingImages.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 4, 16, 2),
                  child: HermesPendingImagesStrip(controller: _controller),
                ),
              Padding(
                padding: const EdgeInsets.fromLTRB(12, 6, 12, 12),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    IconButton.filledTonal(
                      tooltip: '上传图片',
                      onPressed: busy || _controller.commandRunning || _controller.sessionBusy || _controller.starting
                          ? null
                          : () => unawaited(_pickImages()),
                      icon: const Icon(Icons.add_photo_alternate_outlined),
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: TextField(
                        controller: _composer,
                        focusNode: _composerFocus,
                        minLines: 1,
                        maxLines: 5,
                        textInputAction: TextInputAction.send,
                        onChanged: (_) => setState(() {}),
                        onSubmitted: (_) => unawaited(_send()),
                        decoration: InputDecoration(
                          hintText: '给 Hermes 发消息…',
                          hintMaxLines: 1,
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
                    if (canQueue) ...[
                      const SizedBox(width: 6),
                      IconButton.filledTonal(
                        tooltip: '排队发送',
                        onPressed: () => unawaited(_send()),
                        icon: const Icon(Icons.schedule_send),
                      ),
                    ],
                    const SizedBox(width: 6),
                    IconButton.filled(
                      tooltip: busy && _controller.turnRunning ? '停止任务' : '发送',
                      onPressed: _controller.submittingPrompt
                          ? null
                          : busy && _controller.turnRunning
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
              _controller.connectionConfig.isRemote
                  ? '已连接远程 Hermes 服务器，可以读取服务器工作区、执行命令和调用工具。'
                  : '本机 Hermes 运行在手机内部，可以读取工作区、执行命令和调用工具。',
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
        final hasText = message.text.trim().isNotEmpty;
        final hasBadges = message.imageCount > 0 || message.queued;
        return Align(
          alignment: Alignment.centerRight,
          child: Container(
            margin: const EdgeInsets.only(top: 10, left: 36),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(color: scheme.primaryContainer, borderRadius: BorderRadius.circular(16)),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.end,
              mainAxisSize: MainAxisSize.min,
              children: [
                if (hasBadges)
                  Wrap(
                    spacing: 4,
                    runSpacing: 4,
                    alignment: WrapAlignment.end,
                    children: [
                      if (message.imageCount > 0)
                        Container(
                          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                          decoration: BoxDecoration(
                            color: scheme.primary.withValues(alpha: 0.14),
                            borderRadius: BorderRadius.circular(10),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(Icons.image_outlined, size: 15, color: scheme.onPrimaryContainer),
                              const SizedBox(width: 4),
                              Text(
                                message.imageCount == 1 ? '图片' : '图片 × ${message.imageCount}',
                                style: TextStyle(fontSize: 12, color: scheme.onPrimaryContainer),
                              ),
                            ],
                          ),
                        ),
                      if (message.queued)
                        Container(
                          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                          decoration: BoxDecoration(
                            color: scheme.tertiaryContainer,
                            borderRadius: BorderRadius.circular(10),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(Icons.schedule_send, size: 15, color: scheme.onTertiaryContainer),
                              const SizedBox(width: 4),
                              Text('排队中', style: TextStyle(fontSize: 12, color: scheme.onTertiaryContainer)),
                            ],
                          ),
                        ),
                    ],
                  ),
                if (hasBadges && hasText) const SizedBox(height: 6),
                if (hasText) SelectableText(message.text),
              ],
            ),
          ),
        );
      case HermesChatRole.assistant:
        return Padding(
          padding: const EdgeInsets.only(top: 12, right: 20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (message.text.isNotEmpty)
                HermesMarkdown(message.text, style: const TextStyle(fontSize: 15, height: 1.55))
              else if (!message.interrupted)
                Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2)),
                    const SizedBox(width: 8),
                    Text('思考中…', style: TextStyle(color: scheme.onSurfaceVariant)),
                  ],
                ),
              if (message.interrupted)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text('已中断', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                ),
            ],
          ),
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
      case HermesChatRole.command:
        return Container(
          margin: const EdgeInsets.only(top: 10),
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: scheme.surfaceContainerLow,
            borderRadius: BorderRadius.circular(14),
            border: Border.all(color: scheme.outlineVariant),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.terminal, size: 17, color: scheme.primary),
                  const SizedBox(width: 8),
                  Text(message.label ?? '命令结果', style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 13)),
                ],
              ),
              const SizedBox(height: 8),
              if (message.text.trim().isEmpty)
                Text('命令已执行', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant))
              else
                HermesMarkdown(message.text, style: TextStyle(fontSize: 12.5, height: 1.5, color: scheme.onSurface)),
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
            child: Text(
              message.text,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
            ),
          ),
        );
    }
  }
}

class _Questions extends StatefulWidget {
  const _Questions({required this.prompt, required this.controller});
  final HermesPendingPrompt prompt;
  final HermesChatController controller;

  @override
  State<_Questions> createState() => _QuestionsState();
}

class _QuestionsState extends State<_Questions> {
  late final answers = <String, String>{
    for (final e in widget.prompt.answers.entries)
      if (e.key is String && e.value is String) e.key as String: e.value as String,
  };

  Widget _question(Map<Object?, Object?> question) {
    final id = question['qid'] as String;
    final choices = question['choices'];
    final multi = question['multiSelect'] == true || question['multi_select'] == true;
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
    final questions = widget.prompt.questions;
    final ready = questions.every((q) => answers[q['qid']]?.isNotEmpty == true);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final question in questions) _question(question),
        FilledButton(
          onPressed: !ready
              ? null
              : () => widget.controller.respondToPrompt(
                  widget.prompt,
                  answers[questions.first['qid']]!,
                  answers: answers,
                ),
          child: const Text('提交'),
        ),
      ],
    );
  }
}

class _PromptCard extends StatefulWidget {
  const _PromptCard({super.key, required this.controller, required this.prompt});

  final HermesChatController controller;
  final HermesPendingPrompt prompt;

  @override
  State<_PromptCard> createState() => _PromptCardState();
}

class _PromptCardState extends State<_PromptCard> {
  final _answer = TextEditingController();
  final Set<String> _selected = {};

  HermesChatController get _controller => widget.controller;
  HermesPendingPrompt get _prompt => widget.prompt;

  @override
  void dispose() {
    _answer.dispose();
    super.dispose();
  }

  String _choiceLabel(String choice) => switch (choice) {
    'once' => '允许一次',
    'session' => '本会话允许',
    'always' => '始终允许',
    'deny' => '拒绝',
    _ => choice,
  };

  String _accessLabel(String access) => switch (access) {
    'read' => '只读',
    'read_write' => '读写',
    _ => access,
  };

  List<String> _orderedApprovalChoices() {
    const order = ['once', 'session', 'always', 'deny'];
    int rank(String choice) {
      final index = order.indexOf(choice);
      return index < 0 ? order.length : index;
    }

    final list = [..._prompt.choices];
    if (list.isEmpty) list.addAll(const ['once', 'deny']);
    list.sort((a, b) => rank(a).compareTo(rank(b)));
    return list;
  }

  String _approvalTitle() {
    if (_prompt.path != null) return '需要授权：访问文件';
    return switch (_prompt.approvalKind) {
      'command' => '需要授权：执行命令',
      'access' => '需要授权：访问资源',
      'network' => '需要授权：网络访问',
      _ => '需要授权',
    };
  }

  Future<void> _choose(String choice) async {
    if (_prompt.kind == HermesPromptKind.approval && choice == 'deny') {
      final reason = TextEditingController();
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (dialogContext) => AlertDialog(
          title: const Text('拒绝授权'),
          content: TextField(
            controller: reason,
            autofocus: true,
            maxLines: 3,
            minLines: 1,
            decoration: const InputDecoration(labelText: '拒绝原因（可选）', border: OutlineInputBorder()),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('取消')),
            FilledButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: const Text('确认拒绝')),
          ],
        ),
      );
      final text = reason.text.trim();
      reason.dispose();
      if (confirmed == true && mounted) {
        await _controller.respondToPrompt(_prompt, 'deny', reason: text);
      }
      return;
    }
    await _controller.respondToPrompt(_prompt, choice);
  }

  void _submitAnswer() {
    final answer = _answer.text.trim();
    if (answer.isEmpty) return;
    _answer.clear();
    unawaited(_controller.respondToPrompt(_prompt, answer));
  }

  void _submitMulti() {
    if (_selected.isEmpty) return;
    final answer = jsonEncode(_selected.toList());
    _selected.clear();
    unawaited(_controller.respondToPrompt(_prompt, answer));
  }

  @override
  Widget build(BuildContext context) {
    final prompt = _prompt;
    final scheme = Theme.of(context).colorScheme;
    final approval = prompt.kind == HermesPromptKind.approval;
    final responding = _controller.isPromptResponding(prompt);
    final promptError = _controller.promptError(prompt);
    final onSurface = scheme.onSecondaryContainer;

    return Container(
      margin: const EdgeInsets.fromLTRB(16, 0, 16, 8),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(approval ? Icons.shield_outlined : Icons.help_outline, size: 20, color: onSurface),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  approval ? _approvalTitle() : '需要补充信息',
                  style: TextStyle(fontWeight: FontWeight.w700, color: onSurface),
                ),
              ),
              if (prompt.risk != null || prompt.smartDenied)
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                  decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(8)),
                  child: Text(
                    prompt.risk != null ? '风险 ${prompt.risk}' : '需人工确认',
                    style: TextStyle(fontSize: 11, color: scheme.onErrorContainer),
                  ),
                ),
            ],
          ),
          if (prompt.command != null) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.fromLTRB(10, 6, 2, 6),
              decoration: BoxDecoration(color: scheme.surface, borderRadius: BorderRadius.circular(10)),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Expanded(
                    child: SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      padding: const EdgeInsets.symmetric(vertical: 4),
                      child: SelectableText(
                        prompt.command!,
                        style: const TextStyle(fontFamily: 'JetBrainsMono', fontSize: 12),
                      ),
                    ),
                  ),
                  IconButton(
                    tooltip: '复制命令',
                    visualDensity: VisualDensity.compact,
                    iconSize: 17,
                    onPressed: () async {
                      final messenger = ScaffoldMessenger.of(context);
                      await Clipboard.setData(ClipboardData(text: prompt.command!));
                      if (!mounted) return;
                      messenger.showSnackBar(const SnackBar(content: Text('已复制命令'), duration: Duration(seconds: 1)));
                    },
                    icon: const Icon(Icons.copy_outlined),
                  ),
                ],
              ),
            ),
          ],
          if (prompt.path != null) ...[
            const SizedBox(height: 8),
            _metaRow(
              context,
              icon: Icons.folder_outlined,
              label: '路径',
              value: prompt.access != null ? '${prompt.path} · ${_accessLabel(prompt.access!)}' : prompt.path!,
            ),
          ],
          if (prompt.host != null) ...[
            const SizedBox(height: 6),
            _metaRow(context, icon: Icons.language, label: '主机', value: prompt.host!),
          ],
          if (prompt.toolName != null) ...[
            const SizedBox(height: 6),
            _metaRow(context, icon: Icons.build_outlined, label: '工具', value: prompt.toolName!),
          ],
          if (prompt.description != null || (prompt.questions.isEmpty && prompt.question != null)) ...[
            const SizedBox(height: 8),
            Text(
              prompt.description ?? prompt.question ?? '',
              style: TextStyle(fontSize: 13, color: onSurface, height: 1.4),
            ),
          ],
          const SizedBox(height: 10),
          if (responding) ...[
            Row(
              children: [
                SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2, color: onSurface)),
                const SizedBox(width: 8),
                Text('正在提交…', style: TextStyle(fontSize: 12, color: onSurface)),
              ],
            ),
          ] else if (approval) ...[
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final choice in _orderedApprovalChoices())
                  switch (choice) {
                    'deny' => OutlinedButton(
                      onPressed: () => unawaited(_choose(choice)),
                      child: Text(_choiceLabel(choice)),
                    ),
                    'once' => FilledButton(
                      onPressed: () => unawaited(_choose(choice)),
                      child: Text(_choiceLabel(choice)),
                    ),
                    _ => FilledButton.tonal(
                      onPressed: () => unawaited(_choose(choice)),
                      child: Text(_choiceLabel(choice)),
                    ),
                  },
              ],
            ),
          ] else if (prompt.questions.isNotEmpty) ...[
            _Questions(prompt: prompt, controller: _controller),
          ] else if (prompt.choices.isNotEmpty) ...[
            if (prompt.multiSelect) ...[
              Wrap(
                spacing: 8,
                runSpacing: 6,
                children: [
                  for (final choice in prompt.choices)
                    FilterChip(
                      label: Text(choice),
                      selected: _selected.contains(choice),
                      onSelected: (selected) => setState(() {
                        if (selected) {
                          _selected.add(choice);
                        } else {
                          _selected.remove(choice);
                        }
                      }),
                    ),
                ],
              ),
              const SizedBox(height: 8),
              FilledButton(onPressed: _selected.isEmpty ? null : _submitMulti, child: const Text('提交')),
            ] else
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final choice in prompt.choices)
                    FilledButton.tonal(
                      onPressed: () => unawaited(_controller.respondToPrompt(prompt, choice)),
                      child: Text(choice),
                    ),
                ],
              ),
          ] else ...[
            TextField(
              controller: _answer,
              minLines: 1,
              maxLines: 4,
              decoration: const InputDecoration(hintText: '输入回答'),
            ),
            const SizedBox(height: 8),
            FilledButton(onPressed: _submitAnswer, child: const Text('提交')),
          ],
          if (promptError != null) ...[
            const SizedBox(height: 8),
            Text(promptError, style: TextStyle(fontSize: 12, color: scheme.error)),
          ],
        ],
      ),
    );
  }

  Widget _metaRow(BuildContext context, {required IconData icon, required String label, required String value}) {
    final scheme = Theme.of(context).colorScheme;
    final foreground = scheme.onSecondaryContainer;
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.only(top: 1),
          child: Icon(icon, size: 15, color: foreground),
        ),
        const SizedBox(width: 6),
        Text('$label：', style: TextStyle(fontSize: 12, color: foreground.withValues(alpha: 0.75))),
        Expanded(
          child: SelectableText(value, style: TextStyle(fontSize: 12, color: foreground, height: 1.35)),
        ),
      ],
    );
  }
}
