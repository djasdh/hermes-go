import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../phone/phone_channel.dart';
import 'hermes_connection_config.dart';
import 'hermes_control_models.dart';
import 'hermes_gateway_client.dart';
import 'hermes_runtime_client.dart';

enum HermesChatRole { user, assistant, tool, error, notice, command }

class HermesChatMessage {
  HermesChatMessage({
    required this.id,
    required this.role,
    this.text = '',
    this.reasoning = '',
    this.toolId,
    this.toolName,
    this.detail,
    this.toolPreview,
    this.running = false,
    this.progress,
    this.label,
    this.imageCount = 0,
    this.imageRefs = const <String>[],
    this.local = false,
    this.failed = false,
    this.queued = false,
    this.interrupted = false,
    DateTime? createdAt,
  }) : createdAt = createdAt ?? DateTime.now();

  final int id;
  final HermesChatRole role;

  /// 消息创建时间（用户气泡下方的时间戳）。
  final DateTime createdAt;
  String text;

  /// 助理消息的思考/推理内容（与 [text] 分开渲染）。
  String reasoning;
  final String? toolId;
  final String? toolName;
  String? detail;

  /// 工具调用折叠态显示的单行预览（优先命令/参数，其次详情）。
  String? toolPreview;
  bool running;
  bool failed;
  int? progress;

  /// Title shown by system cards (e.g. `/status` or `/usage`).
  final String? label;

  /// Number of image attachment refs on a user message.
  int imageCount;

  /// Local or remote image paths/URLs attached to a user message.
  final List<String> imageRefs;

  /// True while this user message is a projected queued prompt awaiting its turn.
  bool queued;

  /// Controller-local row (transient notice/command/error card). Desktop
  /// snapshot rows are rebuilt from the authoritative state on every change.
  final bool local;

  /// Official ChatMessage.interrupted marker for a stopped assistant reply.
  bool interrupted;
}

/// An image picked on the phone and queued for the next prompt.
///
/// Bytes stay local until [HermesChatController.send] stages them through the
/// gateway's `image.attach_bytes` RPC.
class HermesPendingImage {
  const HermesPendingImage({required this.id, required this.name, required this.mime, required this.bytes});

  final String id;
  final String name;
  final String mime;
  final Uint8List bytes;

  int get size => bytes.length;
}

/// A prompt submitted with `queued: true` while a turn is still running.
class HermesQueuedPrompt {
  const HermesQueuedPrompt({
    required this.admissionId,
    required this.text,
    this.status = 'queued',
    this.displayTextValue,
  });

  final String admissionId;
  final String text;
  final String status;

  /// Optional presentation text supplied by the Desktop queue row.
  final String? displayTextValue;

  String get displayText {
    final override = displayTextValue?.trim();
    if (override != null && override.isNotEmpty) return override;
    final trimmed = text.trim();
    return trimmed.isEmpty ? '图片消息' : trimmed;
  }
}

/// Rendered `/save` transcript returned by `session.export`.
class HermesSessionExport {
  const HermesSessionExport({required this.format, required this.filename, required this.content});

  final String format;
  final String filename;
  final String content;
}

enum HermesPromptKind { approval, clarify }

class HermesPendingPrompt {
  const HermesPendingPrompt({
    required this.kind,
    this.bridgeRequestId,
    this.sessionId,
    this.promptId,
    this.executionGeneration,
    this.command,
    this.description,
    this.question,
    this.choices = const [],
    this.multiSelect = false,
    this.freeForm = false,
    this.needsReview = false,
    this.clarifyQids = const [],
    this.questions = const [],
    this.answers = const {},
    this.approvalKind,
    this.toolName,
    this.path,
    this.access,
    this.host,
    this.risk,
    this.allowSession = false,
    this.allowPermanent = false,
    this.smartDenied = false,
  });

  final HermesPromptKind kind;
  final String? bridgeRequestId;
  final String? sessionId;
  final String? promptId;
  final int? executionGeneration;
  final String? command;
  final String? description;
  final String? question;
  final List<String> choices;
  final bool multiSelect;
  final bool freeForm;
  final bool needsReview;

  /// Server-request batch clarify question ids (`qid`s), forwarded through
  /// `desktop.answer` with the expected `{answers}` map.
  final List<String> clarifyQids;
  final List<Map<Object?, Object?>> questions;
  final Map<Object?, Object?> answers;

  // Rich approval metadata when Hermes provides it.
  final String? approvalKind;
  final String? toolName;
  final String? path;
  final String? access;
  final String? host;
  final String? risk;
  final bool allowSession;
  final bool allowPermanent;
  final bool smartDenied;

  String get key => bridgeRequestId ?? promptId ?? '${kind.name}-${identityHashCode(this)}';
}

/// Chat-side state machine over the native local runtime and the Hermes
/// Gateway event stream. It stays deliberately independent of widgets so the
/// device UI can be rebuilt without changing the protocol handling.
class HermesChatController extends ChangeNotifier {
  HermesChatController({HermesRuntimeClient? client, PhoneChannel? phone, this.onFocus})
    : _client = client ?? HermesRuntimeClient(),
      _phone = phone ?? PhoneChannel();

  static const List<String> _hiddenCatalogCommands = [
    '/new',
    '/reset',
    '/clear',
    '/redraw',
    '/stop',
    '/model',
    '/compress',
    '/compact',
    '/title',
    '/approvals',
    '/approval_mode',
    '/yolo',
    '/approve',
    '/deny',
    '/approve-all',
    '/deny-all',
    '/quit',
    '/start',
    '/topic',
    '/prompt',
    '/compose',
    '/handoff',
  ];

  static const Set<String> _commonSlashCommands = {
    '/help',
    '/status',
    '/usage',
    '/context',
    '/undo',
    '/retry',
    '/plan',
    '/goal',
    '/compress',
    '/new',
    '/reset',
    '/stop',
    '/model',
    '/title',
    '/approvals',
    '/yolo',
  };

  final HermesRuntimeClient _client;
  final VoidCallback? onFocus;
  late final HermesGatewayClient _gateway = HermesGatewayClient(client: _client);
  final PhoneChannel _phone;
  final List<HermesChatMessage> messages = [];
  final List<HermesPendingPrompt> _pendingPrompts = [];
  final Set<String> _respondingPromptKeys = {};
  final Map<String, String> _promptErrors = {};
  final Set<String> _retiredSessionIds = {};

  HermesRuntimeStatus status = const HermesRuntimeStatus();
  HermesConnectionConfig connectionConfig = const HermesConnectionConfig();
  String? error;
  bool starting = false;
  bool turnRunning = false;

  /// Transient anti-double-submit UI guard; never mirrors chat state.
  bool submittingPrompt = false;

  /// Backend ASR push-to-talk state. Transcripts are delivered by the Gateway
  /// as voice.partial / voice.transcript events.
  bool voiceRecording = false;
  String voiceDraft = '';

  // Models / provider credentials.
  List<HermesModelProvider> modelProviders = const [];
  String? currentModel;
  String? currentProvider;
  bool modelsLoading = false;
  bool modelsLoaded = false;
  String? modelsError;
  String? modelsNotice;
  bool modelBusy = false;
  HermesModelConfirmation? modelConfirmation;

  // Command palette.
  HermesCommandsCatalog commandsCatalog = HermesCommandsCatalog.empty;
  bool commandsLoading = false;
  String? commandsError;
  bool commandRunning = false;

  // Approval settings.
  String approvalMode = 'manual';
  bool approvalModeLoaded = false;
  bool sessionYolo = false;
  bool approvalBusy = false;
  String? approvalError;

  // Session history (Hermes Desktop canonical `session.list`/`session.resume`).
  List<HermesSessionSummary> sessions = const [];
  bool sessionsLoading = false;
  bool sessionsLoaded = false;
  String? sessionsError;
  String? sessionsNextCursor;
  String sessionsQuery = '';
  String? sessionActionError;
  bool sessionBusy = false;

  /// Images attached to the next message from the phone gallery.
  static const int maxPendingImages = 4;
  static const int maxPendingImageBytes = 10 * 1024 * 1024;
  List<HermesPendingImage> pendingImages = const [];
  bool sendingImages = false;
  int _nextPendingImageId = 1;

  /// Prompts accepted by the current session's durable queue while busy.
  List<HermesQueuedPrompt> queuedPrompts = const [];
  final Set<String> _cancellingQueuedIds = {};

  bool isCancellingQueued(String admissionId) => _cancellingQueuedIds.contains(admissionId);

  /// Text a command wants placed in the composer (e.g. `/undo`).
  String? prefillText;

  StreamSubscription<Map<Object?, Object?>>? _subscription;
  String? _sessionId;
  String? _storedSessionId;
  String? _sessionTitle;
  int? _executionGeneration;
  int _nextMessageId = 0;
  int _temporaryConsumerSeq = 0;
  String? _profileName;
  bool _initialized = false;
  bool _resumingSession = false;
  int? _stopRequestedGeneration;
  bool _disposed = false;
  bool _backendLoadInFlight = false;
  bool _backendLoadAgain = false;
  int _modelLoadSeq = 0;
  int _sessionsLoadSeq = 0;
  int _sessionSwitchSeq = 0;
  Future<void>? _ensureSessionInFlight;
  Completer<void>? _sessionActionDone;

  // Authoritative Desktop snapshot rendered by the controller.
  Map<String, Object?>? _desktopStateRaw;
  String? _desktopEpoch;
  String? _desktopProfile;
  String? _connectionEpoch;
  int _desktopVersion = 0;
  bool _desktopInitialized = false;
  bool _desktopSnapshotInFlight = false;
  bool _desktopSnapshotAgain = false;
  final Map<String, int> _desktopMessageIds = {};

  // Average output throughput for the current/last turn (see [tokensPerSecond]).
  static const List<String> _cumulativeTokenFields = [
    'output',
    'completion',
    'output_tokens',
    'completion_tokens',
    'reasoning',
  ];
  double? _lastTokensPerSecond;
  bool _metricsTurnActive = false;
  String? _tokenBaselineField;
  double? _tokenBaseline;
  String? _idleCumulativeField;
  double? _idleCumulativeTokens;
  DateTime? _activeTurnStartedAt;

  String? get sessionId => _sessionId;
  String? get storedSessionId => _storedSessionId;
  String? get sessionTitle => _sessionTitle;

  /// 只跟踪前台会话准备；重命名、导出等操作也会设置 sessionBusy。
  bool get preparingChat =>
      !_initialized ||
      starting ||
      status.phase == HermesRuntimePhase.installing ||
      status.phase == HermesRuntimePhase.starting ||
      status.connection == 'connecting' ||
      status.connection == 'reconnecting' ||
      _resumingSession ||
      _ensureSessionInFlight != null;

  bool get stopRequested => _stopRequestedGeneration != null && _stopRequestedGeneration == _executionGeneration;

  /// 使用当前会话已合并的快照。子代理可能在主回合结束后继续执行。
  bool get hasActiveSubagents {
    if (_sessionId == null || status.connection != 'connected') return false;
    if (_connectionEpoch != null && _desktopEpoch != null && _connectionEpoch != _desktopEpoch) return false;
    final rows = _desktopStateRaw?['subagents'];
    if (rows is! List) return false;
    return rows.any((item) {
      if (item is! Map || (item['status'] != 'running' && item['status'] != 'queued')) return false;
      final id = _text(item['id']);
      // 工具卡片的占位记录不代表真实的子代理实例。
      return id != null && !id.startsWith('delegate-tool:');
    });
  }

  /// 当前（或最近一回合）的平均输出速度（tok/s）。
  ///
  /// 用整回合累计输出 token 增量 ÷ 回合实际耗时计算，包含思考与工具等待时间；
  /// 没有 token 计数时按当前回合助手文本 + 思考内容的字符数估算。回合结束后保留
  /// 最后一次有效平均值；没有数据时返回 `null`。
  double? get tokensPerSecond {
    if (_metricsTurnActive) {
      final measured = _measuredTokensPerSecond();
      if (measured != null) return measured;
      final estimated = _estimatedTokensPerSecond();
      if (estimated != null) return estimated;
    }
    return _lastTokensPerSecond;
  }

  /// 助理与 Live 跟随当前 Desktop 会话配置。
  String get currentProfile {
    for (final candidate in [_desktopProfile, _profileName, connectionConfig.profileId]) {
      final value = candidate?.trim();
      if (value != null && value.isNotEmpty) return value;
    }
    return 'default';
  }

  /// True while the active chat is a fresh draft with no server session yet.
  bool get hasProvisionalSession => _sessionId == null && _storedSessionId == null;

  String get provisionalTitle {
    final title = _sessionTitle?.trim();
    return (title != null && title.isNotEmpty) ? title : '新会话';
  }

  List<HermesPendingPrompt> get pendingPrompts => List.unmodifiable(_pendingPrompts);

  bool isCurrentSession(HermesSessionSummary session) {
    final stored = _storedSessionId;
    final runtime = _sessionId;
    if (stored != null && (session.id == stored || session.sessionId == stored || session.resolvedId == stored)) {
      return true;
    }
    if (runtime != null && (session.id == runtime || session.sessionId == runtime || session.resolvedId == runtime)) {
      return true;
    }
    return false;
  }

  /// Backwards-compatible view of the first pending prompt.
  HermesPendingPrompt? get pendingPrompt => _pendingPrompts.isEmpty ? null : _pendingPrompts.first;

  String get currentModelLabel {
    final model = currentModel?.trim();
    if (model != null && model.isNotEmpty) return model;
    if (modelsLoading || !modelsLoaded) return '加载模型…';
    return '选择模型';
  }

  String get currentProviderLabel {
    final slug = currentProvider?.trim() ?? '';
    if (slug.isNotEmpty && slug != 'auto' && slug != 'unknown') {
      for (final provider in modelProviders) {
        if (provider.slug == slug) return provider.name;
      }
      return slug;
    }
    final prefix = currentModel?.split('/').first ?? '';
    if (prefix.isNotEmpty) {
      for (final provider in modelProviders) {
        if (provider.slug == prefix || provider.name.toLowerCase() == prefix.toLowerCase()) {
          return provider.name;
        }
      }
    }
    return '自动选择';
  }

  String get approvalModeLabel => switch (approvalMode) {
    'manual' => '手动审批',
    'smart' => '智能审批',
    'off' => '审批关闭',
    _ => '审批设置',
  };

  bool get autoApproveActive => sessionYolo || approvalMode == 'off';

  bool isPromptResponding(HermesPendingPrompt prompt) => _respondingPromptKeys.contains(prompt.key);

  String? promptError(HermesPendingPrompt prompt) => _promptErrors[prompt.key];

  /// True when [raw] starts with a slash command known to the mobile UI or
  /// the loaded Hermes catalog. Used to steer accidental slash typing into
  /// the command palette instead of submitting it as a chat message.
  bool isKnownSlashCommand(String raw) {
    final trimmed = raw.trimLeft();
    if (!trimmed.startsWith('/')) return false;
    final token = trimmed.split(RegExp(r'\s+')).first.toLowerCase();
    if (token == '/') return false;
    if (_hiddenCatalogCommands.contains(token) || _commonSlashCommands.contains(token)) {
      return true;
    }
    for (final command in commandsCatalog.commands) {
      if (command.name.toLowerCase() == token) return true;
    }
    return false;
  }

  String? consumePrefill() {
    final text = prefillText;
    prefillText = null;
    return text;
  }

  Future<void>? _initializeFuture;

  Future<void> initialize() => _initializeFuture ??= _initialize();

  Future<void> startVoiceRecording() async {
    if (voiceRecording) return;
    try {
      // Voice input is also a valid first action in a fresh chat. Create the
      // same canonical session used by text submission before starting ASR.
      await _ensureConnected();
      await _ensureSession();
      final sessionId = _sessionId;
      if (sessionId == null || sessionId.isEmpty) {
        throw const HermesRuntimeException('SESSION_CREATE_FAILED', '无法创建对话');
      }
      // Enable voice mode before starting the recorder.
      await _gatewayRequest('voice.toggle', {'action': 'on', ..._profileFields()});
      await _gatewayRequest('voice.record', {'action': 'start', 'session_id': sessionId, ..._profileFields()});
      voiceRecording = true;
      voiceDraft = '';
      error = null;
      _notify();
    } catch (failure) {
      error = _describe(failure);
      voiceRecording = false;
      _notify();
    }
  }

  Future<void> stopVoiceRecording() async {
    if (!voiceRecording) return;
    try {
      await _gatewayRequest('voice.record', {
        'action': 'stop',
        if (_sessionId != null) 'session_id': _sessionId,
        ..._profileFields(),
      });
    } catch (failure) {
      error = _describe(failure);
    } finally {
      voiceRecording = false;
      _notify();
    }
  }

  Future<void> _initialize() async {
    _subscription ??= _client.events.listen(
      _onEvent,
      onError: (Object failure) {
        _clearActiveSubagents();
        error = failure.toString();
        _notify();
      },
    );
    try {
      connectionConfig = HermesConnectionConfig.fromMap(await _client.connectionConfig());
    } catch (_) {
      // Keep the built-in local default when native config is unavailable.
    }
    await refreshStatus();
    _initialized = true;
    _notify();
  }

  /// Switches the Bridge between local PRoot Hermes and a remote server, then
  /// resets the conversation because session ids belong to the old backend.
  Future<void> configure(HermesConnectionConfig next, {String? cookie}) async {
    if (next.isRemote && (next.connectUrl.isEmpty || next.username.trim().isEmpty || cookie == null || cookie.isEmpty)) {
      throw const HermesRuntimeException('INVALID_CONFIG', '请先登录服务器');
    }
    final unchanged = !next.isRemote && _sameConnectionTarget(connectionConfig, next);
    final config = next.toMap();
    await _client.saveConnectionConfig({...config, if (next.isRemote) 'cookie': cookie});
    connectionConfig = HermesConnectionConfig.fromMap({...config, 'hasSession': next.isRemote});
    if (unchanged) {
      // Native saveConnectionConfig skips the reconnect for an identical
      // target, so no connection.state event would reload backend state.
      if (status.connection == 'connected') unawaited(_loadBackendState());
      _notify();
      return;
    }
    if (_sessionId != null) _retiredSessionIds.add(_sessionId!);
    _resetBackendState(clearMessages: true);
    _add(HermesChatRole.notice, next.isRemote ? '已切换到服务器 Hermes（${next.displayTarget}）' : '已切换到本机 Hermes');
    _notify();
  }

  static bool _sameConnectionTarget(HermesConnectionConfig a, HermesConnectionConfig b) {
    return a.mode == b.mode &&
        a.url.trim() == b.url.trim() &&
        a.username.trim() == b.username.trim() &&
        a.cwd.trim() == b.cwd.trim() &&
        a.profileId.trim() == b.profileId.trim();
  }

  Future<void> refreshStatus() async {
    try {
      final next = await _client.status();
      final wasConnected = status.connection == 'connected';
      status = next;
      if (status.connection != 'connected') _clearActiveSubagents();
      _notify();
      if (!wasConnected && status.connection == 'connected') {
        unawaited(_loadBackendState());
      }
    } catch (failure) {
      error = _describe(failure);
      _notify();
    }
  }

  Future<void> startRuntime() async {
    if (starting) return;
    starting = true;
    error = null;
    _notify();
    try {
      await _client.start();
      await _waitForConnection();
      unawaited(_loadBackendState());
    } catch (failure) {
      error = _describe(failure);
    } finally {
      starting = false;
      await refreshStatus();
      _notify();
    }
  }

  Future<void> stopRuntime() async {
    try {
      await _client.stop();
      _resetBackendState(clearMessages: false);
    } catch (failure) {
      error = _describe(failure);
    } finally {
      await refreshStatus();
      _notify();
    }
  }

  /// Adds a picked image to the composer tray. Returns a user-facing error
  /// message, or null when the image was accepted.
  String? addPendingImage({required String name, required Uint8List bytes}) {
    if (bytes.isEmpty) return '图片为空，请重新选择';
    if (bytes.length > maxPendingImageBytes) return '图片过大（单张最多 10 MB）';
    if (pendingImages.length >= maxPendingImages) return '一次最多添加 $maxPendingImages 张图片';
    final ext = _sniffImageExtension(bytes);
    if (ext == null) return '不支持的图片格式（支持 PNG / JPEG / GIF / WebP）';
    final image = HermesPendingImage(
      id: 'img-${_nextPendingImageId++}',
      name: _normalizeImageName(name, ext),
      mime: _imageMimeForExtension(ext),
      bytes: Uint8List.fromList(bytes),
    );
    pendingImages = List.unmodifiable([...pendingImages, image]);
    _notify();
    return null;
  }

  void removePendingImage(String id) {
    if (sendingImages) return;
    final next = pendingImages.where((image) => image.id != id).toList();
    if (next.length == pendingImages.length) return;
    pendingImages = List.unmodifiable(next);
    _notify();
  }

  static String? _sniffImageExtension(Uint8List bytes) {
    if (bytes.length >= 8 &&
        bytes[0] == 0x89 &&
        bytes[1] == 0x50 &&
        bytes[2] == 0x4E &&
        bytes[3] == 0x47 &&
        bytes[4] == 0x0D &&
        bytes[5] == 0x0A &&
        bytes[6] == 0x1A &&
        bytes[7] == 0x0A) {
      return 'png';
    }
    if (bytes.length >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF) return 'jpg';
    if (bytes.length >= 6 &&
        bytes[0] == 0x47 &&
        bytes[1] == 0x49 &&
        bytes[2] == 0x46 &&
        bytes[3] == 0x38 &&
        (bytes[4] == 0x37 || bytes[4] == 0x39) &&
        bytes[5] == 0x61) {
      return 'gif';
    }
    if (bytes.length >= 12 &&
        bytes[0] == 0x52 &&
        bytes[1] == 0x49 &&
        bytes[2] == 0x46 &&
        bytes[3] == 0x46 &&
        bytes[8] == 0x57 &&
        bytes[9] == 0x45 &&
        bytes[10] == 0x42 &&
        bytes[11] == 0x50) {
      return 'webp';
    }
    return null;
  }

  static String _imageMimeForExtension(String ext) {
    return switch (ext) {
      'jpg' || 'jpeg' => 'image/jpeg',
      'gif' => 'image/gif',
      'webp' => 'image/webp',
      _ => 'image/png',
    };
  }

  static String _normalizeImageName(String name, String ext) {
    var base = name.trim();
    final slash = base.lastIndexOf(RegExp(r'[\\/]'));
    if (slash >= 0) base = base.substring(slash + 1);
    if (base.isEmpty) return 'image.$ext';
    final dot = base.lastIndexOf('.');
    if (dot > 0) {
      base = '${base.substring(0, dot)}.$ext';
    } else {
      base = '$base.$ext';
    }
    return base;
  }

  static const Set<String> _supportedImageMimes = {'image/png', 'image/jpeg', 'image/gif', 'image/webp'};

  /// 助理和 Live 复用前台对话；无会话时通过同一消费者创建。
  Future<String?> ensureSession() async {
    await _waitForSessionAction();
    try {
      await _ensureConnected();
      await _ensureSession();
      return _sessionId;
    } catch (failure) {
      error = _describe(failure);
      _notify();
      return null;
    }
  }

  Future<void> send(String raw, {String? display}) async {
    await _waitForSessionAction();
    final text = raw.trim();
    final images = List<HermesPendingImage>.of(pendingImages);
    if ((text.isEmpty && images.isEmpty) || turnRunning || sessionBusy || submittingPrompt) return;
    final promptText = text.isNotEmpty ? text : (images.isNotEmpty ? '看看这张图片里有什么？' : '');
    error = null;
    submittingPrompt = true;
    if (images.isNotEmpty) sendingImages = true;
    _notify();
    var seq = _sessionSwitchSeq;
    String? activeSessionId = _sessionId;
    try {
      await _ensureConnected();
      await _ensureSession();
      seq = _sessionSwitchSeq;
      activeSessionId = _sessionId;
      if (activeSessionId == null) {
        throw const HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
      }
      final attachments = await _attachImagesForSubmit(activeSessionId, images);
      if (seq != _sessionSwitchSeq || _sessionId != activeSessionId) return;
      await _gatewayRequest('prompt.submit', {
        'session_id': activeSessionId,
        'text': promptText,
        if (attachments.isNotEmpty) 'attachments': attachments,
      }, display: display);
      if (seq != _sessionSwitchSeq || _sessionId != activeSessionId) return;
      if (images.isNotEmpty) {
        final sentIds = images.map((image) => image.id).toSet();
        pendingImages = List.unmodifiable(pendingImages.where((image) => !sentIds.contains(image.id)));
      }
    } catch (failure) {
      if (seq != _sessionSwitchSeq || (activeSessionId != null && _sessionId != activeSessionId)) {
        return;
      }
      error = _describe(failure);
    } finally {
      submittingPrompt = false;
      sendingImages = false;
      _notify();
    }
  }

  Future<List<Map<String, String>>> _attachImagesForSubmit(
    String activeSessionId,
    List<HermesPendingImage> images,
  ) async {
    if (images.isEmpty) return const [];
    final canonical = status.canonical != false;
    final attachments = <Map<String, String>>[];
    for (final image in images) {
      final result = await _gatewayRequest('image.attach_bytes', {
        'session_id': activeSessionId,
        'filename': image.name,
        'content_base64': base64Encode(image.bytes),
      });
      if (result['attached'] == false) {
        throw HermesRuntimeException('IMAGE_ATTACH_FAILED', _text(result['message']) ?? '图片上传失败');
      }
      if (canonical) {
        final path = _text(result['path']);
        if (path == null) {
          throw const HermesRuntimeException('IMAGE_ATTACH_FAILED', '图片上传失败：Hermes 没有返回图片路径');
        }
        final rawMime = _text(result['mime']);
        attachments.add({
          'path': path,
          'mime': (rawMime != null && _supportedImageMimes.contains(rawMime)) ? rawMime : image.mime,
        });
      }
    }
    return attachments;
  }

  /// Queues a prompt on the active canonical session while its current turn
  /// is still running (`prompt.submit {queued: true}`). The queued prompt can
  /// be cancelled with [cancelQueuedPrompt].
  Future<void> queueMessage(String raw, {String? display}) async {
    final text = raw.trim();
    final images = List<HermesPendingImage>.of(pendingImages);
    if (text.isEmpty && images.isEmpty) return;
    if (!turnRunning || sessionBusy || status.canonical == false || submittingPrompt) return;
    final activeSessionId = _sessionId;
    if (activeSessionId == null) return;
    final promptText = text.isNotEmpty ? text : (images.isNotEmpty ? '看看这张图片里有什么？' : '');
    error = null;
    submittingPrompt = true;
    if (images.isNotEmpty) sendingImages = true;
    _notify();
    try {
      await _ensureConnected();
      if (_sessionId != activeSessionId) return;
      final attachments = await _attachImagesForSubmit(activeSessionId, images);
      if (_sessionId != activeSessionId) return;
      await _gatewayRequest('prompt.submit', {
        'session_id': activeSessionId,
        'text': promptText,
        'queued': true,
        if (attachments.isNotEmpty) 'attachments': attachments,
      }, display: display);
      if (_sessionId != activeSessionId) return;
      if (images.isNotEmpty) {
        final sentIds = images.map((image) => image.id).toSet();
        pendingImages = List.unmodifiable(pendingImages.where((image) => !sentIds.contains(image.id)));
      }
    } catch (failure) {
      error = _describe(failure);
      final trimmed = raw.trim();
      if (trimmed.isNotEmpty) prefillText = raw;
    } finally {
      submittingPrompt = false;
      sendingImages = false;
      _notify();
    }
  }

  /// Adds a message to the currently running turn by interrupting that turn
  /// and immediately submitting a replacement turn on the same session. The
  /// gateway therefore sees the previous transcript and the new instruction
  /// together, instead of processing the message as a later queued turn.
  Future<void> mergeMessage(String raw, {String? display}) async {
    final text = raw.trim();
    final images = List<HermesPendingImage>.of(pendingImages);
    if (text.isEmpty && images.isEmpty) return;
    if (!turnRunning || sessionBusy || submittingPrompt) return;
    final activeSessionId = _sessionId;
    final generation = _executionGeneration;
    if (activeSessionId == null || generation == null) return;
    final promptText = text.isNotEmpty ? text : '请结合上一条消息和这张图片继续回答。';
    error = null;
    submittingPrompt = true;
    if (images.isNotEmpty) sendingImages = true;
    _notify();
    try {
      await _ensureConnected();
      if (_sessionId != activeSessionId) return;
      await _gatewayRequest('session.interrupt', {'session_id': activeSessionId, 'execution_generation': generation});
      final attachments = await _attachImagesForSubmit(activeSessionId, images);
      if (_sessionId != activeSessionId) return;
      await _gatewayRequest('prompt.submit', {
        'session_id': activeSessionId,
        'text': promptText,
        if (attachments.isNotEmpty) 'attachments': attachments,
      }, display: display);
      if (images.isNotEmpty) {
        final sentIds = images.map((image) => image.id).toSet();
        pendingImages = List.unmodifiable(pendingImages.where((image) => !sentIds.contains(image.id)));
      }
    } catch (failure) {
      error = _describe(failure);
      if (text.isNotEmpty) prefillText = raw;
    } finally {
      submittingPrompt = false;
      sendingImages = false;
      _notify();
    }
  }

  Future<bool> cancelQueuedPrompt(HermesQueuedPrompt prompt) async {
    final sessionId = _sessionId;
    if (sessionId == null || _cancellingQueuedIds.contains(prompt.admissionId)) return false;
    _cancellingQueuedIds.add(prompt.admissionId);
    error = null;
    _notify();
    try {
      await _gatewayRequest('prompt.cancel', {'session_id': sessionId, 'admission_id': prompt.admissionId});
      return true;
    } catch (failure) {
      error = _describe(failure);
      return false;
    } finally {
      _cancellingQueuedIds.remove(prompt.admissionId);
      _notify();
    }
  }

  Future<void> stopTurn() async {
    final id = _sessionId;
    final generation = _executionGeneration;
    if (!turnRunning || id == null || generation == null) {
      _add(HermesChatRole.notice, '当前没有正在运行的任务');
      _notify();
      return;
    }
    // 用户一点停止就记录目标编号，避免手机任务查询或网关响应期间回合先结束而误庆祝。
    _stopRequestedGeneration = generation;
    _notify();
    try {
      // 在请求中断前固定任务编号；等 Gateway 接受本轮停止后，仅停止当时的手机任务。
      final phone = await _phone.status();
      if (id != _sessionId || generation != _executionGeneration || !turnRunning) return;
      await _gatewayRequest('session.interrupt', {'session_id': id, 'execution_generation': generation});
      if (id != _sessionId || generation != _executionGeneration) return;
      for (final task in phone.tasks) {
        if (task.sessionId == id && task.active && task.id != null && !task.finishing) {
          await _phone.stopTask(taskId: task.id);
        }
      }
      if (id != _sessionId || generation != _executionGeneration) return;
      _add(HermesChatRole.notice, '已请求停止当前任务');
      _notify();
    } catch (failure) {
      if (id == _sessionId && generation == _executionGeneration) _stopRequestedGeneration = null;
      error = _describe(failure);
      _notify();
    }
  }

  // ------------------------------------------------------------------ prompts

  Future<void> respondPrompt(String answer) async {
    final prompt = pendingPrompt;
    if (prompt == null) return;
    await respondToPrompt(prompt, answer);
  }

  Future<void> respondToPrompt(
    HermesPendingPrompt prompt,
    String answer, {
    String? reason,
    Map<String, String>? answers,
  }) async {
    if (!_pendingPrompts.contains(prompt)) return;
    if (_respondingPromptKeys.contains(prompt.key)) return;
    _respondingPromptKeys.add(prompt.key);
    _promptErrors.remove(prompt.key);
    _notify();
    final trimmedReason = reason?.trim();
    try {
      final accepted = await _gateway.answer({
        'epoch': _desktopEpoch ?? status.epoch,
        'profile': _desktopProfile ?? 'default',
        'session_id': prompt.sessionId,
        'execution_generation': prompt.executionGeneration,
        'prompt_id': prompt.promptId,
        'requestId': prompt.bridgeRequestId,
        'kind': prompt.kind.name,
        'answer': answer,
        'answers': ?answers,
        if (answer == 'deny' && trimmedReason != null && trimmedReason.isNotEmpty) 'reason': trimmedReason,
      });
      if (_disposed || (_sessionId != null && prompt.sessionId != null && _sessionId != prompt.sessionId)) return;
      if (!accepted) {
        if (_pendingPrompts.contains(prompt)) {
          error = '回复未送达，请确认请求仍有效后重试';
          _promptErrors[prompt.key] = error!;
        }
        return;
      }
      error = null;
    } catch (failure) {
      _promptErrors[prompt.key] = _describe(failure);
    } finally {
      _respondingPromptKeys.remove(prompt.key);
      _notify();
    }
  }

  // ------------------------------------------------------------------- models

  Future<void> loadModels({bool refresh = false, bool silent = false}) async {
    if (status.connection != 'connected') {
      if (!silent) {
        modelsLoaded = true;
        modelProviders = const [];
        modelsError = null;
        _notify();
      }
      return;
    }
    final seq = ++_modelLoadSeq;
    if (!silent) {
      modelsLoading = true;
      modelsError = null;
      modelsNotice = null;
      _notify();
    }
    try {
      final result = await _gatewayRequest('model.options', {
        'include_unconfigured': true,
        if (refresh) 'refresh': true,
        if (_sessionId != null) 'session_id': _sessionId,
      });
      if (seq != _modelLoadSeq) return;
      final providers = <HermesModelProvider>[];
      final rawProviders = result['providers'];
      if (rawProviders is List) {
        for (final raw in rawProviders) {
          if (raw is Map) {
            providers.add(HermesModelProvider.fromMap(raw.cast<Object?, Object?>()));
          }
        }
      }
      modelProviders = List.unmodifiable(providers);
      final topModel = _text(result['model']);
      if (topModel != null) currentModel = topModel;
      final topProvider = _text(result['provider']);
      if (topProvider != null && topProvider != 'unknown') {
        currentProvider = topProvider;
      }
      modelsLoaded = true;
      modelsError = null;
    } catch (failure) {
      if (seq != _modelLoadSeq) return;
      if (!silent) {
        modelsError = _describe(failure);
        modelsLoaded = true;
      }
    } finally {
      if (seq == _modelLoadSeq) {
        modelsLoading = false;
        _notify();
      }
    }
  }

  /// Saves an API key to the *connected* Hermes backend (`.env` on the phone
  /// or on the server). Returns null on success, otherwise a user-facing error.
  Future<String?> saveApiKey(String slug, String apiKey) async {
    final key = apiKey.trim();
    if (key.isEmpty) return '请输入 API Key';
    try {
      await _ensureConnected();
      await _gatewayRequest('model.save_key', {
        'slug': slug,
        'api_key': key,
        if (_sessionId != null) 'session_id': _sessionId,
      });
      await loadModels(refresh: true, silent: true);
      modelsNotice = 'API Key 已保存到当前连接的 Hermes';
      _notify();
      return null;
    } catch (failure) {
      return _describe(failure);
    }
  }

  /// Removes credentials for [slug]. Returns null on success, else an error.
  Future<String?> disconnectProvider(String slug) async {
    try {
      await _ensureConnected();
      await _gatewayRequest('model.disconnect', {'slug': slug, if (_sessionId != null) 'session_id': _sessionId});
      await loadModels(refresh: true, silent: true);
      modelsNotice = '已移除该服务商的凭据';
      _notify();
      return null;
    } catch (failure) {
      return _describe(failure);
    }
  }

  /// Switches the live session to [model] on [providerSlug]. When [makeDefault]
  /// is true the same choice is written to the current Hermes profile config via
  /// `profiles.configure` so new chats use it too.
  ///
  /// Returns true only after a committed switch; a guarded/expensive model
  /// leaves [modelConfirmation] populated and returns false until confirmed.
  Future<bool> selectModel(String model, String providerSlug, {bool makeDefault = true}) async {
    if (modelBusy) return false;
    modelBusy = true;
    modelsError = null;
    modelsNotice = null;
    modelConfirmation = null;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _sessionModel({'model': model, 'provider': providerSlug});
      if (_text(result['status']) == 'confirmation_required') {
        final token = _text(result['confirm']);
        if (token == null) {
          throw const HermesRuntimeException('MODEL_CONFIRM', '模型切换需要确认，但 Hermes 没有返回确认令牌');
        }
        modelConfirmation = HermesModelConfirmation(
          model: model,
          providerSlug: providerSlug,
          makeDefault: makeDefault,
          confirmToken: token,
          message: _text(result['confirm_message']) ?? '该模型可能需要额外费用，确认切换吗？',
        );
        return false;
      }
      return await _finishModelSelection(model, providerSlug, result, makeDefault: makeDefault, confirmed: false);
    } catch (failure) {
      modelsError = _describe(failure);
      return false;
    } finally {
      modelBusy = false;
      _notify();
    }
  }

  Future<bool> confirmModelSwitch() async {
    final pending = modelConfirmation;
    if (pending == null || modelBusy) return false;
    modelConfirmation = null;
    modelBusy = true;
    modelsError = null;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _sessionModel({
        'model': pending.model,
        'provider': pending.providerSlug,
      }, confirm: pending.confirmToken);
      if (_text(result['status']) == 'confirmation_required') {
        throw const HermesRuntimeException('MODEL_CONFIRM', 'Hermes 再次要求确认，模型未切换');
      }
      return await _finishModelSelection(
        pending.model,
        pending.providerSlug,
        result,
        makeDefault: pending.makeDefault,
        confirmed: true,
      );
    } catch (failure) {
      modelsError = _describe(failure);
      return false;
    } finally {
      modelBusy = false;
      _notify();
    }
  }

  void cancelModelSwitch() {
    if (modelConfirmation == null) return;
    modelConfirmation = null;
    modelsNotice = '已取消切换模型';
    _notify();
  }

  Future<bool> _finishModelSelection(
    String requestedModel,
    String requestedProvider,
    Map<Object?, Object?> result, {
    required bool makeDefault,
    required bool confirmed,
  }) async {
    final resolvedModel = _text(result['model']) ?? requestedModel;
    final resolvedProvider = _text(result['provider']) ?? requestedProvider;
    final deferred = _text(result['status']) == 'deferred';

    // Update the live selection as soon as Hermes commits it. The subsequent
    // model.options refresh is useful for the picker, but can be delayed or
    // return an older snapshot; it must not make the corner and composer logos
    // visibly lag behind a successful model switch.
    if (!deferred) {
      currentModel = resolvedModel;
      currentProvider = resolvedProvider;
      _notify();
    }

    var defaultSaved = false;
    String? defaultNote;
    if (makeDefault) {
      try {
        final profile = await _ensureProfileName();
        if (profile == null) {
          defaultNote = '已切换当前会话，但找不到默认配置档案';
        } else {
          final persisted = await _gatewayRequest('profiles.configure', {
            'name': profile,
            'model': resolvedModel,
            'provider': resolvedProvider,
            if (confirmed) 'confirm_expensive_model': true,
          });
          final applied = _map(persisted['applied']);
          if (persisted['confirm_required'] == true) {
            defaultNote = _text(persisted['confirm_message']) ?? '保存默认模型需要确认';
          } else if (persisted['ok'] == true && applied['model'] == true) {
            defaultSaved = true;
          } else {
            defaultNote = '已切换当前会话，但默认模型未保存';
          }
        }
      } catch (failure) {
        defaultNote = '已切换当前会话，但默认模型未保存：${_describe(failure)}';
      }
    }

    await loadModels(silent: true);
    if (!deferred) {
      // Keep the committed session result authoritative if model.options was
      // stale or omitted the top-level selection fields.
      currentModel = resolvedModel;
      currentProvider = resolvedProvider;
      _notify();
    }
    final buffer = StringBuffer();
    if (deferred) {
      buffer.write('模型将在下一轮开始生效');
    } else {
      buffer.write('已切换到 $resolvedModel');
    }
    if (makeDefault) {
      buffer.write(defaultSaved ? '，并设为默认模型' : '（仅本次会话）');
    } else {
      buffer.write('（仅本次会话）');
    }
    if (defaultNote != null) {
      buffer.write('\n$defaultNote');
    }
    modelsNotice = buffer.toString();
    return true;
  }

  Future<String?> _ensureProfileName() async {
    if (_profileName != null && _profileName!.isNotEmpty) return _profileName;
    try {
      final listed = await _gatewayRequest('profiles.list', {'include_sessions': false});
      final profiles = listed['profiles'];
      if (profiles is List && profiles.isNotEmpty) {
        for (final raw in profiles) {
          if (raw is! Map) continue;
          final name = _text(raw['name']);
          if (name != null && raw['is_default'] == true) {
            _profileName = name;
            return name;
          }
        }
        final first = profiles.first;
        if (first is Map) {
          final name = _text(first['name']);
          if (name != null) {
            _profileName = name;
            return name;
          }
        }
      }
    } catch (_) {
      // Fall through to the connection's profile id hint.
    }
    final fallback = connectionConfig.profileId.trim();
    if (fallback.isNotEmpty) {
      _profileName = fallback;
      return fallback;
    }
    return null;
  }

  // ----------------------------------------------------------------- commands

  Future<void> loadCommands() async {
    if (status.connection != 'connected') {
      commandsCatalog = HermesCommandsCatalog.empty;
      commandsError = null;
      return;
    }
    commandsLoading = true;
    commandsError = null;
    _notify();
    try {
      final result = await _gatewayRequest('commands.catalog', {if (_sessionId != null) 'session_id': _sessionId});
      commandsCatalog = HermesCommandsCatalog.fromMap(result, hiddenNames: _hiddenCatalogCommands.toSet());
      commandsError = null;
    } catch (failure) {
      commandsError = _describe(failure);
    } finally {
      commandsLoading = false;
      _notify();
    }
  }

  // ------------------------------------------------------------------ history

  void _beginSessionAction() {
    sessionBusy = true;
    _sessionActionDone = Completer<void>();
  }

  void _finishSessionAction() {
    sessionBusy = false;
    final done = _sessionActionDone;
    _sessionActionDone = null;
    if (done != null && !done.isCompleted) done.complete();
  }

  Future<void> _waitForSessionAction() async {
    while (_sessionActionDone != null) {
      final done = _sessionActionDone!;
      await done.future;
      if (identical(_sessionActionDone, done)) break;
    }
  }

  /// Loads one page of stored sessions according to the canonical Hermes
  /// Desktop/TUI `session.list` protocol (`scope: stored`, `picker: true`,
  /// optional server-side title/id `query` and `cursor`). Older gateways fall
  /// back to the legacy list and local filtering.
  Future<void> loadSessions({String? query, bool loadMore = false, bool silent = false}) async {
    if (status.connection != 'connected') {
      if (!silent) {
        sessionsError = '尚未连接 Hermes';
        _notify();
      }
      return;
    }
    if (loadMore && (sessionsLoading || sessionsNextCursor == null)) return;
    final q = loadMore ? sessionsQuery : (query ?? '').trim();
    if (!loadMore && q.length > 200) {
      if (!silent) {
        sessionsError = '搜索内容过长，请控制在 200 个字符以内';
        _notify();
      }
      return;
    }
    if (!loadMore) sessionsQuery = q;
    final seq = loadMore ? _sessionsLoadSeq : ++_sessionsLoadSeq;
    final cursor = loadMore ? sessionsNextCursor : null;

    const pageSize = 40;
    sessionsLoading = true;
    if (!loadMore && !silent) sessionsError = null;
    _notify();
    try {
      final canonical = status.canonical != false;
      var usedLegacy = !canonical;
      final liveRows = <HermesSessionSummary>[];
      var storedRows = <HermesSessionSummary>[];
      Map<Object?, Object?>? storedResult;
      if (canonical) {
        final storedParams = <String, Object?>{'scope': 'stored', 'limit': pageSize, 'picker': true};
        if (q.isNotEmpty) storedParams['query'] = q;
        if (cursor != null) storedParams['cursor'] = cursor;
        try {
          if (loadMore) {
            storedResult = await _gatewayRequest('session.list', storedParams);
          } else {
            final results = await Future.wait([
              _gatewayRequest('session.list', {'scope': 'live', 'limit': pageSize, 'picker': true}),
              _gatewayRequest('session.list', storedParams),
            ]);
            liveRows.addAll(_parseSessionRows(results[0]));
            storedResult = results[1];
          }
          storedRows = _parseSessionRows(storedResult);
        } catch (failure) {
          if (!_isUnsupportedListFailure(failure)) rethrow;
          final fallback = await _gatewayRequest('session.list', {'limit': pageSize});
          usedLegacy = true;
          storedResult = fallback;
          storedRows = _parseSessionRows(fallback);
        }
      } else {
        final fallback = await _gatewayRequest('session.list', {'limit': pageSize});
        storedResult = fallback;
        storedRows = _parseSessionRows(fallback);
      }
      if (seq != _sessionsLoadSeq || status.connection != 'connected') return;

      if (q.isNotEmpty) {
        if (usedLegacy) {
          storedRows = storedRows.where((row) => row.matchesQuery(q)).toList();
        } else if (!loadMore) {
          // Live scope has no server-side title/id query; mirror the stored
          // picker's title/id (plus compact title) matching locally.
          liveRows.removeWhere((row) => !row.matchesPickerQuery(q));
        }
      }
      if (loadMore) {
        final seen = <String>{};
        for (final row in sessions) {
          _rememberSessionKeys(seen, row);
        }
        final merged = [...sessions];
        for (final row in storedRows) {
          if (row.id.isEmpty || _isSessionSeen(seen, row)) continue;
          _rememberSessionKeys(seen, row);
          merged.add(row);
        }
        sessions = _sortSessions(merged);
      } else {
        final seen = <String>{};
        final merged = <HermesSessionSummary>[];
        for (final row in [...liveRows, ...storedRows]) {
          if (row.id.isEmpty || _isSessionSeen(seen, row)) continue;
          _rememberSessionKeys(seen, row);
          merged.add(row);
        }
        sessions = _sortSessions(merged);
      }
      sessionsNextCursor = usedLegacy ? null : _text(storedResult['next_cursor']);
      sessionsLoaded = true;
      sessionsError = null;
    } catch (failure) {
      if (seq != _sessionsLoadSeq) return;
      if (loadMore && _isStaleCursorFailure(failure)) {
        sessionsNextCursor = null;
        await loadSessions(query: sessionsQuery, silent: silent);
        return;
      }
      if (!silent) {
        sessionsError = _describe(failure);
      } else if (sessions.isEmpty) {
        sessionsLoaded = false;
      }
    } finally {
      if (seq == _sessionsLoadSeq) {
        sessionsLoading = false;
        _notify();
      }
    }
  }

  List<HermesSessionSummary> _sortSessions(Iterable<HermesSessionSummary> rows) {
    final pinned = <HermesSessionSummary>[];
    final rest = <HermesSessionSummary>[];
    for (final row in rows) {
      (row.pinned ? pinned : rest).add(row);
    }
    return List.unmodifiable([...pinned, ...rest]);
  }

  bool _isStaleCursorFailure(Object failure) {
    final reason = _rpcReason(failure).toLowerCase();
    if (reason.contains('cursor')) return true;
    if (reason != 'invalid_params' && reason != 'not_found') return false;
    final data = _rpcData(failure);
    final field = (_text(data['field']) ?? '').toLowerCase();
    if (field.contains('cursor')) return true;
    final fields = data['fields'];
    if (fields is List && fields.any((item) => item.toString().toLowerCase().contains('cursor'))) return true;
    if (fields is Map && fields.keys.any((key) => key.toString().toLowerCase().contains('cursor'))) return true;
    return false;
  }

  void _rememberSessionKeys(Set<String> seen, HermesSessionSummary row) {
    seen.add(row.id);
    seen.add(row.sessionId);
    final resolved = row.resolvedId;
    if (resolved != null && resolved.isNotEmpty) seen.add(resolved);
  }

  bool _isSessionSeen(Set<String> seen, HermesSessionSummary row) {
    if (seen.contains(row.id) || seen.contains(row.sessionId)) return true;
    final resolved = row.resolvedId;
    return resolved != null && resolved.isNotEmpty && seen.contains(resolved);
  }

  List<HermesSessionSummary> _parseSessionRows(Map<Object?, Object?> result) {
    final rows = <HermesSessionSummary>[];
    final rawRows = result['sessions'];
    if (rawRows is! List) return rows;
    for (final raw in rawRows) {
      if (raw is! Map) continue;
      final row = HermesSessionSummary.fromMap(raw.cast<Object?, Object?>());
      if (row.id.isEmpty) continue;
      rows.add(row);
    }
    return rows;
  }

  bool _isUnsupportedListFailure(Object failure) {
    final code = _rpcCode(failure);
    final reason = _rpcReason(failure).toLowerCase();
    if (reason == 'invalid_params') {
      // A fielded invalid_params (bad/too-long query or stale cursor) is a
      // validation refusal, not proof of an older gateway without stored scope.
      final data = _rpcData(failure);
      final field = _text(data['field']);
      final fields = data['fields'];
      final hasField = field != null || (fields is List && fields.isNotEmpty) || (fields is Map && fields.isNotEmpty);
      return !hasField;
    }
    return reason == 'method_not_found' ||
        reason == 'unsupported_command' ||
        reason.contains('method not found') ||
        reason.contains('unknown method') ||
        code == 4018 ||
        code == -32601 ||
        code == -32602;
  }

  /// Restores a stored or live session with the canonical `session.resume`
  /// snapshot (transcript, fences, model/approval info and pending prompts).
  Future<bool> resumeSession(String sessionId) async {
    if (sessionBusy) return false;
    if (commandRunning || modelBusy || modelConfirmation != null) {
      sessionActionError = '请先完成或取消当前操作后再切换会话';
      _notify();
      return false;
    }
    _beginSessionAction();
    _resumingSession = true;
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      return await _resumeSessionInternal(sessionId);
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _resumingSession = false;
      _finishSessionAction();
      _notify();
    }
  }

  /// Renames the current session or a stored history row through the Desktop
  /// `session.title` operation. Cold stored rows are briefly attached with a
  /// temporary consumer so the runtime id can be targeted without moving the
  /// foreground lease.
  Future<bool> renameSession(String sessionId, String title) async {
    final trimmed = title.trim();
    if (trimmed.isEmpty) {
      sessionActionError = '标题不能为空';
      _notify();
      return false;
    }
    if (sessionBusy) return false;
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      if (_isCurrentHistoryId(sessionId)) {
        await _renameCurrentSessionTitle(trimmed);
        return true;
      }
      if (status.canonical == false) {
        throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 连接不支持重命名历史会话');
      }
      final consumer = _newTemporaryConsumer();
      final snapshot = await _gatewayRequest('session.resume', {
        'session_id': sessionId,
        ..._profileFields(),
      }, consumer: consumer);
      final runtimeId = _snapshotRuntimeId(snapshot, sessionId);
      try {
        final result = await _gatewayRequest('session.title', {
          'session_id': runtimeId,
          'title': trimmed,
          ..._profileFields(),
        });
        _applyLocalSessionTitle(sessionId, _text(result['title']) ?? trimmed);
        return true;
      } finally {
        await _detachConsumer(runtimeId, consumer);
      }
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  /// Renames the current fresh draft (no server session yet): creating the live
  /// session on demand and using `session.title`, which persists the titled row.
  Future<bool> renameProvisionalSession(String title) async {
    final trimmed = title.trim();
    if (trimmed.isEmpty) {
      sessionActionError = '标题不能为空';
      _notify();
      return false;
    }
    if (sessionBusy) return false;
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      final saved = await _renameCurrentSessionTitle(trimmed);
      _upsertCurrentSessionSummary(title: saved);
      return true;
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  Future<String> _renameCurrentSessionTitle(String title) async {
    await _ensureSession();
    final runtimeId = _sessionId;
    if (runtimeId == null) {
      throw const HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
    }
    final result = await _gatewayRequest('session.title', {
      'session_id': runtimeId,
      'title': title,
      ..._profileFields(),
    });
    final saved = _text(result['title']) ?? title;
    _applyLocalSessionTitle(_storedSessionId ?? runtimeId, saved);
    return saved;
  }

  void _upsertCurrentSessionSummary({required String title}) {
    final runtimeId = _sessionId;
    final storedId = _storedSessionId ?? runtimeId;
    if (storedId == null) return;
    final ids = <String>{storedId, ?runtimeId};
    final index = sessions.indexWhere((row) => _rowMatchesAnyId(row, ids));
    final now = DateTime.now().millisecondsSinceEpoch / 1000;
    if (index >= 0) {
      final row = sessions[index];
      final next = [...sessions];
      next[index] = row.copyWith(title: title);
      sessions = _sortSessions(next);
      return;
    }
    sessions = _sortSessions([
      HermesSessionSummary(
        id: storedId,
        sessionId: runtimeId ?? storedId,
        resolvedId: runtimeId,
        rootTitle: title,
        title: title,
        source: 'gui',
        startedAt: now,
        lastActiveAt: now,
        messageCount: 0,
      ),
      ...sessions,
    ]);
  }

  /// Pins or unpins a session through the Desktop `session.sidebar` operation.
  Future<bool> setSessionPinned(String sessionId, bool pinned) async {
    if (sessionBusy) return false;
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      if (_isCurrentHistoryId(sessionId)) {
        await _ensureSession();
        final runtimeId = _sessionId;
        if (runtimeId == null) {
          throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话');
        }
        final result = await _gatewayRequest('session.sidebar', {
          'session_id': runtimeId,
          'pinned': pinned,
          ..._profileFields(),
        });
        final saved = result['pinned'] is bool ? result['pinned'] as bool : pinned;
        _applyLocalSessionPin(_storedSessionId ?? runtimeId, saved);
        return true;
      }
      if (status.canonical == false) {
        throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 连接不支持置顶历史会话');
      }
      final consumer = _newTemporaryConsumer();
      final snapshot = await _gatewayRequest('session.resume', {
        'session_id': sessionId,
        ..._profileFields(),
      }, consumer: consumer);
      final runtimeId = _snapshotRuntimeId(snapshot, sessionId);
      try {
        final result = await _gatewayRequest('session.sidebar', {
          'session_id': runtimeId,
          'pinned': pinned,
          ..._profileFields(),
        });
        final saved = result['pinned'] is bool ? result['pinned'] as bool : pinned;
        _applyLocalSessionPin(sessionId, saved);
        return true;
      } finally {
        await _detachConsumer(runtimeId, consumer);
      }
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  /// Deletes a session through the Desktop `session.delete` operation. Cold
  /// stored rows are briefly attached with a temporary consumer so the
  /// runtime id can be targeted; the Node adapter owns mutation identity and
  /// revision fencing.
  Future<bool> deleteSession(String sessionId) async {
    if (sessionBusy) return false;
    final wasCurrent = _isCurrentHistoryId(sessionId);
    final row = _findLocalSession(sessionId);
    if ((wasCurrent && turnRunning) || (!wasCurrent && row?.running == true)) {
      sessionActionError = '会话正在运行，请先停止任务再删除会话';
      _notify();
      return false;
    }
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      if (wasCurrent && _sessionId != null) {
        await _gatewayRequest('session.delete', {'session_id': _sessionId, ..._profileFields()});
      } else {
        final consumer = _newTemporaryConsumer();
        final snapshot = await _gatewayRequest('session.resume', {
          'session_id': sessionId,
          ..._profileFields(),
        }, consumer: consumer);
        final runtimeId = _snapshotRuntimeId(snapshot, sessionId);
        try {
          await _gatewayRequest('session.delete', {'session_id': runtimeId, ..._profileFields()});
        } finally {
          await _detachConsumer(runtimeId, consumer);
        }
      }
      _completeLocalDelete(sessionId, wasCurrent: wasCurrent);
      return true;
    } catch (failure) {
      if (_isNotFoundFailure(failure)) {
        // Already deleted elsewhere: treat as idempotent success and drop the
        // stale local row instead of leaving a ghost behind.
        _completeLocalDelete(sessionId, wasCurrent: wasCurrent);
        return true;
      }
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  void _completeLocalDelete(String sessionId, {required bool wasCurrent}) {
    _removeLocalSession(sessionId);
    sessionsNextCursor = null;
    if (!wasCurrent) return;
    final runtimeId = _sessionId;
    if (runtimeId != null) _retiredSessionIds.add(runtimeId);
    _sessionSwitchSeq++;
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _executionGeneration = null;
    turnRunning = false;
    sessionYolo = false;
    modelConfirmation = null;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
    pendingImages = const [];
    sendingImages = false;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
    _resetDesktopState();
    messages.clear();
    error = null;
    _add(HermesChatRole.notice, '会话已删除');
  }

  HermesSessionSummary? _findLocalSession(String sessionId) {
    for (final row in sessions) {
      if (row.id == sessionId || row.sessionId == sessionId || row.resolvedId == sessionId) return row;
    }
    return null;
  }

  bool _isNotFoundFailure(Object failure) {
    final reason = _rpcReason(failure).toLowerCase();
    final code = _rpcCode(failure);
    if (reason == 'not_found' || reason.contains('not found') || reason.contains('session not found')) return true;
    if (code == 4001 || code == 4007 || code == 404) return true;
    return false;
  }

  /// Renders a session transcript via the canonical `session.export` RPC
  /// (format `md`/`json`/`html`). Stored rows are briefly attached for the
  /// call and detached afterwards; the client is responsible for saving or
  /// sharing the returned content.
  Future<HermesSessionExport?> exportSession(String sessionId, {String format = 'md', bool redact = false}) async {
    if (sessionBusy) return null;
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      if (status.canonical == false) {
        throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 连接不支持导出会话');
      }
      if (sessionId.trim().isEmpty) {
        throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话，先发送一条消息再导出');
      }
      final isCurrent = _isCurrentHistoryId(sessionId);
      late String runtimeId;
      String? detachId;
      String? detachConsumer;
      if (isCurrent) {
        final id = _sessionId;
        if (id == null) {
          throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话，先发送一条消息再导出');
        }
        runtimeId = id;
      } else {
        detachConsumer = _newTemporaryConsumer();
        final snapshot = await _gatewayRequest('session.resume', {
          'session_id': sessionId,
          ..._profileFields(),
        }, consumer: detachConsumer);
        runtimeId = _snapshotRuntimeId(snapshot, sessionId);
        detachId = runtimeId;
      }
      try {
        final result = await _gatewayRequest('session.export', {
          'session_id': runtimeId,
          'format': format,
          'redact': redact,
        });
        final content = _text(result['content']) ?? '';
        if (content.isEmpty) {
          throw const HermesRuntimeException('EXPORT_EMPTY', '导出的会话内容为空');
        }
        return HermesSessionExport(
          format: _text(result['format']) ?? format,
          filename: _text(result['filename']) ?? 'hermes_session.$format',
          content: content,
        );
      } finally {
        if (detachId != null && detachConsumer != null) {
          await _detachConsumer(detachId, detachConsumer);
        }
      }
    } catch (failure) {
      sessionActionError = _isNotFoundFailure(failure) ? '会话不存在或尚未落库，无法导出' : _describe(failure);
      return null;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  /// Clears the current conversation locally. The next prompt creates a fresh
  /// Hermes session; no slash command has to be typed.
  Future<void> runNewConversation() async {
    await _waitForSessionAction();
    _sessionSwitchSeq++;
    final previousRuntimeId = _sessionId;
    if (previousRuntimeId != null) {
      unawaited(_detachConsumer(previousRuntimeId, HermesGatewayClient.defaultConsumer, endReason: 'tui_close'));
    }
    if (_sessionId != null) _retiredSessionIds.add(_sessionId!);
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _executionGeneration = null;
    turnRunning = false;
    sessionYolo = false;
    modelConfirmation = null;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
    pendingImages = const [];
    sendingImages = false;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
    _resetDesktopState();
    messages.clear();
    error = null;
    _add(HermesChatRole.notice, '已新建会话');
    _notify();
  }

  Future<void> runStopCommand() async {
    if (!turnRunning) {
      _add(HermesChatRole.notice, '当前没有正在运行的任务');
      _notify();
      return;
    }
    await stopTurn();
  }

  Future<void> runCompress({String? focus}) async {
    if (commandRunning) return;
    commandRunning = true;
    _notify();
    try {
      await _ensureConnected();
      if (_sessionId == null) {
        _add(HermesChatRole.notice, '当前还没有会话，先发送一条消息再压缩上下文');
        return;
      }
      final trimmed = focus?.trim() ?? '';
      final result = await _gatewayRequest('session.compress', {
        'session_id': _sessionId,
        if (trimmed.isNotEmpty) 'focus_topic': trimmed,
        ..._profileFields(),
      });
      final status = _text(result['status']);
      if (status == 'cancelled') {
        _add(HermesChatRole.notice, '已取消压缩');
        return;
      }
      final lines = _strings(result['lines']);
      final hostAck = _map(result['host_ack']);
      final text = lines.isNotEmpty
          ? lines.join('\n')
          : _text(result['summary']) ??
                _text(result['message']) ??
                _text(result['note']) ??
                _text(result['output']) ??
                _text(hostAck['output']);
      if (text != null) {
        _add(HermesChatRole.command, text, label: '/compress');
      } else if (status == 'noop' || status == 'nothing') {
        _add(HermesChatRole.notice, '没有可压缩的上下文');
      } else {
        _add(HermesChatRole.notice, '已压缩较早的上下文');
      }
    } catch (failure) {
      _add(HermesChatRole.error, _describe(failure));
    } finally {
      commandRunning = false;
      _notify();
    }
  }

  Future<void> runSetTitle(String title) async {
    if (commandRunning) return;
    final trimmed = title.trim();
    if (trimmed.isEmpty) {
      _add(HermesChatRole.error, '标题不能为空');
      _notify();
      return;
    }
    commandRunning = true;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _gatewayRequest('session.title', {
        'session_id': _sessionId,
        'title': trimmed,
        ..._profileFields(),
      });
      final savedTitle = _text(result['title']) ?? trimmed;
      _applyLocalSessionTitle(_storedSessionId ?? _sessionId, savedTitle);
      _add(HermesChatRole.notice, '会话标题已更新：$savedTitle');
    } catch (failure) {
      _add(HermesChatRole.error, _describe(failure));
    } finally {
      commandRunning = false;
      _notify();
    }
  }

  /// Runs a catalog command selected from the palette, translating structured
  /// Hermes directives into chat output, composer prefill, or an auto-submitted
  /// prompt.
  Future<void> runCatalogCommand(HermesCommandInfo command, {String? arg}) async {
    if (commandRunning) return;
    commandRunning = true;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      var effective = command;
      var argument = arg?.trim() ?? '';
      var preferSlash = command.slashExec;
      var depth = 0;
      while (depth < 4) {
        depth++;
        Map<Object?, Object?> result;
        try {
          result = preferSlash ? await _runSlash(effective, argument) : await _runDispatch(effective, argument);
        } catch (failure) {
          final code = _rpcCode(failure);
          final reason = _rpcReason(failure);
          final canFallback = code == 4018 || (code == 4001 && reason == 'unsupported_command');
          if (!canFallback) rethrow;
          result = preferSlash ? await _runDispatch(effective, argument) : await _runSlash(effective, argument);
        }
        final type = _text(result['type']);
        if (type == 'alias') {
          final target = _text(result['target']);
          if (target == null) {
            _add(HermesChatRole.command, '别名没有指向可用命令', label: effective.name);
            return;
          }
          final nextName = target.startsWith('/') ? target : '/$target';
          effective = HermesCommandInfo(
            name: nextName,
            description: effective.description,
            category: effective.category,
          );
          preferSlash = false;
          continue;
        }
        final directive = _applyCommandResult(effective, result);
        if (directive != null) {
          if (turnRunning) {
            _add(HermesChatRole.error, '当前有任务正在运行，请等待完成或先停止任务');
            return;
          }
          commandRunning = false;
          _notify();
          await send(directive.message, display: directive.display);
          return;
        }
        return;
      }
      _add(HermesChatRole.error, '命令别名层级过深，已停止执行');
    } catch (failure) {
      _add(HermesChatRole.error, _describe(failure));
      // Silent fallback when the first route was refused with 4018: preserve a
      // readable error instead of a raw JSON-RPC code.
    } finally {
      commandRunning = false;
      _notify();
    }
  }

  Future<Map<Object?, Object?>> _runSlash(HermesCommandInfo command, String arg) {
    final line = arg.isEmpty ? command.name : '${command.name} $arg';
    return _gatewayRequest('slash.exec', {'session_id': _sessionId, 'command': line});
  }

  Future<Map<Object?, Object?>> _runDispatch(HermesCommandInfo command, String arg) {
    return _gatewayRequest('command.dispatch', {'name': command.bareName, 'arg': arg, 'session_id': _sessionId});
  }

  ({String message, String? display})? _applyCommandResult(HermesCommandInfo command, Map<Object?, Object?> result) {
    final type = _text(result['type']);
    final notice = _text(result['notice']);
    final warning = _text(result['warning']);
    final output = _text(result['output']);
    final message = _text(result['message']);
    final display = _text(result['display']);

    switch (type) {
      case 'prefill':
        if (message != null) prefillText = message;
        if (notice != null) _add(HermesChatRole.notice, notice);
        if (warning != null) _add(HermesChatRole.notice, warning);
        return null;
      case 'send':
      case 'skill':
        if (message == null) {
          _add(HermesChatRole.error, '命令 ${command.name} 没有返回可发送的内容');
          return null;
        }
        final bubble = display ?? notice ?? message;
        return (message: message, display: bubble);
      case 'exec':
      case 'plugin':
        final body = output ?? notice ?? warning ?? '命令已执行';
        _add(HermesChatRole.command, body, label: command.name);
        return null;
      default:
        final parts = <String>[];
        if (output != null) parts.add(output);
        if (notice != null && notice != output) parts.add(notice);
        if (warning != null && warning != output) parts.add(warning);
        final body = parts.isNotEmpty ? parts.join('\n\n') : '命令已执行';
        _add(HermesChatRole.command, body, label: command.name);
        return null;
    }
  }

  // ---------------------------------------------------------------- approvals

  Future<void> loadApprovalSettings({bool silent = false}) async {
    if (status.connection != 'connected') return;
    try {
      final mode = await _gatewayRequest('config.get', {'key': 'approvals.mode'});
      final modeValue = _text(mode['value']);
      if (modeValue != null) approvalMode = modeValue;
      approvalModeLoaded = true;
      if (_sessionId != null) {
        final yolo = await _gatewayRequest('config.get', {'session_id': _sessionId, 'key': 'yolo'});
        sessionYolo = _truthyValue(yolo['value']);
      } else {
        sessionYolo = false;
      }
      approvalError = null;
    } catch (failure) {
      if (!silent) approvalError = _describe(failure);
    } finally {
      _notify();
    }
  }

  Future<bool> setApprovalMode(String mode) async {
    if (approvalBusy) return false;
    approvalBusy = true;
    approvalError = null;
    _notify();
    try {
      await _ensureConnected();
      final result = await _gatewayRequest('config.set', {'key': 'approvals.mode', 'value': mode});
      final value = _text(result['value']);
      approvalMode = value ?? mode;
      approvalModeLoaded = true;
      await loadApprovalSettings(silent: true);
      return true;
    } catch (failure) {
      approvalError = _describe(failure);
      return false;
    } finally {
      approvalBusy = false;
      _notify();
    }
  }

  Future<bool> setSessionYolo(bool enabled) async {
    if (approvalBusy) return false;
    approvalBusy = true;
    approvalError = null;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _gatewayRequest('config.set', {
        'session_id': _sessionId,
        'key': 'yolo',
        'value': enabled ? 'on' : 'off',
      });
      sessionYolo = _truthyValue(result['value']);
      _add(HermesChatRole.notice, sessionYolo ? '已为本会话开启自动批准（仅当前会话生效）' : '已关闭本会话自动批准');
      return true;
    } catch (failure) {
      approvalError = _describe(failure);
      return false;
    } finally {
      approvalBusy = false;
      _notify();
    }
  }

  Future<void> loadPendingApprovals() async {
    _applyDesktopPrompts(_desktopStateRaw?['prompts']);
    _notify();
  }

  // -------------------------------------------------------------- session rpc

  Future<Map<Object?, Object?>> _gatewayRequest(
    String method,
    Map<String, Object?> params, {
    String? consumer,
    String? display,
  }) async {
    final result = await _gateway.callWithConsumer(method, params, consumer: consumer, display: display);
    return result.cast<Object?, Object?>();
  }

  Map<String, Object?> _profileFields() {
    final profile = _desktopProfile;
    if (profile == null || profile.isEmpty || profile == 'default') return const <String, Object?>{};
    return {'profile': profile};
  }

  Future<Map<Object?, Object?>> _sessionModel(Map<String, Object?> payload, {String? confirm}) async {
    await _ensureSession();
    final runtimeId = _sessionId;
    if (runtimeId == null) {
      throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话');
    }
    return _gatewayRequest('session.model', {
      'session_id': runtimeId,
      'payload': payload,
      'confirm': ?confirm,
      ..._profileFields(),
    });
  }

  String _newTemporaryConsumer() => 'flutter-temp-${++_temporaryConsumerSeq}';

  String _snapshotRuntimeId(Map<Object?, Object?> snapshot, String fallback) {
    final desktop = _map(snapshot['desktopState']);
    return _text(desktop['session_id']) ?? _text(snapshot['session_id']) ?? fallback;
  }

  Future<void> _ensureConnected() async {
    if (status.connection == 'connected') return;
    if (!starting) await startRuntime();
    final deadline = DateTime.now().add(const Duration(minutes: 3));
    while (DateTime.now().isBefore(deadline)) {
      status = await _client.status();
      _notify();
      if (status.connection == 'connected') return;
      if (status.connection == 'error') {
        throw HermesRuntimeException('CONNECT_FAILED', status.error ?? '连接 Hermes 失败');
      }
      if (status.phase == HermesRuntimePhase.error) {
        throw HermesRuntimeException('RUNTIME_ERROR', status.error ?? '本机 Hermes 启动失败');
      }
      await Future<void>.delayed(const Duration(seconds: 1));
    }
    throw HermesRuntimeException('CONNECT_TIMEOUT', '等待 Hermes 连接超时');
  }

  Future<void> _waitForConnection() async {
    final deadline = DateTime.now().add(const Duration(minutes: 3));
    while (DateTime.now().isBefore(deadline)) {
      status = await _client.status();
      _notify();
      if (status.connection == 'connected') return;
      if (status.connection == 'error') {
        throw HermesRuntimeException('CONNECT_FAILED', status.error ?? '连接 Hermes 失败');
      }
      if (status.phase == HermesRuntimePhase.error) {
        throw HermesRuntimeException('RUNTIME_ERROR', status.error ?? '本机 Hermes 启动失败');
      }
      await Future<void>.delayed(const Duration(seconds: 1));
    }
    throw HermesRuntimeException('CONNECT_TIMEOUT', '等待 Hermes 连接超时');
  }

  Future<void> _ensureSession() {
    if (_sessionId != null) return Future<void>.value();
    final pending = _ensureSessionInFlight;
    if (pending != null) return pending;
    final future = _createSession();
    _ensureSessionInFlight = future;
    _notify();
    return future.whenComplete(() {
      if (identical(_ensureSessionInFlight, future)) {
        _ensureSessionInFlight = null;
        _notify();
      }
    });
  }

  Future<void> _createSession() async {
    final seq = _sessionSwitchSeq;
    final params = <String, Object?>{'source': 'gui'};
    final cwd = connectionConfig.effectiveCwd;
    if (cwd.isNotEmpty) params['cwd'] = cwd;
    final result = await _gatewayRequest('session.create', params);
    final desktop = _map(result['desktopState']);
    final id = _text(desktop['session_id']) ?? _text(result['session_id']);
    if (id == null) {
      throw const HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
    }
    if (seq != _sessionSwitchSeq) {
      _discardStaleForegroundAttachment(id, endReason: 'tui_close');
      throw const HermesRuntimeException('SESSION_SWITCHED', '会话状态已切换，请重试');
    }
    _sessionId = id;
    _sessionSwitchSeq++;
    final info = _map(result['info']);
    _storedSessionId =
        _text(desktop['stored_session_id']) ??
        _text(result['stored_session_id']) ??
        _text(result['session_key']) ??
        _text(info['stored_session_id']) ??
        id;
    _sessionTitle = null;
    _executionGeneration = null;
    final infoMode = _text(info['approval_mode']);
    if (infoMode != null) {
      approvalMode = infoMode;
      approvalModeLoaded = true;
    }
    sessionYolo = info['yolo'] == true;
    _applyDesktopResultSnapshot(result, resetLocalQueue: true);
    _notify();
  }

  bool _isCurrentHistoryId(String id) {
    if (id == _storedSessionId || id == _sessionId) return true;
    for (final row in sessions) {
      if (row.id == id || row.sessionId == id || row.resolvedId == id) {
        return isCurrentSession(row);
      }
    }
    return false;
  }

  bool _rowMatchesAnyId(HermesSessionSummary row, Iterable<String> ids) {
    for (final id in ids) {
      if (id.isNotEmpty && (row.id == id || row.sessionId == id || row.resolvedId == id)) return true;
    }
    return false;
  }

  void _applyLocalSessionTitle(String? sessionId, String title) {
    if (sessionId == null) return;
    var changed = false;
    final next = sessions.map((row) {
      final matches = row.id == sessionId || row.sessionId == sessionId || row.resolvedId == sessionId;
      if (!matches) return row;
      changed = true;
      return row.copyWith(title: title);
    }).toList();
    if (changed) sessions = _sortSessions(next);
  }

  void _applyLocalSessionPin(String sessionId, bool pinned) {
    var changed = false;
    final next = sessions.map((row) {
      final matches = row.id == sessionId || row.sessionId == sessionId || row.resolvedId == sessionId;
      if (!matches) return row;
      changed = true;
      return row.copyWith(pinned: pinned);
    }).toList();
    if (changed) sessions = _sortSessions(next);
  }

  void _removeLocalSession(String sessionId) {
    sessions = List.unmodifiable(
      sessions.where((row) => row.id != sessionId && row.sessionId != sessionId && row.resolvedId != sessionId),
    );
  }

  Future<void> _detachConsumer(String runtimeId, String consumer, {String? endReason}) async {
    try {
      await _gatewayRequest('session.detach', {
        'session_id': runtimeId,
        'end_reason': ?endReason,
        ..._profileFields(),
      }, consumer: consumer);
    } catch (_) {
      // Best-effort consumer release; the session itself is unaffected.
    }
  }

  void _discardStaleForegroundAttachment(String runtimeId, {String? endReason}) {
    if (_sessionId == runtimeId) return;
    unawaited(_detachConsumer(runtimeId, HermesGatewayClient.defaultConsumer, endReason: endReason));
  }

  Future<bool> _resumeSessionInternal(String sessionId) async {
    final seq = ++_sessionSwitchSeq;
    final previousRuntimeId = _sessionId;
    final previousStoredId = _storedSessionId;
    final sameTarget = previousRuntimeId != null && (sessionId == previousRuntimeId || sessionId == previousStoredId);
    if (previousRuntimeId != null && !sameTarget) {
      // Releasing the foreground consumer before attaching its replacement keeps
      // `session.detach` from racing with the new session under the same name.
      await _detachConsumer(previousRuntimeId, HermesGatewayClient.defaultConsumer, endReason: 'tui_close');
      if (seq != _sessionSwitchSeq || status.connection != 'connected') return false;
    }

    final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId, ..._profileFields()});
    final desktop = _map(snapshot['desktopState']);
    final runtimeId = _text(desktop['session_id']) ?? _text(snapshot['session_id']) ?? sessionId;
    final snapshotInfo = _map(snapshot['info']);
    if (seq != _sessionSwitchSeq || status.connection != 'connected') {
      // A newer session transition superseded this resume: release the viewer
      // hold it acquired instead of leaking a live attachment.
      _discardStaleForegroundAttachment(runtimeId);
      return false;
    }

    final storedId =
        _text(desktop['stored_session_id']) ??
        _text(snapshot['stored_session_id']) ??
        _text(snapshot['session_key']) ??
        _text(snapshot['resumed']) ??
        _text(snapshotInfo['stored_session_id']) ??
        sessionId;

    if (previousRuntimeId != null && previousRuntimeId != runtimeId) {
      _retiredSessionIds.add(previousRuntimeId);
    }
    _retiredSessionIds.remove(runtimeId);

    final infoMode = _text(snapshotInfo['approval_mode']);
    final infoYolo = snapshotInfo['yolo'] == true;
    _sessionId = runtimeId;
    _storedSessionId = storedId;
    _sessionTitle = null;
    _executionGeneration = null;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    _resetDesktopState();
    messages.clear();
    error = null;
    prefillText = null;
    sessionYolo = infoYolo;
    if (infoMode != null) {
      approvalMode = infoMode;
      approvalModeLoaded = true;
    }
    modelConfirmation = null;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();

    _applyDesktopResultSnapshot(snapshot, resetLocalQueue: true);
    if (_desktopStateRaw != null) {
      turnRunning = _desktopStateRaw?['busy'] == true;
    }
    if (_sessionTitle != null) {
      _applyLocalSessionTitle(storedId, _sessionTitle!);
    }
    _notify();
    return true;
  }

  void _applyDesktopResultSnapshot(Map<Object?, Object?> result, {bool resetLocalQueue = false}) {
    final desktop = _map(result['desktopState']);
    if (desktop.isNotEmpty && desktop['state'] is Map) {
      _applyDesktopSnapshotData(desktop, resetLocalQueue: resetLocalQueue);
    } else {
      _applyDesktopQueue();
      _rebuildMessages();
    }
  }

  Future<void> _loadBackendState() async {
    if (status.connection != 'connected') return;
    if (_backendLoadInFlight) {
      _backendLoadAgain = true;
      return;
    }
    _backendLoadInFlight = true;
    try {
      do {
        _backendLoadAgain = false;
        await Future.wait([loadModels(silent: true), loadCommands(), loadApprovalSettings(silent: true)]);
        await loadSessions(query: sessionsQuery, silent: true);
      } while (_backendLoadAgain && status.connection == 'connected');
    } finally {
      _backendLoadInFlight = false;
    }
  }

  void _resetBackendState({required bool clearMessages}) {
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _executionGeneration = null;
    turnRunning = false;
    sessionYolo = false;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    _retiredSessionIds.clear();
    _sessionsLoadSeq++;
    _sessionSwitchSeq++;
    sessions = const [];
    sessionsLoading = false;
    sessionsLoaded = false;
    sessionsError = null;
    sessionsNextCursor = null;
    sessionsQuery = '';
    sessionActionError = null;
    sessionBusy = false;
    _connectionEpoch = null;
    _resetDesktopState();
    final pendingAction = _sessionActionDone;
    _sessionActionDone = null;
    if (pendingAction != null && !pendingAction.isCompleted) pendingAction.complete();
    modelProviders = const [];
    currentModel = null;
    currentProvider = null;
    modelsLoaded = false;
    modelsLoading = false;
    modelsError = null;
    modelsNotice = null;
    modelBusy = false;
    modelConfirmation = null;
    commandsCatalog = HermesCommandsCatalog.empty;
    commandsLoading = false;
    commandsError = null;
    commandRunning = false;
    approvalModeLoaded = false;
    approvalMode = 'manual';
    approvalError = null;
    approvalBusy = false;
    prefillText = null;
    pendingImages = const [];
    sendingImages = false;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
    error = null;
    _profileName = null;
    if (clearMessages) messages.clear();
  }

  /// 断线后等待新快照，避免普通补丁让旧会话的分身重新出现。
  void _clearActiveSubagents() {
    _desktopStateRaw?.remove('subagents');
  }

  // -------------------------------------------------------------------- events

  Future<void> _focusNotification(String id) async {
    onFocus?.call();
    await _waitForSessionAction();
    if (_disposed) return;
    if (_sessionId != id && !await resumeSession(id)) {
      error = sessionActionError;
      _notify();
      return;
    }
  }

  void _onEvent(Map<Object?, Object?> event) {
    final eventType = _text(event['type']);
    if (eventType == 'voice.partial' || eventType == 'voice.transcript') {
      _handleVoiceEvent(eventType!, _map(event['payload']).isNotEmpty ? _map(event['payload']) : event);
      return;
    }
    switch (_text(event['type'])) {
      case 'focus':
        final id = _text(event['session_id']);
        if (id != null) unawaited(_focusNotification(id));
        return;
      case 'status':
        final next = event['status'];
        if (next is Map) {
          final wasConnected = status.connection == 'connected';
          status = HermesRuntimeStatus.fromMap(next.cast<Object?, Object?>());
          _connectionEpoch = _epochText(status.epoch);
          if (status.connection != 'connected') _clearActiveSubagents();
          _notify();
          if (!wasConnected && status.connection == 'connected') {
            unawaited(_loadBackendState());
          }
        }
        return;
      case 'bridge':
        _handleBridgeEvent(_text(event['event']) ?? '', _map(event['data']));
        return;
      default:
        // Native interaction mirrors are retired; prompts are rendered from
        // the Desktop snapshot state.
        return;
    }
  }

  void _handleBridgeEvent(String name, Map<Object?, Object?> data) {
    switch (name) {
      case 'voice.partial':
      case 'voice.transcript':
        _handleVoiceEvent(name, data);
        return;
      case 'desktop.changed':
        _applyDesktopChanged(data);
        return;
      case 'connection.state':
        final state = _text(data['state']);
        if (state != null) {
          final wasConnected = status.connection == 'connected';
          final epoch = _epochText(data['epoch']);
          _connectionEpoch = state == 'connected' ? (epoch ?? _epochText(status.epoch)) : null;
          status = status.copyWithConnection(state, epoch: epoch ?? status.epoch);
          if (state != 'connected') _clearActiveSubagents();
          _notify();
          if (!wasConnected && state == 'connected') {
            unawaited(_loadBackendState());
          }
        }
        return;
      default:
        return;
    }
  }

  void _handleVoiceEvent(String name, Map<Object?, Object?> data) {
    final text = _text(data['text']) ?? _text(data['transcript']);
    if (text != null) voiceDraft = text;
    if (name == 'voice.transcript') voiceRecording = false;
    _notify();
  }

  // --------------------------------------------------------- desktop state

  void _resetDesktopState() {
    _stopRequestedGeneration = null;
    _desktopStateRaw = null;
    _desktopEpoch = null;
    _desktopProfile = null;
    _desktopVersion = 0;
    _desktopInitialized = false;
    _desktopSnapshotAgain = false;
    _desktopMessageIds.clear();
    _resetTokenMetrics();
  }

  void _resetTokenMetrics() {
    _lastTokensPerSecond = null;
    _metricsTurnActive = false;
    _tokenBaselineField = null;
    _tokenBaseline = null;
    _idleCumulativeField = null;
    _idleCumulativeTokens = null;
    _activeTurnStartedAt = null;
  }

  (String, double)? _currentCumulativeTokenEntry() {
    final state = _desktopStateRaw;
    if (state == null) return null;
    final usage = _map(state['usage']);
    for (final source in [usage, state]) {
      if (source.isEmpty) continue;
      for (final field in _cumulativeTokenFields) {
        final value = source[field];
        if (value is num && value.isFinite && value >= 0) {
          return (field, value.toDouble());
        }
      }
    }
    return null;
  }

  DateTime? _turnStartedAtFromState() {
    final state = _desktopStateRaw;
    if (state == null) return null;
    final usage = _map(state['usage']);
    for (final source in [state, usage]) {
      if (source.isEmpty) continue;
      final millis = source['turnStartedAt'];
      if (millis is num && millis.isFinite && millis > 0) {
        return DateTime.fromMillisecondsSinceEpoch(millis.round());
      }
      final seconds = source['turn_started_at'];
      if (seconds is num && seconds.isFinite && seconds > 0) {
        return DateTime.fromMillisecondsSinceEpoch((seconds * 1000).round());
      }
    }
    return null;
  }

  double? _currentTurnElapsedSeconds() {
    final start = _activeTurnStartedAt;
    if (start == null) return null;
    final elapsed = DateTime.now().difference(start).inMicroseconds / 1000000;
    if (!elapsed.isFinite || elapsed <= 0) return null;
    return elapsed;
  }

  void _updateTokenBaseline() {
    if (_tokenBaselineField != null && _tokenBaseline != null) return;
    final current = _currentCumulativeTokenEntry();
    if (current == null) return;
    _tokenBaselineField = current.$1;
    _tokenBaseline = current.$2;
  }

  double? _measuredTokensPerSecond() {
    if (!_metricsTurnActive) return null;
    final current = _currentCumulativeTokenEntry();
    if (current == null) return null;
    if (_tokenBaselineField != current.$1) return null;
    final baseline = _tokenBaseline;
    if (baseline == null) return null;
    final delta = current.$2 - baseline;
    if (!delta.isFinite || delta <= 0) return null;
    final elapsed = _currentTurnElapsedSeconds();
    if (elapsed == null) return null;
    final rate = delta / elapsed;
    if (!rate.isFinite || rate <= 0) return null;
    return rate;
  }

  double? _estimatedTokensPerSecond() {
    final elapsed = _currentTurnElapsedSeconds();
    if (elapsed == null || elapsed < 0.2) return null;
    var startIndex = 0;
    var foundUser = false;
    for (var i = messages.length - 1; i >= 0; i--) {
      if (messages[i].role == HermesChatRole.user) {
        startIndex = i + 1;
        foundUser = true;
        break;
      }
    }
    var characters = 0;
    if (foundUser) {
      for (var i = startIndex; i < messages.length; i++) {
        final message = messages[i];
        if (message.role != HermesChatRole.assistant) continue;
        characters += message.text.length + message.reasoning.length;
      }
    } else {
      for (var i = messages.length - 1; i >= 0; i--) {
        if (messages[i].role == HermesChatRole.assistant) {
          characters = messages[i].text.length + messages[i].reasoning.length;
          break;
        }
      }
    }
    if (characters <= 0) return null;
    final rate = characters / 4 / elapsed;
    if (!rate.isFinite || rate <= 0) return null;
    return rate;
  }

  void _syncTokenMetrics({required bool? busy}) {
    if (_desktopStateRaw == null) return;
    if (busy == true) {
      if (!_metricsTurnActive) {
        _lastTokensPerSecond = null;
        _metricsTurnActive = true;
        _activeTurnStartedAt = _turnStartedAtFromState() ?? DateTime.now();
        _tokenBaselineField = null;
        _tokenBaseline = null;
        final entry = _currentCumulativeTokenEntry();
        if (entry != null) {
          _tokenBaselineField = entry.$1;
          // Prefer the last idle cumulative count so tokens emitted before the
          // first busy snapshot are still included in this turn's average.
          if (_idleCumulativeField == entry.$1 && _idleCumulativeTokens != null && _idleCumulativeTokens! <= entry.$2) {
            _tokenBaseline = _idleCumulativeTokens;
          } else {
            _tokenBaseline = entry.$2;
          }
        }
      } else {
        _updateTokenBaseline();
      }
      final current = _measuredTokensPerSecond() ?? _estimatedTokensPerSecond();
      if (current != null && current.isFinite && current > 0) {
        _lastTokensPerSecond = current;
      }
    } else if (busy == false) {
      if (_metricsTurnActive) {
        _updateTokenBaseline();
        final current = _measuredTokensPerSecond() ?? _estimatedTokensPerSecond();
        if (current != null && current.isFinite && current > 0) {
          _lastTokensPerSecond = current;
        }
        _metricsTurnActive = false;
        _tokenBaselineField = null;
        _tokenBaseline = null;
        _activeTurnStartedAt = null;
      }
      final entry = _currentCumulativeTokenEntry();
      if (entry != null) {
        _idleCumulativeField = entry.$1;
        _idleCumulativeTokens = entry.$2;
      }
    }
  }

  void _applyDesktopQueue() {
    final rawQueue = (_desktopStateRaw?['queue'] is List) ? _desktopStateRaw!['queue'] as List : const <Object?>[];
    final parsed = <HermesQueuedPrompt>[];
    final seen = <String>{};
    for (final raw in rawQueue) {
      if (raw is! Map) continue;
      final item = raw.cast<Object?, Object?>();
      final id = _text(item['id']) ?? _text(item['admission_id']);
      if (id == null || !seen.add(id)) continue;
      final status = (_text(item['serverStatus']) ?? _text(item['status']) ?? 'queued').toLowerCase();
      parsed.add(
        HermesQueuedPrompt(
          admissionId: id,
          text: _text(item['text']) ?? '',
          status: status,
          displayTextValue: _text(item['displayText']),
        ),
      );
    }
    queuedPrompts = List.unmodifiable(parsed);
  }

  bool get hasOlderMessages {
    final tail = _desktopStateRaw?['historyTail'];
    return tail is Map && tail['possiblyTruncated'] == true;
  }

  bool get hasOlderHistory => hasOlderMessages;
  bool get canLoadOlderMessages => hasOlderMessages;

  bool loadingOlderMessages = false;

  Future<bool> loadOlderMessages() async {
    final sid = _sessionId;
    if (sid == null || loadingOlderMessages || !hasOlderMessages) return false;
    loadingOlderMessages = true;
    error = null;
    _notify();
    try {
      await _client.bridgeCall('desktop.history', {
        'session_id': sid,
        'older': true,
        if (_desktopProfile != null && _desktopProfile!.isNotEmpty && _desktopProfile != 'default')
          'profile': _desktopProfile,
        if (_desktopEpoch != null) 'epoch': _desktopEpoch,
      });
      return true;
    } catch (failure) {
      error = _describe(failure);
      return false;
    } finally {
      loadingOlderMessages = false;
      _notify();
    }
  }

  Future<bool> loadOlderHistory() => loadOlderMessages();

  String? _epochText(Object? value) {
    if (value == null) return null;
    final text = value.toString();
    return text.isEmpty ? null : text;
  }

  void _applyDesktopSnapshotData(Map<Object?, Object?> data, {bool resetLocalQueue = false}) {
    final state = _map(data['state']);
    final sessionId = _text(data['session_id']);
    if (sessionId != null && _sessionId != null && sessionId != _sessionId) return;
    if (resetLocalQueue) {
      _desktopMessageIds.clear();
    }
    _desktopStateRaw = Map<String, Object?>.from(state);
    _desktopEpoch = _epochText(data['epoch']) ?? _desktopEpoch;
    _desktopProfile = _text(data['profile']) ?? _desktopProfile;
    _desktopVersion = _int(data['version']) ?? 0;
    _desktopInitialized = true;
    final stored = _text(data['stored_session_id']);
    if (stored != null) _storedSessionId = stored;
    _applyDesktopQueue();
    _applyDesktopPrompts(_desktopStateRaw?['prompts']);
    _renderDesktopStateFields();
  }

  Future<void> _readDesktopSnapshot() async {
    if (_desktopSnapshotInFlight) {
      _desktopSnapshotAgain = true;
      return;
    }
    final sid = _sessionId;
    if (sid == null) return;
    final seq = _sessionSwitchSeq;
    _desktopSnapshotInFlight = true;
    try {
      do {
        _desktopSnapshotAgain = false;
        try {
          final result = await _gateway.state(sid, profile: _desktopProfile);
          if (_disposed || _sessionId != sid || seq != _sessionSwitchSeq) return;
          if (result == null || result['state'] is! Map) continue;
          final returned = _text(result['session_id']);
          if (returned != null && returned != sid) continue;
          final returnedProfile = _text(result['profile']);
          if (returnedProfile != null && _desktopProfile != null && returnedProfile != _desktopProfile) {
            continue;
          }
          final returnedEpoch = _epochText(result['epoch']);
          final connectionEpoch = _connectionEpoch;
          if (returnedEpoch != null &&
              _desktopEpoch != null &&
              returnedEpoch != _desktopEpoch &&
              connectionEpoch != null &&
              returnedEpoch != connectionEpoch) {
            continue;
          }
          final returnedVersion = _int(result['version']);
          if (returnedEpoch == _desktopEpoch && returnedVersion != null && returnedVersion < _desktopVersion) {
            continue;
          }
          _applyDesktopSnapshotData(result);
          _notify();
        } catch (_) {
          // A later change or reconnect will trigger another snapshot read.
        }
      } while (_desktopSnapshotAgain && !_disposed && _sessionId == sid && seq == _sessionSwitchSeq);
    } finally {
      _desktopSnapshotInFlight = false;
    }
  }

  void _applyDesktopChanged(Map<Object?, Object?> data) {
    final sid = _text(data['session_id']);
    if (sid == null || _sessionId == null || sid != _sessionId) return;
    if (_retiredSessionIds.contains(sid)) return;
    final version = _int(data['version']) ?? 0;
    final baseVersion = _int(data['baseVersion']) ?? 0;
    final epoch = _epochText(data['epoch']);
    final profile = _text(data['profile']);
    if (_desktopProfile != null && profile != null && _desktopProfile!.isNotEmpty && profile != _desktopProfile) {
      return;
    }
    final epochMismatch = _desktopEpoch != null && epoch != null && epoch != _desktopEpoch;
    final connectionEpoch = _connectionEpoch;
    if (epochMismatch) {
      if (baseVersion == 0) {
        if (connectionEpoch != null && epoch != connectionEpoch) return;
      } else {
        if (connectionEpoch != null && epoch == connectionEpoch) {
          unawaited(_readDesktopSnapshot());
        }
        return;
      }
    }
    if (baseVersion == 0) {
      if (_desktopInitialized &&
          !epochMismatch &&
          (profile == null || profile == _desktopProfile) &&
          version <= _desktopVersion) {
        return;
      }
      _desktopStateRaw = <String, Object?>{};
      _desktopInitialized = true;
      _desktopEpoch = epoch ?? _desktopEpoch;
      if (epoch != null) _connectionEpoch = epoch;
      _desktopProfile = profile ?? _desktopProfile;
      _applyDesktopPatch(data);
      _desktopVersion = version;
      final stored = _text(data['stored_session_id']);
      if (stored != null) _storedSessionId = stored;
      _applyDesktopQueue();
      _applyDesktopPrompts(_desktopStateRaw?['prompts']);
      _renderDesktopStateFields();
      _notify();
      return;
    }
    if (!_desktopInitialized || _desktopStateRaw == null) {
      unawaited(_readDesktopSnapshot());
      return;
    }
    if (version <= _desktopVersion) return;
    if (_desktopVersion != baseVersion) {
      unawaited(_readDesktopSnapshot());
      return;
    }
    _applyDesktopPatch(data);
    _desktopVersion = version;
    final stored = _text(data['stored_session_id']);
    if (stored != null) _storedSessionId = stored;
    _applyDesktopQueue();
    _applyDesktopPrompts(_desktopStateRaw?['prompts']);
    _renderDesktopStateFields();
    _notify();
  }

  void _applyDesktopPatch(Map<Object?, Object?> data) {
    final patch = _map(data['patch']);
    final previous = _desktopStateRaw ?? const <String, Object?>{};
    final next = Map<String, Object?>.from(previous);
    for (final entry in patch.entries) {
      next['${entry.key}'] = entry.value;
    }
    if (data.containsKey('messageStart') || data.containsKey('messageTail')) {
      final oldRaw = previous['messages'];
      final oldMessages = oldRaw is List ? oldRaw : const <Object?>[];
      final rawStart = _int(data['messageStart']) ?? 0;
      final start = rawStart < 0 ? 0 : (rawStart > oldMessages.length ? oldMessages.length : rawStart);
      final tailRaw = data['messageTail'];
      final tail = tailRaw is List ? tailRaw : const <Object?>[];
      next['messages'] = <Object?>[...oldMessages.take(start), ...tail];
    }
    _desktopStateRaw = next;
  }

  void _renderDesktopStateFields() {
    final state = _desktopStateRaw;
    if (status.connection != 'connected') _clearActiveSubagents();
    bool? busy;
    if (state != null) {
      final title = state['title'];
      if (title is String && title.trim().isNotEmpty) {
        _sessionTitle = title;
        _applyLocalSessionTitle(_storedSessionId ?? _sessionId, title);
      }
      final model = state['model'];
      if (model is String && model.trim().isNotEmpty) currentModel = model;
      final provider = state['provider'];
      if (provider is String && provider.trim().isNotEmpty && provider.trim().toLowerCase() != 'unknown') {
        currentProvider = provider;
      }
      final generation = _int(state['executionGeneration']) ?? _int(state['execution_generation']);
      if (generation != null) _executionGeneration = generation;
      final busyRaw = state['busy'];
      if (busyRaw is bool) {
        busy = busyRaw;
        if (busyRaw && !turnRunning) _stopRequestedGeneration = null;
        turnRunning = busyRaw;
      }
    }
    _rebuildMessages();
    _syncTokenMetrics(busy: busy);
  }

  void _applyDesktopPrompts(Object? rawPrompts) {
    final parsed = <HermesPendingPrompt>[];
    if (rawPrompts is List) {
      for (final raw in rawPrompts) {
        if (raw is! Map) continue;
        final p = raw.cast<Object?, Object?>();
        final approval = p['kind'] == 'approval';
        final details = HermesApprovalRequest.fromMap(p);
        final rawQuestions = p['questions'];
        final questions = <Map<Object?, Object?>>[
          if (rawQuestions is List)
            for (var i = 0; i < rawQuestions.length; i++)
              if (rawQuestions[i] is Map)
                {
                  ...(rawQuestions[i] as Map).cast<Object?, Object?>(),
                  'qid': _text((rawQuestions[i] as Map)['qid']) ?? _text((rawQuestions[i] as Map)['id']) ?? '${i + 1}',
                },
        ];
        final descriptionParts = <String>[
          if (details.description != null) details.description!,
          if (p['edit'] != null) _pretty(p['edit']) ?? '',
        ];
        final description = descriptionParts.where((part) => part.isNotEmpty).join('\n');
        var question = _text(p['question']);
        var choices = _strings(p['choices']);
        bool? boolField(List<String> keys) {
          for (final key in keys) {
            final value = p[key];
            if (value is bool) return value;
          }
          return null;
        }

        var multiSelect = boolField(const ['multiSelect', 'multi_select']);
        var freeForm = boolField(const ['freeForm', 'free_form']);
        var needsReview = boolField(const ['needsReview', 'needs_review']);
        bool questionMulti(Map<Object?, Object?> q) => q['multiSelect'] == true || q['multi_select'] == true;
        bool questionFree(Map<Object?, Object?> q) =>
            q['freeForm'] == true || q['free_form'] == true || _strings(q['choices']).isEmpty;
        if (!approval && questions.isNotEmpty) {
          if (question == null && questions.length == 1) {
            question = _text(questions.first['question']);
          } else if (question == null && questions.length > 1) {
            final lines = <String>[];
            for (var i = 0; i < questions.length; i++) {
              final text = _text(questions[i]['question']);
              if (text != null) lines.add('${i + 1}. $text');
            }
            question = lines.isEmpty ? null : lines.join('\n');
          }
          if (choices.isEmpty && questions.length == 1) {
            choices = _strings(questions.first['choices']);
          }
          multiSelect ??= questions.any(questionMulti);
          freeForm ??= questions.any(questionFree);
          needsReview ??= questions.length > 1 || questions.any(questionMulti);
        } else {
          multiSelect ??= false;
          freeForm ??= choices.isEmpty;
          needsReview ??= approval && choices.any((choice) => choice != 'once' && choice != 'deny');
        }
        final promptId =
            _text(p['prompt_id']) ??
            _text(p['promptId']) ??
            _text(p['request_id']) ??
            (questions.isNotEmpty ? _text(questions.first['qid']) : null);
        final bridgeRequestId = _text(p['requestId']) ?? _text(p['bridgeRequestId']);
        final generation = _int(p['execution_generation']) ?? _executionGeneration;
        parsed.add(
          HermesPendingPrompt(
            kind: approval ? HermesPromptKind.approval : HermesPromptKind.clarify,
            bridgeRequestId: bridgeRequestId,
            sessionId: _text(p['session_id']) ?? _sessionId,
            promptId: promptId,
            executionGeneration: generation,
            command: details.command,
            description: description.isEmpty ? null : description,
            question: question,
            choices: choices.isNotEmpty ? choices : (approval ? details.choices : const <String>[]),
            multiSelect: multiSelect,
            freeForm: freeForm,
            needsReview: needsReview,
            clarifyQids: List.unmodifiable(
              [for (final q in questions) _text(q['qid']) ?? ''].where((id) => id.isNotEmpty),
            ),
            questions: List.unmodifiable(questions),
            answers: _map(p['answers']),
            approvalKind: _text(p['approvalKind']),
            toolName: details.toolName,
            path: details.path,
            access: details.access,
            host: details.host,
            risk: details.risk,
            allowSession: details.allowSession,
            allowPermanent: details.allowPermanent,
            smartDenied: details.smartDenied,
          ),
        );
      }
    }
    _pendingPrompts
      ..clear()
      ..addAll(parsed);
  }

  // ---------------------------------------------------------- rendering

  int _stableId(Map<String, int> ids, String key) => ids.putIfAbsent(key, () => _nextMessageId++);

  static final RegExp _imageAttachmentExt = RegExp(
    r'\.(?:png|jpe?g|gif|webp|bmp|heic|heif)(?:$|[?#])',
    caseSensitive: false,
  );

  static String? _imageAttachmentPath(String ref) {
    final trimmed = ref.trim();
    if (trimmed.isEmpty) return null;
    final lower = trimmed.toLowerCase();
    if (lower.startsWith('@image:')) {
      final value = trimmed.substring('@image:'.length).trim();
      return value.isEmpty ? null : value;
    }
    // `@file:` and other typed attachment refs are not images.
    if (lower.startsWith('@')) return null;
    if (lower.startsWith('data:image/') || lower.startsWith('http://') || lower.startsWith('https://')) {
      return trimmed;
    }
    if (lower.startsWith('file://')) return trimmed;
    if (_imageAttachmentExt.hasMatch(trimmed) || lower.contains('/images/') || lower.contains('/image_cache/')) {
      return trimmed;
    }
    return null;
  }

  List<HermesChatMessage> _renderDesktopMessages() {
    final rawMessages = _desktopStateRaw?['messages'];
    if (rawMessages is! List) return const <HermesChatMessage>[];
    final rendered = <HermesChatMessage>[];
    for (var messageIndex = 0; messageIndex < rawMessages.length; messageIndex++) {
      final rawMessage = rawMessages[messageIndex];
      if (rawMessage is! Map) continue;
      final message = rawMessage.cast<Object?, Object?>();
      if (message['hidden'] == true) continue;
      final messageId = _text(message['id']) ?? 'idx-$messageIndex';
      final role = (_text(message['role']) ?? '').toLowerCase();
      final partsRaw = message['parts'];
      final parts = <Map<Object?, Object?>>[
        if (partsRaw is List)
          for (final part in partsRaw)
            if (part is Map) part.cast<Object?, Object?>(),
      ];
      final pending = message['pending'] == true;
      final refsRaw = message['attachmentRefs'];
      final attachmentRefs = <String>[
        if (refsRaw is List)
          for (final ref in refsRaw)
            if (ref is String && ref.isNotEmpty) ref,
      ];
      final textParts = <String>[];
      for (final part in parts) {
        final type = _text(part['type']);
        if (type == 'text') {
          final text = part['text'];
          if (text is String) textParts.add(text);
        }
      }
      final text = textParts.join();
      final toolParts = <Map<Object?, Object?>>[
        for (var i = 0; i < parts.length; i++)
          if (_text(parts[i]['type']) == 'tool-call') parts[i],
      ];

      if (role == 'user') {
        final images = <String>[for (final ref in attachmentRefs) ?_imageAttachmentPath(ref)];
        final imageRefs = images.isNotEmpty
            ? images.length
            : attachmentRefs.where((ref) => ref.toLowerCase().contains('image')).length;
        final queued = messageId.startsWith('user-queued-') && message['queuedTurnStarted'] != true;
        if (text.isNotEmpty || attachmentRefs.isNotEmpty) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:user'),
              role: HermesChatRole.user,
              text: text,
              imageCount: imageRefs,
              imageRefs: images,
              queued: queued,
            ),
          );
        }
      } else if (role == 'assistant') {
        final messageError = _text(message['error']);
        final interrupted = message['interrupted'] == true;
        String? pendingReasoning;
        final pendingText = <String>[];
        var chunkIndex = 0;
        var emitted = false;

        void flushAssistant({bool finalChunk = false}) {
          final reasoning = (pendingReasoning ?? '').trim();
          final text = pendingText.join();
          pendingReasoning = null;
          pendingText.clear();
          if (text.isEmpty && reasoning.isEmpty) return;
          final key = chunkIndex == 0 ? 'm:$messageId:assistant' : 'm:$messageId:assistant:$chunkIndex';
          chunkIndex++;
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, key),
              role: HermesChatRole.assistant,
              text: text,
              reasoning: reasoning,
              interrupted: finalChunk && interrupted,
            ),
          );
          emitted = true;
        }

        for (var i = 0; i < parts.length; i++) {
          final part = parts[i];
          final type = _text(part['type']);
          if (type == 'reasoning') {
            final value = part['text'];
            if (value is String && value.isNotEmpty) {
              // 每一次模型调用的 reasoning part 单独成为一个 Thought 段。
              if (pendingReasoning != null || pendingText.isNotEmpty) flushAssistant();
              pendingReasoning = value;
            }
          } else if (type == 'text') {
            final value = part['text'];
            if (value is String) pendingText.add(value);
          } else if (type == 'tool-call') {
            flushAssistant();
            rendered.add(_renderToolPart(part, 'm:$messageId:tool:$i'));
            emitted = true;
          }
        }
        flushAssistant(finalChunk: true);
        if (!emitted && (interrupted || (pending && messageError == null))) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:assistant'),
              role: HermesChatRole.assistant,
              text: '',
              interrupted: interrupted,
            ),
          );
        }
        if (messageError != null) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:error'),
              role: HermesChatRole.error,
              text: messageError,
            ),
          );
        }
      } else if (role == 'tool') {
        if (toolParts.isNotEmpty) {
          for (var i = 0; i < parts.length; i++) {
            if (_text(parts[i]['type']) != 'tool-call') continue;
            rendered.add(_renderToolPart(parts[i], 'm:$messageId:tool:$i'));
          }
        } else if (text.isNotEmpty) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:tool'),
              role: HermesChatRole.tool,
              toolId: _text(message['toolCallId']) ?? _text(message['tool_call_id']),
              toolName: _text(message['toolName']) ?? _text(message['name']) ?? 'tool',
              detail: text,
            ),
          );
        }
      } else if (role == 'system' || role == 'notice') {
        if (text.trim().isNotEmpty) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:system'),
              role: HermesChatRole.notice,
              text: text.trim(),
            ),
          );
        }
      } else if (role == 'error') {
        if (text.trim().isNotEmpty) {
          rendered.add(
            HermesChatMessage(
              id: _stableId(_desktopMessageIds, 'm:$messageId:error'),
              role: HermesChatRole.error,
              text: text.trim(),
            ),
          );
        }
      } else if (toolParts.isNotEmpty) {
        for (var i = 0; i < parts.length; i++) {
          if (_text(parts[i]['type']) != 'tool-call') continue;
          rendered.add(_renderToolPart(parts[i], 'm:$messageId:tool:$i'));
        }
      }
    }
    return rendered;
  }

  static Object? _decodeResult(Object? value) {
    Object? decoded = value;
    if (value is String) {
      final trimmed = value.trim();
      if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
        try {
          decoded = jsonDecode(trimmed);
        } on FormatException {
          decoded = value;
        }
      }
    }
    return decoded;
  }

  /// 终端工具只展示输出和退出码。
  static String? _formatResult(Object? value) {
    final decoded = _decodeResult(value);
    if (decoded is Map) {
      final output = decoded['output'];
      if (output is String) {
        final buffer = StringBuffer(output.trimRight());
        final error = decoded['error'];
        if (error is String && error.trim().isNotEmpty) {
          if (buffer.isNotEmpty) buffer.write('\n');
          buffer.write(error.trim());
        }
        final code = decoded['exit_code'];
        if (code is num && code != 0) {
          buffer.write('\n[exit $code]');
        }
        final text = buffer.toString().trim();
        return text.isEmpty ? null : text;
      }
    }
    return _pretty(decoded);
  }

  HermesChatMessage _renderToolPart(Map<Object?, Object?> part, String key) {
    final name = _text(part['toolName']) ?? _text(part['name']) ?? 'tool';
    final toolId = _text(part['toolCallId']) ?? _text(part['tool_id']) ?? _text(part['id']);
    final hasResult = part.containsKey('result') && part['result'] != null;
    final completedAt = part['completedAt'];
    final running = !hasResult && completedAt == null;
    final result = part['result'];
    final args = part['args'];
    var failed = false;
    String? detail;
    if (name.startsWith('phone_')) {
      if (running) {
        detail = '正在请求手机操作…';
      } else {
        var decoded = _decodeResult(result);
        if (decoded is Map && decoded['_multimodal'] == true) {
          decoded = _decodeResult(decoded['text_summary']);
        }
        if (decoded is Map && decoded['success'] is bool) {
          failed = decoded['success'] == false;
          final data = _map(decoded['data']);
          final error = _map(decoded['error']);
          detail = failed
              ? _text(error['message']) ?? '手机操作失败'
              : _text(data['text']) ?? (data['entered'] == true ? '已输入 ${data['length']} 个字符' : '手机操作已完成');
        } else {
          detail = '已收到手机工具回执';
        }
      }
    } else if (running) {
      if (args is Map) {
        detail = _text(args['preview']) ?? _text(args['args_text']) ?? _text(args['context']) ?? _pretty(args);
      } else {
        detail = _pretty(args);
      }
    } else {
      detail = _formatResult(result) ?? _pretty(args);
      final decoded = _decodeResult(result);
      if (decoded is Map && decoded['success'] == false) failed = true;
    }
    String? toolPreview;
    if (args is Map) {
      for (final field in const [
        'command',
        'cmd',
        'preview',
        'context',
        'path',
        'file_path',
        'query',
        'pattern',
        'url',
        'code',
        'prompt',
        'text',
        'args_text',
      ]) {
        final value = args[field];
        if (value is String && value.trim().isNotEmpty) {
          toolPreview = value.trim();
          break;
        }
      }
      toolPreview ??= _pretty(args);
    } else if (args != null) {
      toolPreview = _pretty(args);
    }
    if (toolPreview != null) {
      toolPreview = toolPreview.replaceAll(RegExp(r'\s+'), ' ').trim();
      if (toolPreview.isEmpty) toolPreview = null;
      if (toolPreview != null && toolPreview.length > 240) {
        toolPreview = '${toolPreview.substring(0, 240)}…';
      }
    }
    return HermesChatMessage(
      id: _stableId(_desktopMessageIds, key),
      role: HermesChatRole.tool,
      toolId: toolId,
      toolName: name,
      detail: detail,
      toolPreview: toolPreview,
      running: running,
      failed: failed,
    );
  }

  void _rebuildMessages() {
    final localMessages = messages.where((message) => message.local).toList();
    final desktopMessages = _renderDesktopMessages();
    messages
      ..clear()
      ..addAll(desktopMessages)
      ..addAll(localMessages);
  }

  HermesChatMessage _add(HermesChatRole role, String text, {String? label, int imageCount = 0}) {
    final message = HermesChatMessage(
      id: _nextMessageId++,
      role: role,
      text: text,
      label: label,
      imageCount: imageCount,
      local: true,
    );
    messages.add(message);
    return message;
  }

  String _describe(Object failure) {
    if (failure is HermesRuntimeException) {
      final data = _rpcData(failure);
      final reason = _text(data['reason']);
      final detail = _text(data['detail']) ?? _text(data['confirm_message']);
      final message = _text(failure.message);
      if (reason == 'model_resolution_failed') {
        return detail ?? message ?? '无法解析所选模型';
      }
      if (reason == 'revision_conflict' || reason == 'stale_generation') {
        return '会话状态已更新，请重试';
      }
      if (reason == 'unsupported_command') {
        return detail == null ? '当前 Hermes 不支持在手机端执行该命令' : '当前 Hermes 不支持在手机端执行该命令：$detail';
      }
      if (reason == 'invalid_params') {
        return detail ?? message ?? '请求参数无效';
      }
      if (detail != null && message != null && message != detail && message != reason) {
        return '$message：$detail';
      }
      return message ?? reason ?? failure.code;
    }
    return failure.toString();
  }

  Map<Object?, Object?> _rpcData(Object failure) {
    if (failure is HermesRuntimeException) {
      final details = _map(failure.details);
      final rpcData = details['rpcData'];
      if (rpcData is Map) return rpcData.cast<Object?, Object?>();
      if (details.containsKey('reason')) return details;
    }
    return const {};
  }

  int? _rpcCode(Object failure) {
    if (failure is HermesRuntimeException) {
      final details = _map(failure.details);
      final direct = _int(details['rpcCode']);
      if (direct != null) return direct;
    }
    return null;
  }

  String _rpcReason(Object failure) {
    final data = _rpcData(failure);
    final reason = _text(data['reason']);
    if (reason != null) return reason;
    if (failure is HermesRuntimeException) {
      return failure.message ?? failure.code;
    }
    return failure.toString();
  }

  static Map<Object?, Object?> _map(Object? value) => value is Map ? value.cast<Object?, Object?>() : const {};

  static String? _text(Object? value) => value is String && value.trim().isNotEmpty ? value : null;

  static int? _int(Object? value) => value is num ? value.toInt() : null;

  static bool _truthyValue(Object? value) {
    if (value is bool) return value;
    if (value is num) return value != 0;
    if (value is String) {
      final word = value.trim().toLowerCase();
      return word == '1' || word == 'true' || word == 'on' || word == 'yes';
    }
    return false;
  }

  static List<String> _strings(Object? value) => value is List
      ? [
          for (final item in value)
            if (item is String && item.isNotEmpty) item,
        ]
      : const [];

  static String? _pretty(Object? value) {
    if (value == null) return null;
    if (value is String) return value.isEmpty ? null : value;
    if (value is Map || value is List) return value.toString();
    return value.toString();
  }

  void _notify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _subscription?.cancel();
    super.dispose();
  }
}

extension on HermesRuntimeStatus {
  HermesRuntimeStatus copyWithConnection(String connection, {String? epoch}) => HermesRuntimeStatus(
    phase: phase,
    bridgeReady: bridgeReady,
    connection: connection,
    canonical: canonical,
    profileId: profileId,
    instanceId: instanceId,
    epoch: epoch ?? this.epoch,
    error: error,
    errorCode: errorCode,
    installProgress: installProgress,
    runtimeVersion: runtimeVersion,
    runtimeHostVersion: runtimeHostVersion,
    runtimeCapabilities: runtimeCapabilities,
    phoneCatalog: connection == 'connected' && (epoch == null || epoch == this.epoch) ? phoneCatalog : null,
  );
}
