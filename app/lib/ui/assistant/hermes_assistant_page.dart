import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../runtime/live_media_host.dart';
import '../hermes/hermes_chat_page.dart' show HermesPromptCard;
import '../hermes/hermes_markdown.dart';
import 'assistant_live_state.dart';

typedef AssistantMediaHostFactory = LiveMediaHost Function();

/// 独立极简助理对话 / Live 路由页。
///
/// 复用外壳持有的同一个 [HermesChatController]（含当前会话与待处理操作），
/// Live 只渲染 Node 的全量 `desktop.live.changed` 状态，音频薄层由本页持有。
class HermesAssistantPage extends StatefulWidget {
  const HermesAssistantPage({
    super.key,
    required this.controller,
    required this.onExit,
    this.liveClient,
    this.mediaHostFactory,
  });

  final HermesChatController controller;
  final VoidCallback onExit;

  /// 测试时可替换运行时与媒体宿主。
  final HermesRuntimeClient? liveClient;
  final AssistantMediaHostFactory? mediaHostFactory;

  @override
  State<HermesAssistantPage> createState() => _HermesAssistantPageState();
}

class _HermesAssistantPageState extends State<HermesAssistantPage> with WidgetsBindingObserver {
  late final HermesRuntimeClient _liveClient;
  late final StreamSubscription<Map<Object?, Object?>> _liveEvents;
  final _composer = TextEditingController();
  final _scroll = ScrollController();

  LiveMediaHost? _mediaHost;
  AssistantLiveState? _liveState;
  String? _liveActionError;
  bool _liveCallBusy = false;
  Map<String, Object?>? _liveTarget;
  bool _exiting = false;

  HermesChatController get _controller => widget.controller;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _liveClient = widget.liveClient ?? HermesRuntimeClient();
    _mediaHost = _newMediaHost();
    _liveEvents = _liveClient.events.listen(
      _onRuntimeEvent,
      onError: (Object failure) {
        if (!mounted) return;
        setState(() => _liveActionError = _describeLiveError(failure));
      },
    );
    _controller.addListener(_onControllerChanged);
    unawaited(_controller.initialize());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _controller.removeListener(_onControllerChanged);
    unawaited(_liveEvents.cancel());
    unawaited(_endLive());
    _disposeMediaHost();
    _composer.dispose();
    _scroll.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.paused &&
        state != AppLifecycleState.hidden &&
        state != AppLifecycleState.detached) {
      return;
    }
    // 仅前台语音：进后台立即结束 Live 并释放音频薄层，不自动恢复或开麦。
    unawaited(_endLive());
    _disposeMediaHost();
    if (mounted) setState(() => _liveState = null);
  }

  LiveMediaHost _newMediaHost() => (widget.mediaHostFactory ?? LiveMediaHost.new)();

  void _ensureMediaHost() {
    _mediaHost ??= _newMediaHost();
  }

  void _disposeMediaHost() {
    final host = _mediaHost;
    _mediaHost = null;
    if (host == null) return;
    try {
      host.dispose();
    } catch (_) {
      // 资源释放失败不应阻塞退出或切后台。
    }
  }

  void _onControllerChanged() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroll.hasClients) return;
      _scroll.animateTo(
        _scroll.position.maxScrollExtent,
        duration: const Duration(milliseconds: 160),
        curve: Curves.easeOut,
      );
    });
  }

  void _onRuntimeEvent(Map<Object?, Object?> event) {
    if (!mounted) return;
    if (event['type'] == 'status' && _liveTarget != null) {
      final status = event['status'];
      if (status is Map && status['bridgeReady'] == false) {
        _disposeMediaHost();
        _liveTarget = null;
        setState(() {
          _liveState = null;
          _liveActionError = 'Hermes 运行时已断开';
        });
      }
    }
    if (event['type'] != 'bridge') return;
    final name = event['event'];
    final raw = event['data'];
    if (raw is! Map) return;
    final data = raw.cast<Object?, Object?>();
    if (name == 'desktop.live.changed') {
      final target = _liveTarget;
      if (target == null || (target['callId'] != null && data['callId'] != target['callId'])) return;
      final next = AssistantLiveState.fromMap(data);
      target['callId'] = next.callId;
      setState(() {
        _liveState = next;
        if (!next.active) _liveTarget = null;
      });
      return;
    }
    if (name == 'desktop.live.media') {
      final host = _mediaHost;
      if (host != null && (data['op'] == 'close' || data['callId'] == _liveTarget?['callId'])) {
        unawaited(_forwardMedia(host, data));
      }
    }
  }

  Future<void> _forwardMedia(LiveMediaHost host, Map<Object?, Object?> data) async {
    try {
      await host.handle(data);
    } catch (_) {
      // 音频薄层会自行把错误回执交给 Node；页面只负责转发。
    }
  }

  String _describeLiveError(Object failure) {
    if (failure is HermesRuntimeException) {
      final message = failure.message?.trim();
      return message != null && message.isNotEmpty ? message : failure.code;
    }
    if (failure is PlatformException) {
      final message = failure.message?.trim();
      return message != null && message.isNotEmpty ? message : failure.code;
    }
    if (failure is MissingPluginException) return '当前平台不支持 Live 语音';
    final text = failure.toString().trim();
    return text.isEmpty ? 'Live 操作失败' : text;
  }

  Future<void> _endLive() async {
    final target = _liveTarget;
    if (target == null) return;
    _liveTarget = null;
    try {
      await _liveClient.bridgeCall('desktop.live.end', target);
    } catch (_) {
      // 运行时先退出时，本地媒体仍由页面释放。
    }
  }

  Future<void> _startLive() async {
    if (_liveCallBusy || _exiting || _liveTarget != null) return;
    setState(() {
      _liveCallBusy = true;
      _liveActionError = null;
    });
    _ensureMediaHost();
    final host = _mediaHost;
    try {
      final sessionId = await _controller.ensureSession();
      if (!mounted || _exiting || host != _mediaHost) return;
      if (sessionId == null || sessionId.isEmpty) {
        throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有可用会话');
      }
      final params = <String, Object?>{'session_id': sessionId, 'profile': _controller.currentProfile};
      _liveTarget = params;
      final result = await _liveClient.bridgeCall('desktop.live.start', {...params});
      if (result is Map && result['callId'] is String) params['callId'] = result['callId'];
    } catch (failure) {
      _liveTarget = null;
      if (!mounted) return;
      setState(() => _liveActionError = _describeLiveError(failure));
    } finally {
      if (mounted) {
        setState(() => _liveCallBusy = false);
      } else {
        _liveCallBusy = false;
      }
    }
  }

  Future<void> _runLiveControl(String method) async {
    final target = _liveTarget;
    if (_liveCallBusy || _exiting || target == null) return;
    setState(() {
      _liveCallBusy = true;
      _liveActionError = null;
    });
    try {
      await _liveClient.bridgeCall(method, target);
    } catch (failure) {
      if (!mounted) return;
      setState(() => _liveActionError = _describeLiveError(failure));
    } finally {
      if (mounted) {
        setState(() => _liveCallBusy = false);
      } else {
        _liveCallBusy = false;
      }
    }
  }

  Future<void> _exit() async {
    if (_exiting) return;
    setState(() => _exiting = true);
    unawaited(_endLive());
    _disposeMediaHost();
    if (mounted) widget.onExit();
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
          child: AnimatedBuilder(
            animation: _controller,
            builder: (context, _) {
              final prompts = _controller.pendingPrompts;
              return Column(
                children: [
                  _header(context),
                  _livePanel(context),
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
            onPressed: _exiting ? null : () => unawaited(_exit()),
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

  Widget _livePanel(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final state = _liveState;
    final status = state?.status ?? AssistantLiveStatus.idle;
    final active = state?.active ?? false;
    final error = _liveActionError?.trim().isNotEmpty == true
        ? _liveActionError!.trim()
        : (state?.error?.trim().isNotEmpty == true ? state!.error!.trim() : null);
    final showRetry = !active && error != null && error.isNotEmpty;
    return Container(
      key: const ValueKey('assistant-live-panel'),
      margin: const EdgeInsets.fromLTRB(16, 4, 16, 8),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(
                Icons.graphic_eq,
                size: 18,
                color: active ? scheme.primary : scheme.onSurfaceVariant,
              ),
              const SizedBox(width: 6),
              const Text('Live', style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700)),
              const SizedBox(width: 8),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                decoration: BoxDecoration(
                  color: active ? scheme.primaryContainer : scheme.surfaceContainerHigh,
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  status.label,
                  key: const ValueKey('assistant-live-status'),
                  style: TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w600,
                    color: active ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
                  ),
                ),
              ),
              if (state?.muted == true) ...[
                const SizedBox(width: 6),
                Text('已静音', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
              ],
              const Spacer(),
              if (_liveCallBusy)
                const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
            ],
          ),
          if (state != null && state.caption.isNotEmpty) ...[
            const SizedBox(height: 8),
            ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 84),
              child: SingleChildScrollView(
                child: Text(
                  state.caption,
                  key: const ValueKey('assistant-live-caption'),
                  style: TextStyle(fontSize: 12.5, height: 1.4, color: scheme.onSurface),
                ),
              ),
            ),
          ],
          if (error != null && error.isNotEmpty) ...[
            const SizedBox(height: 8),
            Text(
              error,
              key: const ValueKey('assistant-live-error'),
              style: TextStyle(fontSize: 12, color: scheme.error, height: 1.35),
            ),
          ],
          const SizedBox(height: 8),
          if (!active)
            Row(
              children: [
                Tooltip(
                  message: showRetry ? '重试 Live' : '开始 Live',
                  child: FilledButton.icon(
                    key: const ValueKey('assistant-live-start'),
                    onPressed: _liveCallBusy || _exiting ? null : () => unawaited(_startLive()),
                    icon: Icon(showRetry ? Icons.refresh_rounded : Icons.mic_none_rounded, size: 18),
                    label: Text(showRetry ? '重试' : '开始 Live'),
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    '仅前台语音，不自动开麦',
                    style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant),
                  ),
                ),
              ],
            )
          else
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                OutlinedButton.icon(
                  key: const ValueKey('assistant-live-mute'),
                  onPressed: _liveCallBusy || _exiting ? null : () => unawaited(_runLiveControl('desktop.live.mute')),
                  icon: Icon(state?.muted == true ? Icons.mic_off_rounded : Icons.mic_rounded, size: 17),
                  label: Text(state?.muted == true ? '取消静音' : '静音'),
                ),
                OutlinedButton.icon(
                  key: const ValueKey('assistant-live-stop-turn'),
                  onPressed: _liveCallBusy || _exiting ? null : () => unawaited(_runLiveControl('desktop.live.stopTurn')),
                  icon: const Icon(Icons.stop_circle_outlined, size: 17),
                  label: const Text('立即回答'),
                ),
                FilledButton.tonalIcon(
                  key: const ValueKey('assistant-live-end'),
                  onPressed: _liveCallBusy || _exiting ? null : () => unawaited(_runLiveControl('desktop.live.end')),
                  icon: const Icon(Icons.call_end_rounded, size: 17),
                  label: const Text('结束 Live'),
                ),
              ],
            ),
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
                  Text(
                    message.label ?? '命令结果',
                    style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 12.5),
                  ),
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
