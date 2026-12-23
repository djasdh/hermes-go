import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart' show ScrollDirection;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_svg/flutter_svg.dart';

import '../../pet/mini_pet_avatar.dart';
import '../../pet/pet_controller.dart';
import '../../pet/pet_flight.dart';
import '../../pet/pet_theme.dart';
import '../../pet/pet_view.dart';
import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_control_models.dart';
import '../../resources/resource_models.dart';
import '../../resources/resource_repository.dart';
import '../../runtime/hermes_runtime_client.dart';
import '../../state/interface_settings_state.dart';
import '../../state/smart_canvas_state.dart';
import '../assistant/live_binding.dart';
import '../assistant/live_controls.dart';
import '../assistant/live_settings_page.dart';
import '../assistant/assistant_live_state.dart';
import '../phone/phone_panel.dart';
import '../resources/resource_library_page.dart';
import '../theme/theme.dart';
import 'hermes_chat_pet_state.dart';
import 'hermes_command_sheet.dart';
import 'hermes_history_sheet.dart';
import 'hermes_markdown.dart';
import 'hermes_model_sheet.dart';
import 'hermes_pending_images.dart';
import 'hermes_process_summary.dart';
import 'hermes_queued_prompts.dart';
import 'hermes_settings_sheet.dart';
import 'hermes_rich_message.dart';
import 'hermes_theme.dart';
import 'hermes_thinking_panel.dart';
import 'hermes_tool_card.dart';

/// 空会话中吉祥物位于欢迎语上方，进入对话后移至顶栏反馈任务状态。
class HermesChatPage extends ConsumerStatefulWidget {
  const HermesChatPage({super.key, required this.live});

  final LiveBinding live;

  @override
  ConsumerState<HermesChatPage> createState() => _HermesChatPageState();
}

class _HermesChatPageState extends ConsumerState<HermesChatPage> with WidgetsBindingObserver, TickerProviderStateMixin {
  late final HermesChatController _controller;
  final _pet = PetController();
  late final PetFlight _flight;
  late final ValueNotifier<ChatPetState> _activity;
  late final AnimationController _fade;
  ChatPetState? _outgoing;
  bool _focusConsumed = false;
  bool _editing = false;
  bool get _hasConversation => _controller.messages.isNotEmpty || _controller.pendingPrompt != null;
  late bool _inHeader;
  bool _motionEnabled = false;
  static const _imageChannel = MethodChannel('hermes/app');
  final _composer = TextEditingController();
  final _composerFocus = FocusNode();
  final _scroll = ScrollController();
  final _composerFieldKey = GlobalKey(debugLabel: 'hermes-composer-field');

  Timer? _turnTimer;
  DateTime? _turnStartedAt;
  final ValueNotifier<Duration> _turnElapsed = ValueNotifier<Duration>(Duration.zero);
  final ValueNotifier<int> _chatRevision = ValueNotifier<int>(0);
  String _chatSignatureCache = '';
  bool _autoScrollScheduled = false;
  bool _autoScrollCorrecting = false;
  int _autoScrollRequest = 0;
  bool _forceFollowNextChange = false;
  final Map<int, _ReplyMeta> _replyMeta = <int, _ReplyMeta>{};
  bool _modelsPreloadRequested = false;

  final Map<String, ({String signature, Widget widget})> _entryWidgetCache = {};
  ThemeData? _entryCacheTheme;
  InterfaceSettings? _entryCacheSettings;
  Locale? _entryCacheLocale;
  String? _entryCacheSessionId;

  final Map<String, bool> _expandedOverrides = <String, bool>{};
  ResourceRepository? _resources;
  Future<ResourceRepository?>? _resourcesFuture;
  Timer? _resourceTimer;
  String? _lastSessionSyncSignature;
  final Map<String, String> _pendingFileResources = <String, String>{};

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _controller = widget.live.chat;
    _flight = PetFlight(this);
    _inHeader = _hasConversation;
    _fade = AnimationController(vsync: this, duration: const Duration(milliseconds: 200))
      ..addStatusListener((status) {
        if (status != AnimationStatus.dismissed || _outgoing == null) return;
        _outgoing = null;
        _chatRevision.value++;
      });
    _activity = ValueNotifier(chatPetState(_controller, editing: false));
    if (!_inHeader) _pet.setAmbient(_activity.value.mood);
    _chatSignatureCache = _chatSignature();
    _controller.addListener(_onControllerChanged);
    _composer.addListener(_onDraftChanged);
    _composerFocus.addListener(_onComposerFocusChanged);
    unawaited(_controller.initialize());
    unawaited(_ensureResources());
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _motionEnabled = !MediaQuery.disableAnimationsOf(context) && TickerMode.valuesOf(context).enabled;
    if (!_motionEnabled) _flight.finish();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _turnTimer?.cancel();
    _resourceTimer?.cancel();
    _resources?.dispose();
    _turnElapsed.dispose();
    _chatRevision.dispose();
    _fade.dispose();
    _activity.dispose();
    _flight.dispose();
    _controller.removeListener(_onControllerChanged);
    _pet.dispose();
    _composerFocus.removeListener(_onComposerFocusChanged);
    _composer.dispose();
    _composerFocus.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _onComposerFocusChanged() {
    _focusConsumed = false;
    _onDraftChanged();
    if (_composerFocus.hasFocus) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted || !_scroll.hasClients) return;
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (!mounted || !_scroll.hasClients) return;
          _scroll.animateTo(
            _scroll.position.maxScrollExtent,
            duration: const Duration(milliseconds: 180),
            curve: Curves.easeOut,
          );
        });
      });
    }
  }

  @override
  void didChangeMetrics() {
    if (!_composerFocus.hasFocus) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroll.hasClients) return;
      _scroll.animateTo(
        _scroll.position.maxScrollExtent,
        duration: const Duration(milliseconds: 180),
        curve: Curves.easeOut,
      );
    });
  }

  String _chatSignature() {
    final b = StringBuffer()
      ..write(_controller.sessionId ?? '')
      ..write('|')
      ..write(_controller.turnRunning ? 1 : 0)
      ..write(':')
      ..write(_controller.pendingPrompts.length)
      ..write('|')
      ..write(_controller.hasOlderMessages ? 1 : 0)
      ..write('|')
      ..write(_controller.loadingOlderMessages ? 1 : 0)
      ..write('|')
      ..write(_controller.status.phase.index)
      ..write(':')
      ..write(_controller.status.connection ?? '')
      ..write(':')
      ..write(_controller.status.installProgress ?? -1)
      ..write(':')
      ..write(_controller.currentModelLabel);
    for (final m in _controller.messages) {
      b
        ..write('|')
        ..write(m.id)
        ..write(':')
        ..write(m.role.index)
        ..write(':')
        ..write(m.text.hashCode)
        ..write(':')
        ..write(m.reasoning.hashCode)
        ..write(':')
        ..write(m.running ? 1 : 0)
        ..write(m.failed ? 1 : 0)
        ..write(m.interrupted ? 1 : 0)
        ..write(m.queued ? 1 : 0)
        ..write(m.imageCount)
        ..write(':')
        ..write(m.toolName?.hashCode ?? 0)
        ..write(':')
        ..write(m.detail?.hashCode ?? 0)
        ..write(':')
        ..write(m.toolPreview?.hashCode ?? 0)
        ..write(':')
        ..write(m.label?.hashCode ?? 0);
    }
    return b.toString();
  }

  bool _isNearBottom() {
    if (!_scroll.hasClients) return true;
    final position = _scroll.position;
    if (!position.hasContentDimensions) return true;
    return (position.maxScrollExtent - position.pixels) <= 120;
  }

  void _cancelAutoScroll() {
    _autoScrollRequest++;
    _autoScrollCorrecting = false;
  }

  void _scheduleAutoScroll() {
    if (_autoScrollScheduled) return;
    _autoScrollScheduled = true;
    final request = _autoScrollRequest;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _autoScrollScheduled = false;
      if (!mounted || !_scroll.hasClients || request != _autoScrollRequest) {
        _autoScrollCorrecting = false;
        return;
      }
      final position = _scroll.position;
      if (!position.hasContentDimensions) return;
      if (position.isScrollingNotifier.value && !_autoScrollCorrecting) return;
      final target = position.maxScrollExtent;
      _autoScrollCorrecting = false;
      if ((target - position.pixels).abs() < 0.5) return;
      position.jumpTo(target);
      // ListView.builder 首次布局按均值估算 maxScrollExtent；末尾条目高度不同时，
      // 跳到估算底部后还需要下一帧测得真实范围再贴底一次。程序跳转会留下滚动通知，
      // 用 correcting 标记允许这一帧修正，用户手势则通过 request 编号取消。
      _autoScrollCorrecting = true;
      _scheduleAutoScroll();
      WidgetsBinding.instance.scheduleFrame();
    });
  }

  void _onDraftChanged() {
    if (_composer.text.isNotEmpty) _focusConsumed = false;
    final editing = (_composerFocus.hasFocus && !_focusConsumed) || _composer.text.isNotEmpty;
    if (_editing == editing) return;
    _editing = editing;
    _syncChatPet();
  }

  void _syncChatPet() {
    final old = _activity.value;
    final next = chatPetState(_controller, editing: _editing, previous: old);
    if (!_inHeader || old.session != next.session || !_motionEnabled) {
      _outgoing = null;
      _fade.stop();
    } else if (!old.preview && (next.preview || next.afterUser != old.afterUser)) {
      // 旧头像只在退出动画期间占位。预备行转为正式回复时复用同一组件。
      if (old.afterUser != null || _controller.messages.firstOrNull?.role == HermesChatRole.assistant) {
        _outgoing = old;
        _fade.reverse(from: 1);
      }
    } else if (!next.preview && _outgoing?.afterUser == next.afterUser) {
      _outgoing = null;
      _fade.stop();
    }
    _activity.value = next;
    if (!_inHeader) {
      _pet.setAmbient(next.mood);
      if (next.mood == PetMood.idle && old.mood == PetMood.spin) _pet.flashMood(PetMood.wake, 0.9);
    }
  }

  void _onControllerChanged() {
    var leftHeader = false;
    if (_inHeader != _hasConversation) {
      _inHeader = _hasConversation;
      leftHeader = !_inHeader;
      if (_motionEnabled) _flight.move(toHeader: _inHeader);
    }
    _syncChatPet();
    if (leftHeader) _pet.flashMood(PetMood.wake, 0.9);
    final signature = _chatSignature();
    if (signature != _chatSignatureCache) {
      _chatSignatureCache = signature;
      _chatRevision.value++;
    }
    final follow = _forceFollowNextChange || _isNearBottom();
    _forceFollowNextChange = false;
    if (follow) _scheduleAutoScroll();
    final running = _controller.turnRunning;
    if (running && _turnStartedAt == null) {
      _turnStartedAt = DateTime.now();
      _turnElapsed.value = Duration.zero;
      _turnTimer?.cancel();
      _turnTimer = Timer.periodic(const Duration(seconds: 1), (_) {
        if (!mounted) return;
        final started = _turnStartedAt;
        if (started == null) return;
        _turnElapsed.value = DateTime.now().difference(started);
      });
    } else if (!running && _turnStartedAt != null) {
      final started = _turnStartedAt!;
      final elapsed = _turnElapsed.value;
      final duration = elapsed > Duration.zero ? elapsed : DateTime.now().difference(started);
      _rememberReplyMeta(duration);
      _turnStartedAt = null;
      _turnTimer?.cancel();
      _turnTimer = null;
      _turnElapsed.value = Duration.zero;
    }
    _trackPendingUploads();
    _scheduleResourceSync();
    final voiceText = _controller.voiceDraft.trim();
    if (voiceText.isNotEmpty && voiceText != _composer.text) {
      _composer.value = TextEditingValue(
        text: voiceText,
        selection: TextSelection.collapsed(offset: voiceText.length),
      );
    }
    if (!_modelsPreloadRequested &&
        _controller.status.connection == 'connected' &&
        !_controller.modelsLoaded &&
        !_controller.modelsLoading) {
      _modelsPreloadRequested = true;
      unawaited(_controller.loadModels());
    }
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

  void _toggleVoiceInput() {
    if (_controller.voiceRecording) {
      unawaited(_controller.stopVoiceRecording());
    } else {
      FocusManager.instance.primaryFocus?.unfocus();
      unawaited(_startVoiceInput());
    }
  }

  Future<void> _startVoiceInput() async {
    try {
      final status = await _imageChannel.invokeMapMethod<Object?, Object?>('permissionStatus') ?? const {};
      if (status['microphone'] != true) {
        await _imageChannel.invokeMethod<bool>('requestPermission', {'permission': 'microphone'});
        if (!mounted) return;
        _showSnackBar('请在系统弹窗中允许麦克风权限，然后再次点击语音输入');
        return;
      }
    } on PlatformException {
      if (mounted) _showSnackBar('无法申请麦克风权限，请到系统设置中允许 Hermes 使用麦克风');
      return;
    } on MissingPluginException {
      if (mounted) _showSnackBar('当前平台不支持麦克风权限申请');
      return;
    }
    await _controller.startVoiceRecording();
  }

  void _handleEmptyRuntimeAction() {
    final phase = _controller.status.phase;
    if (phase == HermesRuntimePhase.running && _controller.status.connection == 'connected') {
      unawaited(_showMoreSheet());
      return;
    }
    if (phase == HermesRuntimePhase.installing || phase == HermesRuntimePhase.starting) return;
    unawaited(_controller.startRuntime());
  }

  void _rememberReplyMeta(Duration duration) {
    HermesChatMessage? lastAssistant;
    for (final message in _controller.messages.reversed) {
      if (message.role == HermesChatRole.assistant && message.text.trim().isNotEmpty) {
        lastAssistant = message;
        break;
      }
    }
    if (lastAssistant == null) return;
    final model = _controller.currentModelLabel.trim();
    final rate = _controller.tokensPerSecond;
    _replyMeta[lastAssistant.id] = _ReplyMeta(
      model: model.isEmpty ? null : model,
      duration: duration,
      tokensPerSecond: rate,
    );
    _entryWidgetCache.clear();
    if (_replyMeta.length > 200) {
      _replyMeta.remove(_replyMeta.keys.first);
    }
  }

  void _showSnackBar(String message) {
    if (!mounted) return;
    final scheme = Theme.of(context).colorScheme;
    final messenger = ScaffoldMessenger.of(context);
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(
      SnackBar(
        content: Text(message, style: TextStyle(color: scheme.onInverseSurface)),
        behavior: SnackBarBehavior.floating,
        backgroundColor: scheme.inverseSurface,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
        margin: const EdgeInsets.fromLTRB(16, 0, 16, 84),
      ),
    );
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
      _consumeDraft();
      _showSnackBar('命令请从命令面板运行，不需要手动输入 /');
      await showHermesCommandSheet(context, _controller, initialQuery: token);
      return;
    }
    final smartCanvas = ref.read(smartCanvasProvider) && shouldOfferSmartCanvas(text);
    final prompt = text.trim().isEmpty || !smartCanvas ? text : '$text\n\n$hermesCanvasPromptHint';
    final shown = smartCanvas && text.trim().isNotEmpty ? text : null;
    _forceFollowNextChange = true;
    if (_controller.turnRunning) {
      if (_controller.status.canonical == false) {
        _forceFollowNextChange = false;
        return;
      }
      _consumeDraft();
      await _controller.mergeMessage(prompt, display: shown);
      return;
    }
    _consumeDraft();
    await _controller.send(prompt, display: shown);
  }

  void _consumeDraft() {
    // 发送后软键盘可能仍在，只有再次编辑才应预备下一轮。
    _focusConsumed = true;
    if (_composer.text.isNotEmpty) _composer.clear();
    if (_editing) {
      _editing = false;
      _syncChatPet();
    }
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
        final pending = _controller.pendingImages.isNotEmpty ? _controller.pendingImages.last : null;
        if (pending != null) unawaited(_recordPendingUpload(pending, bytes));
      }
    } on PlatformException catch (failure) {
      if (mounted) _showSnackBar(failure.message ?? '选择图片失败，请重试');
    } on MissingPluginException {
      if (mounted) _showSnackBar('当前设备不支持选择图片');
    } catch (_) {
      if (mounted) _showSnackBar('选择图片失败，请重试');
    }
  }

  Future<ResourceRepository?> _ensureResources() async {
    final existing = _resources;
    if (existing != null) return existing;
    final future = _resourcesFuture ??= _openResources();
    return future;
  }

  Future<ResourceRepository?> _openResources() async {
    try {
      final repo = await ResourceRepository.open();
      if (!mounted) {
        repo.dispose();
        return null;
      }
      _resources = repo;
      _scheduleResourceSync();
      return repo;
    } catch (_) {
      _resourcesFuture = null;
      return null;
    }
  }

  Future<void> _recordPendingUpload(HermesPendingImage pending, Uint8List bytes) async {
    final repo = _resources ?? await _ensureResources();
    if (repo == null) return;
    try {
      final mime = pending.mime.isNotEmpty ? pending.mime : _guessImageMime(pending.name);
      final file = await repo.addFile(
        name: pending.name,
        mime: mime,
        bytes: bytes,
        sessionId: _controller.sessionId,
        messageId: pending.id,
      );
      if (!_controller.pendingImages.any((image) => image.id == pending.id)) {
        await repo.markFileSent(file.id, remotePath: 'hermes', sessionId: _controller.sessionId, messageId: pending.id);
      } else {
        _pendingFileResources[pending.id] = file.id;
      }
    } catch (_) {
      // Resource library recording is best-effort and must not block sending.
    }
  }

  static String _guessImageMime(String name) {
    final lower = name.toLowerCase();
    if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
    if (lower.endsWith('.gif')) return 'image/gif';
    if (lower.endsWith('.webp')) return 'image/webp';
    return 'image/png';
  }

  void _trackPendingUploads() {
    final repo = _resources;
    if (repo == null || _pendingFileResources.isEmpty) return;
    final pendingIds = _controller.pendingImages.map((image) => image.id).toSet();
    final sent = _pendingFileResources.keys.where((id) => !pendingIds.contains(id)).toList();
    for (final pendingId in sent) {
      final fileId = _pendingFileResources.remove(pendingId);
      if (fileId == null) continue;
      unawaited(
        repo
            .markFileSent(fileId, remotePath: 'hermes', sessionId: _controller.sessionId, messageId: pendingId)
            .catchError((_) {}),
      );
    }
  }

  void _scheduleResourceSync() {
    if (_resources == null) return;
    _resourceTimer?.cancel();
    _resourceTimer = Timer(const Duration(milliseconds: 600), () => unawaited(_syncResources()));
  }

  HermesSessionSummary? _summaryForSession(String sessionId) {
    for (final row in _controller.sessions) {
      if (row.id == sessionId || row.sessionId == sessionId || row.resolvedId == sessionId) return row;
    }
    return null;
  }

  static DateTime? _secondsToDate(double? seconds) {
    if (seconds == null || !seconds.isFinite || seconds <= 0) return null;
    return DateTime.fromMillisecondsSinceEpoch((seconds * 1000).round());
  }

  Future<void> _syncResources() async {
    final repo = _resources;
    if (repo == null) return;
    try {
      final now = DateTime.now();
      final sessionId = _controller.sessionId;
      final messages = _controller.messages;
      if (sessionId != null && messages.isNotEmpty) {
        final existing = repo.conversationById(sessionId);
        final summary = _summaryForSession(sessionId);
        final rawTitle = summary?.displayTitle.trim() ?? '';
        final title = rawTitle.isNotEmpty ? rawTitle : (existing?.title ?? _controller.provisionalTitle);
        final resourceMessages = <ResourceMessage>[
          for (final message in messages)
            ResourceMessage(
              id: '${message.id}',
              role: message.role.name,
              text: message.text,
              createdAt: message.createdAt,
              label: message.label,
            ),
        ];
        await repo.saveConversation(
          ResourceConversation(
            sessionId: sessionId,
            title: title.isEmpty ? '新会话' : title,
            createdAt: existing?.createdAt ?? messages.first.createdAt,
            updatedAt: now,
            messages: resourceMessages,
            model: summary?.model ?? existing?.model,
            pinned: summary?.pinned ?? existing?.pinned ?? false,
            remoteDeleted: false,
          ),
        );
      }

      final rows = _controller.sessions;
      if (rows.isEmpty) return;
      final signature = rows
          .map((r) => '${r.targetId}:${r.displayTitle}:${r.pinned}:${r.lastActiveAt}:${r.messageCount}')
          .join('|');
      if (signature == _lastSessionSyncSignature) return;
      _lastSessionSyncSignature = signature;
      for (final row in rows) {
        final id = row.targetId;
        if (id.isEmpty) continue;
        final existing = repo.conversationById(id);
        if (existing == null) {
          final updated = _secondsToDate(row.lastActiveAt) ?? _secondsToDate(row.startedAt) ?? now;
          await repo.saveConversation(
            ResourceConversation(
              sessionId: id,
              title: row.displayTitle.trim().isEmpty ? '未命名对话' : row.displayTitle.trim(),
              createdAt: _secondsToDate(row.startedAt) ?? updated,
              updatedAt: updated,
              messages: const [],
              model: row.model,
              pinned: row.pinned,
            ),
          );
        } else if (existing.pinned != row.pinned || (existing.messages.isEmpty && existing.title != row.displayTitle)) {
          await repo.saveConversation(
            existing.copyWith(
              title: existing.messages.isEmpty && row.displayTitle.trim().isNotEmpty
                  ? row.displayTitle.trim()
                  : existing.title,
              pinned: row.pinned,
              remoteDeleted: false,
            ),
          );
        }
      }
    } catch (_) {
      // Local resource recording is best-effort.
    }
  }

  Future<void> _openResourceLibrary() async {
    final repo = await _ensureResources();
    if (!mounted) return;
    if (repo == null) {
      _showSnackBar('资源库暂时不可用');
      return;
    }
    await _syncResources();
    if (!mounted) return;
    await Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => ResourceLibraryPage(repository: repo, onOpenConversation: _openConversationFromLibrary),
      ),
    );
  }

  Future<bool> _openConversationFromLibrary(String sessionId) async {
    if (_controller.turnRunning || _controller.sessionBusy) {
      _showSnackBar('当前有任务进行中，稍后再打开');
      return false;
    }
    final ok = await _controller.resumeSession(sessionId);
    if (ok && mounted) {
      Navigator.of(context).popUntil((route) => route.isFirst);
    }
    return ok;
  }

  static String? _formatReplyMeta(_ReplyMeta? meta) {
    if (meta == null) return null;
    final parts = <String>[];
    if (meta.model != null && meta.model!.isNotEmpty) parts.add(meta.model!);
    final seconds = meta.duration.inMilliseconds / 1000;
    parts.add('${seconds.toStringAsFixed(1)}s');
    final rate = meta.tokensPerSecond;
    if (rate != null && rate.isFinite && rate > 0) {
      parts.add('${rate.toStringAsFixed(1)} tok/s');
    }
    return parts.join(' · ');
  }

  void _copyMessage(HermesChatMessage message) {
    final text = message.text.trim();
    if (text.isEmpty) return;
    unawaited(Clipboard.setData(ClipboardData(text: text)));
    _showSnackBar('已复制');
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
    final colors = AppColors.of(context);
    return switch (status.phase) {
      HermesRuntimePhase.running when status.connection == 'connected' => colors.success,
      HermesRuntimePhase.installing || HermesRuntimePhase.starting => scheme.primary,
      HermesRuntimePhase.error => colors.danger,
      _ => scheme.onSurfaceVariant,
    };
  }

  // ── 「⋯」菜单：历史 / 模型 / 设置 / 命令 / 审批 / 运行时 / 手机操控 ─────
  Future<void> _showMoreSheet() async {
    final status = _controller.status;
    final running = status.phase == HermesRuntimePhase.running || status.phase == HermesRuntimePhase.starting;
    await showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      builder: (sheetContext) {
        void run(VoidCallback action) {
          Navigator.of(sheetContext).pop();
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (mounted) action();
          });
        }

        final statusColor = _statusColor(sheetContext, status);
        final scheme = Theme.of(sheetContext).colorScheme;
        return SafeArea(
          top: false,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(10, 0, 10, 14),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Consumer(
                  builder: (context, ref, _) {
                    final enabled = ref.watch(smartCanvasProvider);
                    return SwitchListTile(
                      contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 1),
                      secondary: Container(
                        width: 40,
                        height: 40,
                        decoration: BoxDecoration(
                          color: scheme.primaryContainer,
                          borderRadius: BorderRadius.circular(12),
                        ),
                        child: Icon(Icons.auto_awesome_rounded, size: 21, color: scheme.onPrimaryContainer),
                      ),
                      title: Text(
                        '智能画布',
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: scheme.onSurface),
                      ),
                      subtitle: Text(
                        '回答中生成可交互 HTML/SVG 图解',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
                      ),
                      value: enabled,
                      onChanged: (value) => unawaited(ref.read(smartCanvasProvider.notifier).setEnabled(value)),
                    );
                  },
                ),
                _SheetTile(
                  icon: Icons.phone_android_rounded,
                  title: '手机操控',
                  subtitle: '无障碍、截图与设备操作',
                  onTap: () => run(_openPhonePanel),
                ),
                _SheetTile(
                  icon: Icons.collections_bookmark_outlined,
                  title: '资源库',
                  subtitle: '本机保存的对话记录与上传文件',
                  onTap: () => run(() => unawaited(_openResourceLibrary())),
                ),
                _SheetTile(
                  icon: Icons.notifications_outlined,
                  title: '通知与实时活动',
                  subtitle: '状态栏通知、实时活动与提示音',
                  onTap: () => run(() => unawaited(_imageChannel.invokeMethod<void>('notificationSettings'))),
                ),
                _SheetTile(
                  icon: Icons.history_rounded,
                  title: '历史会话',
                  subtitle: '切换、置顶或删除会话',
                  onTap: () => run(() => unawaited(showHermesHistorySheet(context, _controller))),
                ),
                _SheetTile(
                  icon: Icons.memory_rounded,
                  title: '模型',
                  subtitle: _controller.currentModelLabel,
                  onTap: () => run(() => unawaited(showHermesModelSheet(context, _controller))),
                ),
                _SheetTile(
                  icon: Icons.shield_outlined,
                  title: '审批 · ${_controller.approvalModeLabel}',
                  subtitle: _controller.autoApproveActive ? '自动批准已开启' : '发送前确认敏感操作',
                  onTap: () => run(() => unawaited(showHermesSettingsSheet(context, _controller, initialTab: 2))),
                ),
                _SheetTile(
                  icon: running ? Icons.stop_circle_outlined : Icons.play_circle_outline_rounded,
                  title: running ? '停止 Hermes' : '启动 Hermes',
                  subtitle: _statusText(status),
                  subtitleColor: statusColor,
                  onTap: () => run(() => unawaited(running ? _controller.stopRuntime() : _controller.startRuntime())),
                ),
                _SheetTile(
                  icon: Icons.tune_rounded,
                  title: '设置',
                  subtitle: '连接、模型、授权、运行时',
                  onTap: () => run(() => unawaited(showHermesSettingsSheet(context, _controller))),
                ),
                _SheetTile(
                  icon: Icons.terminal_rounded,
                  title: '命令面板',
                  subtitle: '斜杠命令与快捷操作',
                  onTap: () => run(() => unawaited(showHermesCommandSheet(context, _controller))),
                ),
                _SheetTile(
                  icon: Icons.add_comment_outlined,
                  title: '新建会话',
                  subtitle: '清空当前会话上下文',
                  onTap: () => run(() => unawaited(_controller.runNewConversation())),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  void _openPhonePanel() {
    Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const _PhonePanelPage()));
  }

  void _openLive() {
    _composerFocus.unfocus();
    Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => _LivePage(live: widget.live)));
  }

  // ── 页面 ──────────────────────────────────────────────────────────
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final uiSettings = ref.watch(interfaceSettingsProvider);
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        backgroundColor: Colors.transparent,
        body: Stack(
          fit: StackFit.expand,
          children: [
            const AppBackdrop(child: SizedBox.expand()),
            SafeArea(
              child: LayoutBuilder(
                builder: (context, pageConstraints) {
                  final textScale = MediaQuery.textScalerOf(context).scale(1).clamp(1.0, 3.0).toDouble();
                  final compact = pageConstraints.maxHeight < 380.0 * textScale;
                  return Column(
                    children: [
                      // 顶栏和安装进度只跟随自身状态重建，不再拖着消息列表一起刷新。
                      ListenableBuilder(
                        listenable: Listenable.merge([_controller, _activity]),
                        builder: (context, _) => Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            _topBar(context, compact: compact),
                            if (_controller.status.phase == HermesRuntimePhase.installing)
                              _installProgress(context, _controller.status),
                          ],
                        ),
                      ),
                      Expanded(
                        child: LayoutBuilder(
                          builder: (context, constraints) => Column(
                            children: [
                              Expanded(
                                child: ListenableBuilder(
                                  listenable: Listenable.merge([_chatRevision, _activity]),
                                  builder: (context, _) => _buildChatBody(context, uiSettings),
                                ),
                              ),
                              ListenableBuilder(
                                listenable: _controller,
                                builder: (context, _) => _buildBottomArea(context, constraints),
                              ),
                            ],
                          ),
                        ),
                      ),
                      ListenableBuilder(
                        listenable: Listenable.merge([_controller, _composer, _composerFocus]),
                        builder: (context, _) {
                          final expanded = _composerFocus.hasFocus || _composer.text.trim().isNotEmpty;
                          final slashTyped = _composer.text.trimLeft().startsWith('/');
                          final busy = _controller.turnRunning || _controller.starting;
                          return Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              if (slashTyped) _slashHint(context),
                              _composerArea(context, expanded: expanded, busy: busy, compact: compact),
                            ],
                          );
                        },
                      ),
                    ],
                  );
                },
              ),
            ),
            _flight.layer(),
          ],
        ),
      ),
    );
  }

  Widget _installProgress(BuildContext context, HermesRuntimeStatus status) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(18, 0, 18, 4),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(2),
        child: LinearProgressIndicator(
          value: (status.installProgress ?? 0) / 100,
          minHeight: 3,
          backgroundColor: scheme.surfaceContainerHighest,
          color: scheme.primary,
        ),
      ),
    );
  }

  Widget _buildChatBody(BuildContext context, InterfaceSettings uiSettings) {
    if (!_inHeader) return _emptyState(context);
    final theme = Theme.of(context);
    final locale = Localizations.localeOf(context);
    if (!identical(theme, _entryCacheTheme) ||
        !identical(uiSettings, _entryCacheSettings) ||
        locale != _entryCacheLocale ||
        _controller.sessionId != _entryCacheSessionId) {
      _entryWidgetCache.clear();
      _entryCacheTheme = theme;
      _entryCacheSettings = uiSettings;
      _entryCacheLocale = locale;
      _entryCacheSessionId = _controller.sessionId;
    }
    final entries = _buildChatEntries(uiSettings);
    final indices = {for (var i = 0; i < entries.length; i++) ValueKey(entries[i].itemKey): i};
    return Column(
      children: [
        if (_controller.hasOlderMessages)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: TextButton(
              onPressed: _controller.loadingOlderMessages ? null : () => unawaited(_controller.loadOlderMessages()),
              child: Text(_controller.loadingOlderMessages ? '加载中…' : '加载更早消息'),
            ),
          ),
        Expanded(
          child: NotificationListener<ScrollNotification>(
            onNotification: (notification) {
              if ((notification is ScrollStartNotification && notification.dragDetails != null) ||
                  (notification is UserScrollNotification && notification.direction != ScrollDirection.idle)) {
                _cancelAutoScroll();
              }
              return false;
            },
            child: ListView.builder(
              controller: _scroll,
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 10),
              itemCount: entries.length,
              findChildIndexCallback: (key) => indices[key],
              itemBuilder: (context, index) {
                final entry = entries[index];
                return switch (entry) {
                  _PetEntry() => _turnPet(entry),
                  _ContentEntry() => _cachedEntry(context, entry, uiSettings),
                };
              },
            ),
          ),
        ),
      ],
    );
  }

  Widget _cachedEntry(BuildContext context, _ContentEntry entry, InterfaceSettings uiSettings) {
    final itemKey = entry.itemKey;
    final signature = _entrySignature(entry);
    final cached = _entryWidgetCache[itemKey];
    if (cached != null && cached.signature == signature) return cached.widget;
    final child = switch (entry) {
      _SummaryEntry() => _summaryRow(context, entry, uiSettings),
      _MessageEntry() => _message(
        context,
        entry.message,
        settings: uiSettings,
        overrideKey: entry.overrideKey,
        defaultExpanded: entry.defaultExpanded,
        hideReasoning: entry.hideReasoning,
      ),
    };
    // 每条消息独立重绘边界；未变化的条目直接复用 Widget，流式追加只重建最后一条。
    final widget = KeyedSubtree(
      key: ValueKey(itemKey),
      child: RepaintBoundary(child: child),
    );
    _entryWidgetCache[itemKey] = (signature: signature, widget: widget);
    return widget;
  }

  String _entrySignature(_ContentEntry entry) {
    final turn = _controller.turnRunning ? 1 : 0;
    return switch (entry) {
      _SummaryEntry e =>
        's:$turn:${e.key}:${e.label}:${e.expanded ? 1 : 0}:${e.running ? 1 : 0}:${e.toggleKey}:'
            '${e.steps.map((s) => '${s.isThought ? 't' : 'c'}:${s.active ? 1 : 0}:${s.running ? 1 : 0}:${s.failed ? 1 : 0}:${s.toolName ?? ''}').join('|')}',
      _MessageEntry e =>
        'm:$turn:${e.message.id}:${e.message.role.index}:${e.message.text.hashCode}:'
            '${e.message.reasoning.hashCode}:${e.message.running ? 1 : 0}:${e.message.failed ? 1 : 0}:'
            '${e.message.interrupted ? 1 : 0}:${e.message.queued ? 1 : 0}:${e.message.imageCount}:'
            '${e.message.toolName?.hashCode ?? 0}:${e.message.detail?.hashCode ?? 0}:'
            '${e.message.toolPreview?.hashCode ?? 0}:${e.message.label?.hashCode ?? 0}:'
            '${e.overrideKey ?? ''}:${e.defaultExpanded ? 1 : 0}:${e.hideReasoning ? 1 : 0}',
    };
  }

  Widget _buildBottomArea(BuildContext context, BoxConstraints constraints) {
    final hasError = _controller.error != null;
    final hasPrompts = _controller.pendingPrompts.isNotEmpty;
    final hasExtras = _controller.queuedPrompts.isNotEmpty || _controller.pendingImages.isNotEmpty;
    if (!hasError && !hasPrompts && !hasExtras) return const SizedBox.shrink();
    final maxHeight = constraints.maxHeight;
    return ConstrainedBox(
      constraints: BoxConstraints(maxHeight: maxHeight),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (hasError)
            Flexible(
              flex: 1,
              child: _bottomScroll(context, _buildErrorBanner(context)),
            ),
          if (hasPrompts)
            Flexible(
              flex: 9,
              child: _buildPendingPrompts(context),
            ),
          if (hasExtras)
            Flexible(
              flex: 6,
              child: _bottomScroll(context, _buildQueueAndImages(context)),
            ),
        ],
      ),
    );
  }

  Widget _bottomScroll(BuildContext context, Widget child) {
    return SizedBox(
      width: double.infinity,
      child: SingleChildScrollView(
        child: child,
      ),
    );
  }

  Widget _buildErrorBanner(BuildContext context) {
    final error = _controller.error;
    if (error == null) return const SizedBox.shrink();
    final scheme = Theme.of(context).colorScheme;
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.fromLTRB(16, 0, 16, 8),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
      decoration: BoxDecoration(
        color: scheme.errorContainer,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: scheme.error.withValues(alpha: 0.35)),
      ),
      child: Text(error, style: TextStyle(color: scheme.onErrorContainer, fontSize: 12.5)),
    );
  }

  Widget _buildPendingPrompts(BuildContext context) {
    final prompts = _controller.pendingPrompts;
    if (prompts.isEmpty) return const SizedBox.shrink();
    return LayoutBuilder(
      builder: (context, constraints) {
        final maxHeight = constraints.hasBoundedHeight
            ? constraints.maxHeight.clamp(0.0, 300.0).toDouble()
            : 300.0;
        final cards = <Widget>[
          for (final prompt in prompts)
            ConstrainedBox(
              constraints: BoxConstraints(maxHeight: maxHeight),
              child: HermesPromptCard(
                key: ValueKey('prompt-${prompt.key}'),
                controller: _controller,
                prompt: prompt,
              ),
            ),
        ];
        if (cards.length == 1) return cards.single;
        return ConstrainedBox(
          constraints: BoxConstraints(maxHeight: maxHeight),
          child: SingleChildScrollView(
            child: Column(children: cards),
          ),
        );
      },
    );
  }

  Widget _buildQueueAndImages(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final queued = _controller.queuedPrompts;
    final images = _controller.pendingImages;
    if (queued.isEmpty && images.isEmpty) return const SizedBox.shrink();
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (queued.isNotEmpty && !_controller.turnRunning)
          Padding(
            padding: const EdgeInsets.fromLTRB(14, 2, 14, 6),
            child: GlassSurface(
              tier: GlassTier.card,
              borderRadius: BorderRadius.circular(14),
              padding: const EdgeInsets.fromLTRB(12, 6, 6, 6),
              child: Row(
                children: [
                  Icon(Icons.error_outline_rounded, size: 17, color: scheme.error),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text('会话已中断，排队消息未执行', style: TextStyle(fontSize: 12.5, color: scheme.onSurface)),
                  ),
                  TextButton(
                    onPressed: _controller.sessionBusy || _controller.starting
                        ? null
                        : () => unawaited(_controller.runNewConversation()),
                    child: const Text('新建会话'),
                  ),
                ],
              ),
            ),
          ),
        if (queued.isNotEmpty)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 2, 16, 4),
            child: HermesQueuedPromptsStrip(controller: _controller),
          ),
        if (images.isNotEmpty)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 2, 16, 4),
            child: HermesPendingImagesStrip(controller: _controller),
          ),
      ],
    );
  }

  Widget _slashHint(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      margin: const EdgeInsets.fromLTRB(14, 2, 14, 6),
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
              unawaited(showHermesCommandSheet(context, _controller, initialQuery: token == '/' ? null : token));
            },
            child: const Text('打开命令面板'),
          ),
        ],
      ),
    );
  }

  Widget _turnPet(_PetEntry entry) {
    final state = entry.state;
    final child = Padding(
      padding: const EdgeInsets.only(top: 16, left: 2),
      child: Align(
        alignment: Alignment.centerLeft,
        child: TurnPetAvatar(
          mood: state.mood,
          toolName: state.toolName,
          toolSeed: state.toolSeed,
          celebrate: state.celebrate,
        ),
      ),
    );
    return KeyedSubtree(
      key: ValueKey(entry.itemKey),
      child: entry.exiting
          ? ExcludeSemantics(
              child: SizeTransition(
                sizeFactor: _fade,
                child: FadeTransition(
                  opacity: _fade,
                  child: TickerMode(enabled: false, child: child),
                ),
              ),
            )
          : child,
    );
  }

  Widget _topBar(BuildContext context, {bool compact = false}) {
    final scheme = Theme.of(context).colorScheme;
    final miniPet = _activity.value;
    return LayoutBuilder(
      builder: (context, constraints) {
        final narrow = constraints.maxWidth < 430;
        return Padding(
          padding: EdgeInsets.fromLTRB(narrow ? 10 : 14, compact ? 0 : 8, narrow ? 10 : 14, compact ? 0 : 6),
          child: Row(
            children: [
              _CircleButton(
                icon: Icons.history_rounded,
                tooltip: '历史会话',
                onTap: () => unawaited(showHermesHistorySheet(context, _controller)),
              ),
              SizedBox(width: narrow ? 8 : 12),
              if (_inHeader) ...[
                _flight.slot(
                  header: true,
                  child: MiniPetAvatar(
                    mood: miniPet.mood,
                    toolName: miniPet.toolName,
                    toolSeed: miniPet.toolSeed,
                    celebrate: miniPet.celebrate,
                  ),
                ),
                SizedBox(width: narrow ? 8 : 10),
              ],
              Expanded(
                child: Text(
                  'Hermes',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: AppType.wordmark(size: 23, color: scheme.onSurface)
                      .copyWith(height: compact ? 1.0 : 1.15, letterSpacing: 0.2),
                ),
              ),
              if (!narrow) ...[
                _CompactEmptyStateActions(
                  controller: _controller,
                  onRuntime: _handleEmptyRuntimeAction,
                  onModel: () => unawaited(showHermesModelSheet(context, _controller)),
                ),
                const SizedBox(width: 6),
              ],
              _LiveButton(onTap: _openLive),
              SizedBox(width: narrow ? 6 : 8),
              _CircleButton(icon: Icons.more_horiz_rounded, tooltip: '更多', onTap: () => unawaited(_showMoreSheet())),
            ],
          ),
        );
      },
    );
  }

  Widget _emptyState(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return LayoutBuilder(
      builder: (context, constraints) {
        // 相对旧版 148–184dp 整体放大 50% 到 222–276dp；窄屏按可用宽度收口，
        // 外层可滚动，避免被父约束缩回或裁剪。
        final sizeByHeight = (constraints.maxHeight * 0.48).clamp(222.0, 276.0).toDouble();
        final sizeByWidth = (constraints.maxWidth - 48).clamp(0.0, 276.0).toDouble();
        final petSize = sizeByHeight.clamp(0.0, sizeByWidth).toDouble();
        return SingleChildScrollView(
          physics: const ClampingScrollPhysics(),
          child: ConstrainedBox(
            constraints: BoxConstraints(minHeight: constraints.maxHeight),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(24, 4, 24, 16),
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  _flight.slot(
                    header: false,
                    child: SizedBox.square(
                      dimension: petSize,
                      child: PetView(controller: _pet),
                    ),
                  ),
                  const SizedBox(height: 14),
                  const FittedBox(
                    fit: BoxFit.scaleDown,
                    child: Text(
                      '今天想一起研究什么？',
                      maxLines: 1,
                      style: TextStyle(fontSize: 27, fontWeight: FontWeight.w800, height: 1.2, letterSpacing: -0.4),
                    ),
                  ),
                  const SizedBox(height: 10),
                  Text(
                    '问我一个问题，丢给我一个想法，或者让我带你在手机里逛逛。',
                    textAlign: TextAlign.center,
                    style: TextStyle(fontSize: 14.5, height: 1.6, color: scheme.onSurfaceVariant),
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _composerShell(
    BuildContext context, {
    required double radius,
    required bool focused,
    required Widget child,
    EdgeInsetsGeometry? padding,
  }) {
    final scheme = Theme.of(context).colorScheme;
    final surfaces = AppSurfaces.of(context);
    final style = surfaces.chrome.copyWith(
      hairline: focused ? scheme.primary.withValues(alpha: 0.5) : surfaces.chrome.hairline,
      hairlineWidth: focused ? 1.2 : surfaces.chrome.hairlineWidth,
    );
    return GlassSurface(
      tier: GlassTier.chrome,
      borderRadius: BorderRadius.circular(radius),
      padding: padding,
      style: style,
      child: child,
    );
  }

  Widget _composerArea(BuildContext context, {required bool expanded, required bool busy, bool compact = false}) {
    final scheme = Theme.of(context).colorScheme;
    final running = _controller.turnRunning;
    final hasContent = _composer.text.trim().isNotEmpty || _controller.pendingImages.isNotEmpty;
    final showStop = running && !hasContent;
    final canQueue =
        running &&
        hasContent &&
        _controller.status.canonical != false &&
        !_controller.sessionBusy &&
        !_controller.submittingPrompt;
    final canSubmit = hasContent && !_controller.submittingPrompt;
    final hint = running ? '排队消息……' : '和 Hermes 说点什么……';
    final canAttach = !(busy || _controller.commandRunning || _controller.sessionBusy);

    final field = TextField(
      key: _composerFieldKey,
      controller: _composer,
      focusNode: _composerFocus,
      minLines: 1,
      maxLines: expanded ? 5 : 1,
      textInputAction: expanded ? TextInputAction.newline : TextInputAction.send,
      onSubmitted: expanded ? null : (_) => unawaited(_send()),
      cursorColor: scheme.primary,
      style: TextStyle(fontSize: 16.5, color: scheme.onSurface, height: compact ? 0.95 : 1.3),
      decoration: InputDecoration(
        hintText: hint,
        hintMaxLines: 1,
        hintStyle: TextStyle(
          fontSize: 16.5,
          fontWeight: FontWeight.w400,
          color: scheme.onSurfaceVariant.withValues(alpha: 0.8),
        ),
        filled: false,
        isDense: true,
        border: InputBorder.none,
        enabledBorder: InputBorder.none,
        focusedBorder: InputBorder.none,
        contentPadding: EdgeInsets.zero,
      ),
    );

    final plus = _ComposerPlusButton(onTap: canAttach ? () => unawaited(_pickImages()) : null);
    final modelGlyph = _ModelGlyph(size: 20, color: scheme.primary, logoAsset: _modelProviderLogoAsset(_controller));

    if (!expanded) {
      return Padding(
        padding: EdgeInsets.fromLTRB(14, 0, 14, compact ? 2 : 10),
        child: _composerShell(
          context,
          radius: 28,
          focused: false,
          padding: const EdgeInsets.only(left: 6, right: 6),
          child: SizedBox(
            height: 56,
            child: Row(
              children: [
                plus,
                const SizedBox(width: 2),
                Expanded(child: field),
                modelGlyph,
                const SizedBox(width: 12),
                if (showStop)
                  _StopButton(size: 44, onTap: () => unawaited(_controller.stopTurn()))
                else
                  _MicButton(onTap: _toggleVoiceInput, active: _controller.voiceRecording),
              ],
            ),
          ),
        ),
      );
    }

    return Padding(
      padding: EdgeInsets.fromLTRB(14, 0, 14, compact ? 0 : 10),
      child: _composerShell(
        context,
        radius: 26,
        focused: _composerFocus.hasFocus,
        padding: compact ? const EdgeInsets.fromLTRB(16, 0, 8, 0) : const EdgeInsets.fromLTRB(18, 12, 10, 8),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            field,
            SizedBox(height: compact ? 0 : 2),
            Row(
              children: [
                plus,
                const SizedBox(width: 2),
                Expanded(
                  child: InkWell(
                    borderRadius: BorderRadius.circular(10),
                    onTap: () {
                      FocusManager.instance.primaryFocus?.unfocus();
                      unawaited(showHermesModelSheet(context, _controller));
                    },
                    child: Padding(
                      padding: EdgeInsets.symmetric(horizontal: 6, vertical: compact ? 3 : 9),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          modelGlyph,
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              _controller.currentModelLabel,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 13.5,
                                fontWeight: FontWeight.w500,
                                color: scheme.onSurfaceVariant,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
                IconButton(
                  tooltip: '语音输入',
                  onPressed: _toggleVoiceInput,
                  icon: Icon(
                    _controller.voiceRecording ? Icons.stop_circle_outlined : Icons.mic_none_rounded,
                    size: 23,
                    color: _controller.voiceRecording ? scheme.error : scheme.onSurfaceVariant,
                  ),
                  padding: EdgeInsets.zero,
                  constraints: const BoxConstraints(minWidth: 40, minHeight: 40),
                  visualDensity: VisualDensity.compact,
                ),
                const SizedBox(width: 4),
                if (showStop)
                  _StopButton(size: 40, onTap: () => unawaited(_controller.stopTurn()))
                else
                  _SendButton(
                    enabled: canSubmit,
                    queueing: canQueue,
                    onTap: canSubmit ? () => unawaited(_send()) : null,
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  String _overrideKey(String kind, HermesChatMessage message) => '${_controller.sessionId ?? ''}:$kind:${message.id}';

  void _setExpandedOverride(String key, bool value) {
    if (!mounted) return;
    _entryWidgetCache.clear();
    setState(() => _expandedOverrides[key] = value);
  }

  List<_ChatEntry> _buildChatEntries(InterfaceSettings settings) {
    final messages = _controller.messages;
    final entries = <_ChatEntry>[];
    final pet = _activity.value;
    final outgoing = _outgoing;
    void insertPets(int? afterUser) {
      if (outgoing != null && outgoing.afterUser == afterUser) {
        entries.add(_PetEntry(outgoing, exiting: true));
      }
      if (!pet.preview && pet.afterUser == afterUser) entries.add(_PetEntry(pet));
    }

    if (pet.afterUser == null || (outgoing != null && outgoing.afterUser == null)) {
      if (messages.any((m) => m.role == HermesChatRole.assistant || m.role == HermesChatRole.tool) ||
          _controller.turnRunning ||
          _controller.pendingPrompt != null) {
        insertPets(null);
      }
    }
    var i = 0;
    while (i < messages.length) {
      if (messages[i].role == HermesChatRole.user) {
        entries.add(_MessageEntry(messages[i]));
        if (!messages[i].queued) insertPets(messages[i].id);
        i++;
      }
      final start = i;
      while (i < messages.length && messages[i].role != HermesChatRole.user) {
        i++;
      }
      if (start == i) continue;
      final segment = messages.sublist(start, i);
      final isLastSegment = i == messages.length;
      final running = _controller.turnRunning && isLastSegment;

      final thoughtMessages = <HermesChatMessage>[];
      final toolMessages = <HermesChatMessage>[];
      final processMessages = <HermesChatMessage>[];
      for (final message in segment) {
        final isThought = message.role == HermesChatRole.assistant && message.reasoning.trim().isNotEmpty;
        final isTool = message.role == HermesChatRole.tool;
        if (isThought) thoughtMessages.add(message);
        if (isTool) toolMessages.add(message);
        if (isThought || isTool) processMessages.add(message);
      }
      final thoughtCount = thoughtMessages.length;
      final collapseCompleted = settings.collapseProcessOnTurnComplete && !running;
      final toolDefaultExpanded = settings.toolCardsExpandedByDefault && !collapseCompleted;
      final thoughtDefaults = <String, bool>{};
      for (var t = 0; t < thoughtMessages.length; t++) {
        final message = thoughtMessages[t];
        final active = running && message.text.isEmpty && identical(message, messages.last);
        thoughtDefaults[_overrideKey('t', message)] = defaultThinkingExpanded(
          ordinal: t + 1,
          count: thoughtCount,
          active: active,
          collapseByDefault: settings.thinkingCollapsedByDefault || collapseCompleted,
          batchSize: settings.autoCollapseThoughtBatch,
        );
      }

      final groupEnabled = settings.showTurnSummary && processMessages.isNotEmpty;
      final groupKey = groupEnabled ? _overrideKey('g', processMessages.first) : null;
      final groupExpanded = groupKey != null && (_expandedOverrides[groupKey] ?? false);
      if (groupEnabled) {
        final labelParts = <String>[];
        if (toolMessages.isNotEmpty) {
          labelParts.add('${toolMessages.length} ${toolMessages.length == 1 ? 'tool' : 'tools'}');
        }
        if (thoughtCount > 0) {
          labelParts.add('$thoughtCount ${thoughtCount == 1 ? 'thought' : 'thoughts'}');
        }
        final steps = <HermesProcessStep>[];
        for (final message in segment) {
          if (message.role == HermesChatRole.tool) {
            steps.add(
              HermesProcessStep.tool(toolName: message.toolName, running: message.running, failed: message.failed),
            );
          } else if (message.role == HermesChatRole.assistant && message.reasoning.trim().isNotEmpty) {
            final active = running && message.text.isEmpty && identical(message, messages.last);
            steps.add(HermesProcessStep.thought(active: active));
          }
        }
        final turnSeed = (start > 0 && messages[start - 1].role == HermesChatRole.user)
            ? messages[start - 1].id
            : messages[start].id;
        entries.add(
          _SummaryEntry(
            key: 'summary:$turnSeed:${messages[start].id}',
            label: labelParts.join(', '),
            expanded: groupExpanded,
            toggleKey: groupKey!,
            steps: steps,
            running: running,
          ),
        );
      }

      for (final message in segment) {
        final isThought = message.role == HermesChatRole.assistant && message.reasoning.trim().isNotEmpty;
        if (isThought) {
          if (groupEnabled && !groupExpanded) {
            // 思考面板收进摘要行后，若同一条消息还带最终正文或中断标记，只隐藏思考部分。
            if (message.text.isNotEmpty || message.interrupted) {
              entries.add(_MessageEntry(message, hideReasoning: true));
            }
            continue;
          }
          final key = _overrideKey('t', message);
          entries.add(_MessageEntry(message, overrideKey: key, defaultExpanded: thoughtDefaults[key] ?? false));
        } else if (message.role == HermesChatRole.tool) {
          if (groupEnabled && !groupExpanded) continue;
          entries.add(
            _MessageEntry(message, overrideKey: _overrideKey('c', message), defaultExpanded: toolDefaultExpanded),
          );
        } else {
          entries.add(_MessageEntry(message));
        }
      }
    }
    if (pet.preview) entries.add(_PetEntry(pet));
    return entries;
  }

  Widget _summaryRow(BuildContext context, _SummaryEntry entry, InterfaceSettings settings) {
    final dense = settings.messageDensity == MessageDensity.compact;
    return Padding(
      padding: EdgeInsets.only(left: 4, right: 18, top: dense ? 4 : 8, bottom: dense ? 2 : 4),
      child: Align(
        alignment: Alignment.centerLeft,
        child: HermesProcessSummary(
          steps: entry.steps,
          label: entry.label,
          expanded: entry.expanded,
          running: entry.running,
          onToggle: () => _setExpandedOverride(entry.toggleKey, !entry.expanded),
        ),
      ),
    );
  }

  Widget _message(
    BuildContext context,
    HermesChatMessage message, {
    required InterfaceSettings settings,
    String? overrideKey,
    bool defaultExpanded = false,
    bool hideReasoning = false,
  }) {
    final scheme = Theme.of(context).colorScheme;
    final surfaces = AppSurfaces.of(context);
    final colors = AppColors.of(context);
    final locale = Localizations.localeOf(context);
    final textScale = settings.messageTextScale.factor;
    final dense = settings.messageDensity == MessageDensity.compact;
    switch (message.role) {
      case HermesChatRole.user:
        final hasText = message.text.trim().isNotEmpty;
        final hasImages = message.imageRefs.isNotEmpty;
        final showImageBadge = message.imageCount > 0 && !hasImages;
        final hasBadges = showImageBadge || message.queued;
        return Align(
          alignment: Alignment.centerRight,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              Container(
                margin: EdgeInsets.only(top: dense ? 6 : 10, left: 44),
                padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
                decoration: BoxDecoration(color: surfaces.userBubble, borderRadius: BorderRadius.circular(22)),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (hasImages) _userMessageImages(context, message.imageRefs),
                    if (hasImages && (hasText || hasBadges)) const SizedBox(height: 8),
                    if (hasBadges)
                      Wrap(
                        spacing: 4,
                        runSpacing: 4,
                        alignment: WrapAlignment.end,
                        children: [
                          if (showImageBadge)
                            _userBadge(
                              Icons.image_outlined,
                              message.imageCount == 1 ? '图片' : '图片 × ${message.imageCount}',
                              surfaces.onUserBubble,
                            ),
                          if (message.queued) _userBadge(Icons.schedule_send_rounded, '排队中', surfaces.onUserBubble),
                        ],
                      ),
                    if (hasBadges && hasText) const SizedBox(height: 6),
                    if (hasText)
                      SelectableText(
                        message.text,
                        style: TextStyle(fontSize: 16.5 * textScale, height: 1.4, color: surfaces.onUserBubble),
                      ),
                  ],
                ),
              ),
              if (hasText && settings.showMessageMeta)
                Padding(
                  padding: const EdgeInsets.only(top: 7, right: 2),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      InkWell(
                        borderRadius: BorderRadius.circular(8),
                        onTap: () => _copyMessage(message),
                        child: Padding(
                          padding: const EdgeInsets.all(4),
                          child: Icon(Icons.content_copy_rounded, size: 15, color: colors.textTertiary),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Text(
                        formatHermesTimestamp(message.createdAt, locale),
                        style: TextStyle(fontSize: 12.5, color: colors.textTertiary, letterSpacing: 0.1),
                      ),
                    ],
                  ),
                ),
            ],
          ),
        );
      case HermesChatRole.assistant:
        final hasReasoning = !hideReasoning && message.reasoning.trim().isNotEmpty;
        if (!hasReasoning && message.text.isEmpty && !message.interrupted) return const SizedBox.shrink();
        final activeReasoning =
            hasReasoning &&
            _controller.turnRunning &&
            message.text.isEmpty &&
            _controller.messages.isNotEmpty &&
            identical(message, _controller.messages.last);
        final footer = settings.showReplyFooter ? _formatReplyMeta(_replyMeta[message.id]) : null;
        return Padding(
          padding: EdgeInsets.only(top: dense ? 8 : 14, right: 18, left: 2),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              if (hasReasoning)
                Padding(
                  padding: EdgeInsets.only(bottom: message.text.isNotEmpty ? (dense ? 6 : 10) : 0),
                  child: activeReasoning && settings.showThinkingTiming
                      ? ValueListenableBuilder<Duration>(
                          valueListenable: _turnElapsed,
                          builder: (context, elapsed, _) => HermesThinkingPanel(
                            key: ValueKey('thinking-${message.id}'),
                            text: message.reasoning,
                            active: activeReasoning,
                            elapsed: elapsed,
                            tokensPerSecond: settings.showThinkingRate ? _controller.tokensPerSecond : null,
                            initiallyExpanded: defaultExpanded,
                            showPreview: settings.showCollapsedPreview,
                            expanded: overrideKey == null ? null : (_expandedOverrides[overrideKey] ?? defaultExpanded),
                            onExpandedChanged: overrideKey == null
                                ? null
                                : (value) => _setExpandedOverride(overrideKey, value),
                          ),
                        )
                      : HermesThinkingPanel(
                          key: ValueKey('thinking-${message.id}'),
                          text: message.reasoning,
                          active: activeReasoning,
                          elapsed: null,
                          tokensPerSecond: activeReasoning && settings.showThinkingRate
                              ? _controller.tokensPerSecond
                              : null,
                          initiallyExpanded: defaultExpanded,
                          showPreview: settings.showCollapsedPreview,
                          expanded: overrideKey == null ? null : (_expandedOverrides[overrideKey] ?? defaultExpanded),
                          onExpandedChanged: overrideKey == null
                              ? null
                              : (value) => _setExpandedOverride(overrideKey, value),
                        ),
                ),
              if (message.text.isNotEmpty)
                HermesRichMessage(
                  message.text,
                  style: TextStyle(fontSize: 15.5 * textScale, height: 1.6, color: scheme.onSurface),
                  wrapCodeBlocks: settings.codeBlockWrap,
                  showCodeLineNumbers: settings.showCodeLineNumbers,
                ),
              if (message.interrupted)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text('已中断', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
                ),
              if (footer != null)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Text(
                    footer,
                    style: TextStyle(
                      fontSize: 11.5,
                      height: 1.3,
                      color: colors.textTertiary,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ),
            ],
          ),
        );
      case HermesChatRole.tool:
        return Padding(
          padding: EdgeInsets.only(left: 2, right: 18, top: dense ? 4 : 8, bottom: dense ? 0 : 2),
          child: HermesToolCard(
            key: ValueKey('tool-${message.id}'),
            toolName: message.toolName ?? 'tool',
            detail: message.detail,
            preview: message.toolPreview,
            running: message.running,
            failed: message.failed,
            showPreview: settings.showCollapsedPreview,
            expanded: overrideKey == null ? null : (_expandedOverrides[overrideKey] ?? defaultExpanded),
            onExpandedChanged: overrideKey == null ? null : (value) => _setExpandedOverride(overrideKey, value),
          ),
        );
      case HermesChatRole.command:
        return GlassSurface(
          tier: GlassTier.card,
          borderRadius: BorderRadius.circular(16),
          padding: const EdgeInsets.all(12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.terminal_rounded, size: 17, color: scheme.primary),
                  const SizedBox(width: 8),
                  Text(
                    message.label ?? '命令结果',
                    style: TextStyle(fontWeight: FontWeight.w600, fontSize: 13, color: scheme.onSurface),
                  ),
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
          decoration: BoxDecoration(
            color: colors.dangerContainer,
            borderRadius: BorderRadius.circular(14),
            border: Border.all(color: colors.danger.withValues(alpha: 0.35)),
          ),
          child: Text(message.text, style: TextStyle(color: colors.onDangerContainer, fontSize: 13)),
        );
      case HermesChatRole.notice:
        return Padding(
          padding: const EdgeInsets.only(top: 10),
          child: Center(
            child: Text(
              message.text,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12, color: colors.textTertiary),
            ),
          ),
        );
    }
  }

  Widget _userMessageImages(BuildContext context, List<String> refs) {
    final images = refs.take(HermesChatController.maxPendingImages).toList(growable: false);
    if (images.length == 1) {
      return ConstrainedBox(
        key: const ValueKey('user-message-image-single'),
        constraints: const BoxConstraints(maxWidth: 220, maxHeight: 220),
        child: HermesMediaImage(images.first, fit: BoxFit.contain, alt: '用户发送的图片'),
      );
    }
    const tile = 96.0;
    const gap = 6.0;
    return SizedBox(
      key: const ValueKey('user-message-image-grid'),
      width: tile * 2 + gap,
      child: Wrap(
        spacing: gap,
        runSpacing: gap,
        alignment: WrapAlignment.end,
        children: [
          for (var i = 0; i < images.length; i++)
            SizedBox(
              key: ValueKey('user-message-image-$i'),
              width: tile,
              height: tile,
              child: ClipRRect(
                borderRadius: BorderRadius.circular(12),
                child: HermesMediaImage(images[i], fit: BoxFit.cover, alt: '用户发送的图片 ${i + 1}'),
              ),
            ),
        ],
      ),
    );
  }

  Widget _userBadge(IconData icon, String label, Color foreground) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(color: foreground.withValues(alpha: 0.12), borderRadius: BorderRadius.circular(10)),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(icon, size: 14, color: foreground),
          const SizedBox(width: 4),
          Text(label, style: TextStyle(fontSize: 12, color: foreground)),
        ],
      ),
    );
  }
}

class _ReplyMeta {
  const _ReplyMeta({required this.model, required this.duration, required this.tokensPerSecond});

  final String? model;
  final Duration duration;
  final double? tokensPerSecond;
}

sealed class _ChatEntry {
  const _ChatEntry();
  String get itemKey;
}

class _PetEntry extends _ChatEntry {
  const _PetEntry(this.state, {this.exiting = false});
  final ChatPetState state;
  final bool exiting;

  @override
  String get itemKey => exiting ? 'pet:outgoing' : 'pet:current';
}

sealed class _ContentEntry extends _ChatEntry {
  const _ContentEntry();
}

class _MessageEntry extends _ContentEntry {
  const _MessageEntry(this.message, {this.overrideKey, this.defaultExpanded = false, this.hideReasoning = false});

  final HermesChatMessage message;
  @override
  String get itemKey => 'message:${message.id}';
  final String? overrideKey;
  final bool defaultExpanded;
  final bool hideReasoning;
}

class _SummaryEntry extends _ContentEntry {
  const _SummaryEntry({
    required this.key,
    required this.label,
    required this.expanded,
    required this.toggleKey,
    required this.steps,
    required this.running,
  });

  final String key;
  @override
  String get itemKey => 'summary:$key';
  final String label;
  final bool expanded;
  final String toggleKey;
  final List<HermesProcessStep> steps;
  final bool running;
}

// ═══════════════════════════════════════════════════════════════════════
// 主页小部件
// ═══════════════════════════════════════════════════════════════════════

class _CircleButton extends StatelessWidget {
  const _CircleButton({required this.icon, required this.tooltip, required this.onTap});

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
          child: SizedBox(width: 44, height: 44, child: Icon(icon, size: 21, color: scheme.onSurfaceVariant)),
        ),
      ),
    );
  }
}

/// 顶栏的独立 Live 入口：莱茵橙四柱声波 + “Live” 玻璃胶囊。
class _LiveButton extends StatelessWidget {
  const _LiveButton({required this.onTap});

  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: 'Live 语音',
      child: Semantics(
        button: true,
        label: 'Live 语音',
        child: GlassSurface(
          tier: GlassTier.pill,
          borderRadius: BorderRadius.circular(20),
          onTap: onTap,
          padding: const EdgeInsets.symmetric(horizontal: 13),
          child: SizedBox(
            height: 40,
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                _LiveWaveform(size: 18, color: scheme.primary),
                const SizedBox(width: 7),
                Text(
                  'Live',
                  style: TextStyle(
                    fontSize: 14.5,
                    fontWeight: FontWeight.w600,
                    letterSpacing: 0.2,
                    height: 1.1,
                    color: scheme.onSurface,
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

class _LiveWaveform extends StatelessWidget {
  const _LiveWaveform({required this.size, required this.color});

  final double size;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: size,
      height: size,
      child: CustomPaint(painter: _LiveWaveformPainter(color: color)),
    );
  }
}

class _LiveWaveformPainter extends CustomPainter {
  const _LiveWaveformPainter({required this.color});

  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    const heights = [0.42, 0.72, 1.0, 0.62];
    final gap = size.width * 0.14;
    final barWidth = (size.width - gap * (heights.length - 1)) / heights.length;
    final paint = Paint()..color = color;
    final cy = size.height / 2;
    for (var i = 0; i < heights.length; i++) {
      final h = size.height * heights[i];
      final left = i * (barWidth + gap);
      final rect = RRect.fromRectAndRadius(Rect.fromLTWH(left, cy - h / 2, barWidth, h), Radius.circular(barWidth / 2));
      canvas.drawRRect(rect, paint);
    }
  }

  @override
  bool shouldRepaint(_LiveWaveformPainter oldDelegate) => oldDelegate.color != color;
}

/// 独立语音页与助理共用当前通话，最后一个界面退出时挂断。
class _LivePage extends StatefulWidget {
  const _LivePage({required this.live});
  final LiveBinding live;

  @override
  State<_LivePage> createState() => _LivePageState();
}

class _LivePageState extends State<_LivePage> {
  late final PetController _livePet;
  PetMood? _lastLiveMood;
  PetMood? _lastExpression;
  String _lastCaption = '';

  @override
  void initState() {
    super.initState();
    _livePet = PetController();
    widget.live.attach();
    widget.live.addListener(_syncLivePet);
    _syncLivePet();
  }

  @override
  void dispose() {
    widget.live.removeListener(_syncLivePet);
    widget.live.detach();
    _livePet.dispose();
    super.dispose();
  }

  void _syncLivePet() {
    final state = widget.live.state;
    final next = widget.live.error != null ? PetMood.alert : livePetMood(state);
    final previous = _lastLiveMood;
    if (previous != next) {
      _lastLiveMood = next;
      _lastExpression = null;
      _lastCaption = '';
      _livePet.setAmbient(next);
      if (next == PetMood.idle && previous != null && previous != PetMood.alert) {
        _livePet.flashMood(PetMood.goodbye, 3.3);
      } else if (next == PetMood.listening) {
        if (previous == PetMood.speaking) {
          _livePet.flashMood(PetMood.completed, 0.7);
        } else if (previous == PetMood.idle || previous == PetMood.loading) {
          _livePet.flashMood(PetMood.wake, 0.9);
        }
      }
    }
    if (next == PetMood.speaking && state.caption != _lastCaption) {
      _lastCaption = state.caption;
      final expression = liveCaptionMood(state.caption);
      if (expression != null && expression != _lastExpression) _livePet.flashMood(expression, 1.2);
      _lastExpression = expression;
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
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
                      _CircleButton(
                        icon: Icons.arrow_back_rounded,
                        tooltip: '返回',
                        onTap: () => Navigator.of(context).maybePop(),
                      ),
                      const SizedBox(width: 14),
                      Expanded(
                        child: Text(
                          'Live',
                          style: AppType.wordmark(
                            size: 23,
                            color: scheme.onSurface,
                          ).copyWith(height: 1.15, letterSpacing: 0.2),
                        ),
                      ),
                      IconButton(
                        key: const ValueKey('live-settings'),
                        tooltip: 'Live 设置',
                        icon: const Icon(Icons.tune_rounded),
                        onPressed: () =>
                            Navigator.of(context)
                                .push(MaterialPageRoute<void>(builder: (_) => LiveSettingsPage(live: widget.live))),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: ListenableBuilder(
                    listenable: widget.live,
                    builder: (context, _) => Stack(
                      children: [
                        const Positioned.fill(child: _LiveAmbientDecoration()),
                        Center(
                          child: SingleChildScrollView(
                            padding: const EdgeInsets.fromLTRB(28, 18, 28, 28),
                            child: GlassSurface(
                              tier: GlassTier.card,
                              borderRadius: BorderRadius.circular(30),
                              padding: const EdgeInsets.fromLTRB(24, 30, 24, 26),
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  SizedBox(
                                    key: const ValueKey('live-mascot'),
                                    width: 190,
                                    height: 190,
                                    child: Stack(
                                      alignment: Alignment.center,
                                      children: [
                                        _LiveMascotGlow(active: widget.live.state.active),
                                        SizedBox.square(
                                          dimension: 172,
                                          child: PetView(controller: _livePet, semanticLabel: 'Hermes Live 智能体'),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(height: 10),
                                  Text(
                                    'Live 语音',
                                    textAlign: TextAlign.center,
                                    style: TextStyle(
                                      fontSize: 22,
                                      fontWeight: FontWeight.w700,
                                      height: 1.25,
                                      color: scheme.onSurface,
                                    ),
                                  ),
                                  const SizedBox(height: 14),
                                  LiveControls(live: widget.live, standalone: true),
                                  ListenableBuilder(
                                    listenable: widget.live.chat,
                                    builder: (context, _) => Column(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        for (final prompt in widget.live.chat.pendingPrompts)
                                          HermesPromptCard(
                                            key: ValueKey(prompt.key),
                                            controller: widget.live.chat,
                                            prompt: prompt,
                                          ),
                                      ],
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ],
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

class _LiveAmbientDecoration extends StatelessWidget {
  const _LiveAmbientDecoration();

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return IgnorePointer(
      child: CustomPaint(painter: _LiveAmbientPainter(color: scheme.primary.withValues(alpha: 0.12))),
    );
  }
}

class _LiveAmbientPainter extends CustomPainter {
  const _LiveAmbientPainter({required this.color});

  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height * 0.42);
    final radius = size.shortestSide * 0.32;
    final glow = Paint()
      ..shader = RadialGradient(colors: [color.withValues(alpha: 0.5), color.withValues(alpha: 0)])
          .createShader(Rect.fromCircle(center: center, radius: radius));
    canvas.drawCircle(center, radius, glow);

    final line = Paint()
      ..color = color
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1;
    final path = Path()
      ..moveTo(size.width * 0.08, size.height * 0.34)
      ..quadraticBezierTo(size.width * 0.28, size.height * 0.19, size.width * 0.42, size.height * 0.23)
      ..moveTo(size.width * 0.58, size.height * 0.23)
      ..quadraticBezierTo(size.width * 0.72, size.height * 0.19, size.width * 0.92, size.height * 0.34)
      ..moveTo(size.width * 0.12, size.height * 0.62)
      ..quadraticBezierTo(size.width * 0.3, size.height * 0.76, size.width * 0.43, size.height * 0.71)
      ..moveTo(size.width * 0.57, size.height * 0.71)
      ..quadraticBezierTo(size.width * 0.7, size.height * 0.76, size.width * 0.88, size.height * 0.62);
    canvas.drawPath(path, line);
  }

  @override
  bool shouldRepaint(_LiveAmbientPainter oldDelegate) => oldDelegate.color != color;
}

class _LiveMascotGlow extends StatelessWidget {
  const _LiveMascotGlow({required this.active});

  final bool active;

  @override
  Widget build(BuildContext context) {
    final glow = Theme.of(context).brightness == Brightness.dark ? const Color(0xff96a6ff) : const Color(0xff303ee8);
    return AnimatedContainer(
      duration: const Duration(milliseconds: 500),
      curve: Curves.easeOut,
      width: active ? 172 : 156,
      height: active ? 172 : 156,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: glow.withValues(alpha: active ? 0.07 : 0.045),
        border: Border.all(color: glow.withValues(alpha: active ? 0.2 : 0.1)),
        boxShadow: [
          BoxShadow(
            color: glow.withValues(alpha: active ? 0.18 : 0.1),
            blurRadius: active ? 26 : 18,
            spreadRadius: active ? 5 : 2,
          ),
        ],
      ),
    );
  }
}

class _ComposerPlusButton extends StatelessWidget {
  const _ComposerPlusButton({required this.onTap});

  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return IconButton(
      tooltip: '上传图片',
      onPressed: onTap,
      icon: Icon(Icons.add_rounded, size: 25, color: scheme.onSurfaceVariant),
      padding: EdgeInsets.zero,
      constraints: const BoxConstraints(minWidth: 42, minHeight: 42),
      visualDensity: VisualDensity.compact,
    );
  }
}

class _MicButton extends StatelessWidget {
  const _MicButton({required this.onTap, this.active = false});

  final VoidCallback onTap;
  final bool active;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Semantics(
      button: true,
      label: '语音输入',
      child: Material(
        color: active ? scheme.errorContainer : scheme.primaryContainer,
        shape: const CircleBorder(),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: SizedBox(
            width: 44,
            height: 44,
            child: Icon(
              active ? Icons.stop_circle_outlined : Icons.mic_none_rounded,
              size: 22,
              color: active ? scheme.onErrorContainer : scheme.onPrimaryContainer,
            ),
          ),
        ),
      ),
    );
  }
}

class _StopButton extends StatelessWidget {
  const _StopButton({required this.size, required this.onTap});

  final double size;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    return Semantics(
      button: true,
      label: '停止生成',
      child: Material(
        color: scheme.errorContainer,
        shape: CircleBorder(side: BorderSide(color: colors.danger.withValues(alpha: 0.35))),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: SizedBox(
            width: size,
            height: size,
            child: Center(
              child: Container(
                width: size * 0.28,
                height: size * 0.28,
                decoration: BoxDecoration(color: colors.danger, borderRadius: BorderRadius.circular(size * 0.07)),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _SendButton extends StatelessWidget {
  const _SendButton({required this.enabled, required this.queueing, required this.onTap});

  final bool enabled;
  final bool queueing;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final colors = AppColors.of(context);
    return Semantics(
      button: true,
      enabled: enabled,
      label: queueing ? '排队发送' : '发送',
      child: Material(
        color: enabled ? scheme.primary : scheme.surfaceContainerHighest,
        shape: const CircleBorder(),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: SizedBox(
            width: 40,
            height: 40,
            child: Icon(Icons.arrow_upward_rounded, size: 21, color: enabled ? scheme.onPrimary : colors.textDisabled),
          ),
        ),
      ),
    );
  }
}

/// 输入条里的小鲸鱼模型标记，用当前主题的主色绘制。
class _ModelGlyph extends StatelessWidget {
  const _ModelGlyph({required this.size, required this.color, this.logoAsset});

  final double size;
  final Color color;
  final String? logoAsset;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: size,
      height: size,
      child: logoAsset == null
          ? Icon(Icons.auto_awesome_rounded, size: size, color: color)
          : _ModelBrandLogo(asset: logoAsset!),
    );
  }
}

class _ModelBrandLogo extends StatelessWidget {
  const _ModelBrandLogo({required this.asset});

  final String asset;

  @override
  Widget build(BuildContext context) {
    final child = asset.endsWith('.svg')
        ? SvgPicture.asset(asset, fit: BoxFit.contain)
        : Image.asset(asset, fit: BoxFit.contain);

    // These official marks are dark/blue on transparent backgrounds. A small
    // white tile preserves their real colors and keeps them legible on the
    // dark glass UI without redrawing or recoloring the vendor artwork.
    if (asset.endsWith('/kimi.png') || asset.endsWith('/zai.png') || asset.endsWith('/qwen.png')) {
      return DecoratedBox(
        decoration: BoxDecoration(color: Colors.white, borderRadius: BorderRadius.circular(4)),
        child: Padding(padding: const EdgeInsets.all(1), child: child),
      );
    }
    return child;
  }
}

class _CompactEmptyStateActions extends StatelessWidget {
  const _CompactEmptyStateActions({required this.controller, required this.onRuntime, required this.onModel});

  final HermesChatController controller;
  final VoidCallback onRuntime;
  final VoidCallback onModel;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final status = controller.status;
    final statusColor = switch (status.phase) {
      HermesRuntimePhase.running when status.connection == 'connected' => AppColors.of(context).success,
      HermesRuntimePhase.error => AppColors.of(context).danger,
      HermesRuntimePhase.starting || HermesRuntimePhase.installing => scheme.primary,
      _ => scheme.onSurfaceVariant,
    };
    final statusText = switch (status.phase) {
      HermesRuntimePhase.notInstalled => 'Hermes 未安装',
      HermesRuntimePhase.installing => '正在安装 Hermes',
      HermesRuntimePhase.starting => '正在启动 Hermes',
      HermesRuntimePhase.running when status.connection == 'connected' => 'Hermes 已连接',
      HermesRuntimePhase.running => 'Hermes 连接中',
      HermesRuntimePhase.stopping => '正在停止 Hermes',
      HermesRuntimePhase.stopped => 'Hermes 已停止',
      HermesRuntimePhase.error => 'Hermes 启动失败',
    };
    final statusIcon = switch (status.phase) {
      HermesRuntimePhase.running when status.connection == 'connected' => Icons.check_circle_outline_rounded,
      HermesRuntimePhase.error => Icons.error_outline_rounded,
      HermesRuntimePhase.notInstalled || HermesRuntimePhase.stopped => Icons.power_settings_new_rounded,
      _ => Icons.sync_rounded,
    };
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        _CornerAction(icon: statusIcon, tooltip: statusText, color: statusColor, onTap: onRuntime),
        const SizedBox(width: 2),
        _CornerAction(
          logoAsset: _modelProviderLogoAsset(controller),
          icon: Icons.memory_rounded,
          tooltip: controller.currentModelLabel,
          color: scheme.onSurfaceVariant,
          onTap: onModel,
        ),
      ],
    );
  }
}

class _CornerAction extends StatelessWidget {
  const _CornerAction({
    required this.icon,
    required this.tooltip,
    required this.color,
    required this.onTap,
    this.logoAsset,
  });

  final IconData icon;
  final String? logoAsset;
  final String tooltip;
  final Color color;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: Semantics(
        button: true,
        label: tooltip,
        child: Material(
          color: scheme.surfaceContainerHighest.withValues(alpha: 0.55),
          shape: const CircleBorder(),
          child: InkWell(
            onTap: onTap,
            customBorder: const CircleBorder(),
            child: SizedBox(
              width: 30,
              height: 30,
              child: logoAsset == null
                  ? Icon(icon, size: 17, color: color)
                  : Padding(
                      padding: const EdgeInsets.all(6),
                      child: _ModelBrandLogo(asset: logoAsset!),
                    ),
            ),
          ),
        ),
      ),
    );
  }
}

String? _modelProviderLogoAsset(HermesChatController controller) {
  final provider = controller.currentProvider;
  final model = controller.currentModel;

  // The gateway can report `auto` for the session while the authoritative
  // provider row already identifies the selected vendor. Include that row so
  // the two compact icons do not fall back to the whale/gear during automatic
  // routing or immediately after a model switch.
  final currentSlug = provider?.trim().toLowerCase() ?? '';
  final explicitRow = currentSlug.isNotEmpty && currentSlug != 'auto' && currentSlug != 'unknown'
      ? controller.modelProviders.where((row) => row.slug.trim().toLowerCase() == currentSlug).firstOrNull
      : null;
  final currentRow = controller.modelProviders.where((row) => row.isCurrent).firstOrNull;
  final row = explicitRow ?? currentRow ?? _modelProviderRowForModel(controller.modelProviders, model);
  return hermesModelProviderLogoAsset(
    provider: provider,
    model: model,
    providerLabel: row == null ? null : '${row.slug} ${row.name} ${row.source ?? ''}',
  );
}

HermesModelProvider? _modelProviderRowForModel(List<HermesModelProvider> rows, String? model) {
  final wanted = _modelNameVariants(model);
  if (wanted.isEmpty) return null;
  for (final row in rows) {
    for (final candidate in row.models) {
      final candidateVariants = _modelNameVariants(candidate);
      if (candidateVariants.any(wanted.contains)) return row;
    }
  }
  return null;
}

Set<String> _modelNameVariants(String? value) {
  final normalized = (value ?? '').trim().toLowerCase();
  if (normalized.isEmpty) return const {};
  final slash = normalized.indexOf('/');
  final bare = slash >= 0 ? normalized.substring(slash + 1) : normalized;
  return {normalized, bare};
}

String? hermesModelProviderLogoAsset({String? provider, String? model, String? providerLabel}) {
  final normalizedProvider = (provider ?? '').trim().toLowerCase();
  final normalizedModel = (model ?? '').trim().toLowerCase();
  final source = '$normalizedProvider $normalizedModel ${(providerLabel ?? '').trim().toLowerCase()}';
  final bareModel = normalizedModel.contains('/')
      ? normalizedModel.substring(normalizedModel.lastIndexOf('/') + 1)
      : normalizedModel;
  if (_containsAny(source, const ['deepseek'])) return 'assets/model_logos/deepseek.svg';
  if (_containsAny(source, const ['openai', 'gpt-', 'chatgpt', 'o1-', 'o3-', 'o4-']) ||
      const {'o1', 'o3', 'o4'}.contains(bareModel)) {
    return 'assets/model_logos/openai.svg';
  }
  if (_containsAny(source, const ['anthropic', 'claude'])) {
    return 'assets/model_logos/anthropic.svg';
  }
  if (_containsAny(source, const ['z.ai', 'zai', 'zhipu', '智谱', 'chatglm', 'glm'])) {
    return 'assets/model_logos/zai.png';
  }
  if (_containsAny(source, const ['qwen', 'qwq', 'qvq', 'alibaba', '通义'])) {
    return 'assets/model_logos/qwen.png';
  }
  if (_containsAny(source, const ['kimi', 'moonshot', '月之暗面'])) {
    return 'assets/model_logos/kimi.png';
  }
  if (_containsAny(source, const ['gemini', 'google', 'gemma', '谷歌'])) {
    return 'assets/model_logos/gemini.png';
  }
  return null;
}

bool _containsAny(String source, List<String> aliases) => aliases.any(source.contains);

class _SheetTile extends StatelessWidget {
  const _SheetTile({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.onTap,
    this.subtitleColor,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final VoidCallback onTap;
  final Color? subtitleColor;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return ListTile(
      onTap: onTap,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 1),
      leading: Container(
        width: 40,
        height: 40,
        decoration: BoxDecoration(color: scheme.primaryContainer, borderRadius: BorderRadius.circular(12)),
        child: Icon(icon, size: 21, color: scheme.onPrimaryContainer),
      ),
      title: Text(
        title,
        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: scheme.onSurface),
      ),
      subtitle: Text(
        subtitle,
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
        style: TextStyle(fontSize: 12, color: subtitleColor ?? scheme.onSurfaceVariant),
      ),
      trailing: Icon(Icons.chevron_right_rounded, size: 20, color: scheme.onSurfaceVariant.withValues(alpha: 0.6)),
    );
  }
}

class _PhonePanelPage extends StatelessWidget {
  const _PhonePanelPage();

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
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
                      _CircleButton(
                        icon: Icons.arrow_back_rounded,
                        tooltip: '返回',
                        onTap: () => Navigator.of(context).maybePop(),
                      ),
                      const SizedBox(width: 14),
                      Expanded(
                        child: Text(
                          '手机操控',
                          style: TextStyle(fontSize: 22, fontWeight: FontWeight.w600, color: scheme.onSurface),
                        ),
                      ),
                    ],
                  ),
                ),
                const Expanded(child: PhonePanel()),
              ],
            ),
          ),
        ),
      ),
    );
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

class _DenyReasonDialog extends StatefulWidget {
  const _DenyReasonDialog();

  @override
  State<_DenyReasonDialog> createState() => _DenyReasonDialogState();
}

class _DenyReasonDialogState extends State<_DenyReasonDialog> {
  final _reason = TextEditingController();

  @override
  void dispose() {
    _reason.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('拒绝授权'),
      content: TextField(
        controller: _reason,
        autofocus: true,
        maxLines: 3,
        minLines: 1,
        decoration: const InputDecoration(labelText: '拒绝原因（可选）', border: OutlineInputBorder()),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('取消')),
        FilledButton(
          onPressed: () => Navigator.of(context).pop(_reason.text),
          child: const Text('确认拒绝'),
        ),
      ],
    );
  }
}

class HermesPromptCard extends StatefulWidget {
  const HermesPromptCard({super.key, required this.controller, required this.prompt});

  final HermesChatController controller;
  final HermesPendingPrompt prompt;

  @override
  State<HermesPromptCard> createState() => _PromptCardState();
}

class _PromptCardState extends State<HermesPromptCard> {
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
      final reason = await showDialog<String>(
        context: context,
        builder: (_) => const _DenyReasonDialog(),
      );
      if (reason != null && mounted) {
        await _controller.respondToPrompt(_prompt, 'deny', reason: reason.trim());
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

  Widget _approvalActions({required bool compact}) {
    final buttons = <Widget>[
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
    ];
    if (!compact) return Wrap(spacing: 8, runSpacing: 8, children: buttons);
    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: Row(
        children: [
          for (var i = 0; i < buttons.length; i++) ...[
            if (i > 0) const SizedBox(width: 8),
            buttons[i],
          ],
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final prompt = _prompt;
    final scheme = Theme.of(context).colorScheme;
    final approval = prompt.kind == HermesPromptKind.approval;
    final responding = _controller.isPromptResponding(prompt);
    final promptError = _controller.promptError(prompt);
    final onSurface = scheme.onSecondaryContainer;

    final header = Row(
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
    );

    final details = <Widget>[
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
                child: Padding(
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
    ];

    return LayoutBuilder(
      builder: (context, constraints) {
        final compact = constraints.hasBoundedHeight && constraints.maxHeight < 220;
        final actions = <Widget>[
          if (responding)
            Row(
              children: [
                SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2, color: onSurface)),
                const SizedBox(width: 8),
                Text('正在提交…', style: TextStyle(fontSize: 12, color: onSurface)),
              ],
            )
          else if (approval)
            _approvalActions(compact: compact)
          else if (prompt.questions.isNotEmpty)
            _Questions(prompt: prompt, controller: _controller)
          else if (prompt.choices.isNotEmpty) ...[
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
        ];

        return Container(
          margin: compact ? const EdgeInsets.fromLTRB(16, 0, 16, 2) : const EdgeInsets.fromLTRB(16, 0, 16, 8),
          decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(16)),
          child: SingleChildScrollView(
            padding: compact ? const EdgeInsets.fromLTRB(14, 6, 14, 6) : const EdgeInsets.all(14),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                header,
                if (details.isNotEmpty)
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: details,
                  ),
                SizedBox(height: compact ? 4 : 10),
                ...actions,
              ],
            ),
          ),
        );
      },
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
