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
    this.toolId,
    this.toolName,
    this.detail,
    this.running = false,
    this.progress,
    this.label,
    this.imageCount = 0,
    DateTime? createdAt,
  }) : createdAt = createdAt ?? DateTime.now();

  final int id;
  final HermesChatRole role;

  /// 消息创建时间（用户气泡下方的时间戳）。
  final DateTime createdAt;
  String text;
  final String? toolId;
  final String? toolName;
  String? detail;
  bool running;
  bool failed = false;
  int? progress;

  /// Title shown by system cards (e.g. `/status` or `/usage`).
  final String? label;

  /// Number of images sent with an optimistic user bubble.
  int imageCount;

  /// True while this optimistic user bubble is waiting in the server queue.
  bool queued = false;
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
  const HermesQueuedPrompt({required this.admissionId, required this.text, this.status = 'queued', this.messageId});

  final String admissionId;
  final String text;
  final String status;

  /// Optimistic user bubble created for this queued prompt.
  final int? messageId;

  String get displayText {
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
    this.clarifyQids = const [],
    this.nativeInteraction = false,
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

  /// Server-request batch clarify question ids (`qid`s), used to answer a
  /// replayed `gateway.respond` frame with the expected `{answers}` map.
  final List<String> clarifyQids;
  final bool nativeInteraction;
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
  String? _subscriptionId;
  int? _sessionRevision;
  int? _executionGeneration;
  int _nextMessageId = 0;
  int _requestSeq = 0;
  int? _assistantId;
  String? _profileName;
  bool _initialized = false;
  bool _disposed = false;
  bool _backendLoadInFlight = false;
  bool _backendLoadAgain = false;
  int _modelLoadSeq = 0;
  int _sessionsLoadSeq = 0;
  int _sessionSwitchSeq = 0;
  bool _autoRestoreDone = false;
  bool _autoRestoreSuppressed = false;
  bool _sessionNeedsReattach = false;
  Future<void>? _restoreFuture;
  Completer<void>? _sessionActionDone;

  String? get sessionId => _sessionId;
  String? get storedSessionId => _storedSessionId;
  String? get sessionTitle => _sessionTitle;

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

  Future<void> initialize() async {
    if (_initialized) return;
    _initialized = true;
    _subscription ??= _client.events.listen(
      _onEvent,
      onError: (Object failure) {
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
  }

  /// Switches the Bridge between local PRoot Hermes and a remote server, then
  /// resets the conversation because session ids belong to the old backend.
  Future<void> configure(HermesConnectionConfig next) async {
    if (next.isRemote && next.connectUrl.isEmpty) {
      throw const HermesRuntimeException('INVALID_CONFIG', '服务器地址无效');
    }
    final unchanged = _sameConnectionTarget(connectionConfig, next);
    await _client.saveConnectionConfig(next.toMap());
    connectionConfig = next;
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
        a.token.trim() == b.token.trim() &&
        a.cwd.trim() == b.cwd.trim() &&
        a.profileId.trim() == b.profileId.trim();
  }

  Future<void> refreshStatus() async {
    try {
      final next = await _client.status();
      final wasConnected = status.connection == 'connected';
      status = next;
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

  Future<void> send(String raw, {String? display}) async {
    final restoring = _restoreFuture;
    if (restoring != null) {
      try {
        await restoring;
      } catch (_) {
        // Auto-restore is optional; proceed with a fresh session.
      }
    }
    await _waitForSessionAction();
    final text = raw.trim();
    final images = List<HermesPendingImage>.of(pendingImages);
    if ((text.isEmpty && images.isEmpty) || turnRunning || sessionBusy) return;
    final bubble = (display?.trim().isNotEmpty ?? false) ? display!.trim() : text;
    final promptText = text.isNotEmpty ? text : (images.isNotEmpty ? '看看这张图片里有什么？' : '');
    error = null;
    _pendingPrompts.clear();
    _promptErrors.clear();
    _add(HermesChatRole.user, bubble, imageCount: images.length);
    _executionGeneration = null;
    turnRunning = true;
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
      final result = await _gatewayRequest('prompt.submit', {
        'session_id': activeSessionId,
        'text': promptText,
        'submission_id': 'dart-${DateTime.now().microsecondsSinceEpoch}',
        if (attachments.isNotEmpty) 'attachments': attachments,
      });
      if (images.isNotEmpty) {
        final sentIds = images.map((image) => image.id).toSet();
        pendingImages = List.unmodifiable(pendingImages.where((image) => !sentIds.contains(image.id)));
      }
      if (seq != _sessionSwitchSeq || _sessionId != activeSessionId) return;
      _applySessionPayload(_map(result));
      final generation = _int(_map(result)['generation'] ?? _map(result)['execution_generation']);
      if (generation != null) _executionGeneration ??= generation;
    } catch (failure) {
      if (seq != _sessionSwitchSeq || (activeSessionId != null && _sessionId != activeSessionId)) {
        _notify();
        return;
      }
      turnRunning = false;
      error = _describe(failure);
      _notify();
    } finally {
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
    if (!turnRunning || sessionBusy || status.canonical == false) return;
    final activeSessionId = _sessionId;
    if (activeSessionId == null) return;
    final bubbleText = (display?.trim().isNotEmpty ?? false) ? display!.trim() : text;
    final promptText = text.isNotEmpty ? text : (images.isNotEmpty ? '看看这张图片里有什么？' : '');
    error = null;
    if (images.isNotEmpty) sendingImages = true;
    _notify();
    try {
      await _ensureConnected();
      if (_sessionId != activeSessionId) return;
      final attachments = await _attachImagesForSubmit(activeSessionId, images);
      if (_sessionId != activeSessionId) return;
      final result = await _gatewayRequest('prompt.submit', {
        'session_id': activeSessionId,
        'text': promptText,
        'submission_id': 'dart-${DateTime.now().microsecondsSinceEpoch}',
        'queued': true,
        if (attachments.isNotEmpty) 'attachments': attachments,
      });
      if (_sessionId != activeSessionId) return;
      if (images.isNotEmpty) {
        final sentIds = images.map((image) => image.id).toSet();
        pendingImages = List.unmodifiable(pendingImages.where((image) => !sentIds.contains(image.id)));
      }
      final admissionId = _text(result['admission_id']) ?? _text(result['input_id']);
      final statusText = (_text(result['status']) ?? 'queued').toLowerCase();
      if (admissionId != null) {
        _adoptQueuedPrompt(
          admissionId: admissionId,
          bubbleText: bubbleText,
          promptText: promptText,
          imageCount: images.length,
          queued: statusText != 'started' && statusText != 'streaming',
        );
      } else {
        _add(HermesChatRole.user, bubbleText, imageCount: images.length);
      }
    } catch (failure) {
      error = _describe(failure);
      final trimmed = raw.trim();
      if (trimmed.isNotEmpty) prefillText = raw;
    } finally {
      sendingImages = false;
      _notify();
    }
  }

  void _adoptQueuedPrompt({
    required String admissionId,
    required String bubbleText,
    required String promptText,
    required int imageCount,
    required bool queued,
  }) {
    HermesQueuedPrompt? existing;
    for (final prompt in queuedPrompts) {
      if (prompt.admissionId == admissionId) {
        existing = prompt;
        break;
      }
    }
    var messageId = existing?.messageId;
    if (messageId != null) {
      final bubble = _messageById(messageId);
      if (bubble != null) {
        bubble.text = bubbleText;
        bubble.imageCount = imageCount;
        bubble.queued = queued;
      }
    } else {
      final bubble = _add(HermesChatRole.user, bubbleText, imageCount: imageCount);
      bubble.queued = queued;
      messageId = bubble.id;
    }
    final next = queuedPrompts.where((prompt) => prompt.admissionId != admissionId).toList();
    if (queued) {
      next.add(HermesQueuedPrompt(admissionId: admissionId, text: promptText, status: 'queued', messageId: messageId));
    }
    queuedPrompts = List.unmodifiable(next);
  }

  void _applyPendingRows(Object? rawRows) {
    if (rawRows is! List) return;
    final parsed = <HermesQueuedPrompt>[];
    for (final raw in rawRows) {
      if (raw is! Map) continue;
      final row = raw.cast<Object?, Object?>();
      final id = _text(row['admission_id']);
      if (id == null) continue;
      final status = (_text(row['status']) ?? 'queued').toLowerCase();
      if (status == 'terminal' || status == 'started') continue;
      final text = _text(row['text']) ?? _text(row['user']) ?? '';
      parsed.add(HermesQueuedPrompt(admissionId: id, text: text, status: status));
    }
    final nextIds = parsed.map((prompt) => prompt.admissionId).toSet();
    final previousById = <String, HermesQueuedPrompt>{for (final prompt in queuedPrompts) prompt.admissionId: prompt};
    final next = <HermesQueuedPrompt>[];
    for (final row in parsed) {
      final previous = previousById[row.admissionId];
      if (previous != null) {
        next.add(
          HermesQueuedPrompt(
            admissionId: row.admissionId,
            text: row.text.isNotEmpty ? row.text : previous.text,
            status: row.status,
            messageId: previous.messageId,
          ),
        );
      } else {
        final bubble = _add(HermesChatRole.user, row.text, imageCount: 0);
        bubble.queued = row.status != 'started';
        next.add(
          HermesQueuedPrompt(admissionId: row.admissionId, text: row.text, status: row.status, messageId: bubble.id),
        );
      }
    }
    for (final previous in queuedPrompts) {
      if (nextIds.contains(previous.admissionId)) continue;
      final bubble = previous.messageId == null ? null : _messageById(previous.messageId!);
      if (bubble != null) bubble.queued = false;
      unawaited(_reconcileRemovedQueuedPrompt(previous));
    }
    queuedPrompts = List.unmodifiable(next);
  }

  Future<void> _reconcileRemovedQueuedPrompt(HermesQueuedPrompt prompt) async {
    final sessionId = _sessionId;
    if (sessionId == null) return;
    try {
      final receipt = await _gatewayRequest('prompt.receipt', {
        'session_id': sessionId,
        'admission_id': prompt.admissionId,
      });
      if (_sessionId != sessionId) return;
      final status = (_text(receipt['status']) ?? '').toLowerCase();
      final outcome = (_text(receipt['outcome']) ?? '').toLowerCase();
      if (status == 'terminal' && outcome == 'cancelled') {
        final messageId = prompt.messageId;
        if (messageId != null) {
          messages.removeWhere((message) => message.id == messageId);
          _notify();
        }
      }
    } catch (_) {
      // A receipt failure leaves the bubble as an ordinary sent message.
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
      if (_sessionId == sessionId) {
        int? messageId = prompt.messageId;
        for (final item in queuedPrompts) {
          if (item.admissionId == prompt.admissionId) {
            messageId ??= item.messageId;
            break;
          }
        }
        queuedPrompts = List.unmodifiable(queuedPrompts.where((item) => item.admissionId != prompt.admissionId));
        if (messageId != null) messages.removeWhere((message) => message.id == messageId);
      }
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
    try {
      // 在请求中断前固定任务编号；等 Gateway 接受本轮停止后，仅停止当时的手机任务。
      final phone = await _phone.status();
      if (id != _sessionId || generation != _executionGeneration || !turnRunning) return;
      final result = await _gatewayRequest('session.interrupt', {'session_id': id, 'execution_generation': generation});
      _applySessionPayload(_map(result));
      if (id != _sessionId || generation != _executionGeneration) return;
      for (final task in phone.tasks) {
        if (task.sessionId == id && task.active && task.id != null && !task.finishing) {
          await _phone.stopTask(taskId: task.id);
        }
      }
      if (id != _sessionId || generation != _executionGeneration) return;
      _add(HermesChatRole.notice, '已请求停止当前任务');
      turnRunning = false;
      _notify();
    } catch (failure) {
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
      if (prompt.nativeInteraction) {
        final accepted = await _client.respondInteraction({
          'session_id': prompt.sessionId,
          'execution_generation': prompt.executionGeneration,
          'prompt_id': prompt.promptId,
          'requestId': prompt.bridgeRequestId,
          'kind': prompt.kind.name,
          'answer': answer,
          'answers': ?answers,
          if (answer == 'deny' && trimmedReason != null && trimmedReason.isNotEmpty) 'reason': trimmedReason,
        });
        if (_sessionId != prompt.sessionId) return;
        if (!accepted) {
          if (_pendingPrompts.contains(prompt)) {
            error = '回复未送达，请确认请求仍有效后重试';
            _promptErrors[prompt.key] = error!;
          }
          return;
        }
        error = null;
      } else if (prompt.bridgeRequestId != null) {
        final result = <String, Object?>{
          if (prompt.kind == HermesPromptKind.approval) 'choice': answer,
          if (prompt.kind == HermesPromptKind.approval && trimmedReason != null && trimmedReason.isNotEmpty)
            'reason': trimmedReason,
          if (prompt.kind == HermesPromptKind.clarify)
            'answers':
                answers ??
                <String, String?>{
                  for (final qid
                      in (prompt.clarifyQids.isNotEmpty ? prompt.clarifyQids : <String>[prompt.promptId ?? 'answer']))
                    qid: answer,
                },
        };
        await _gateway.respond(prompt.bridgeRequestId!, result);
      } else if (prompt.kind == HermesPromptKind.approval) {
        final canonical = status.canonical != false;
        if (canonical) {
          await _gatewayRequest('approval.respond', {
            'session_id': prompt.sessionId ?? _sessionId ?? '',
            'execution_generation': prompt.executionGeneration ?? _executionGeneration ?? 0,
            'prompt_id': prompt.promptId ?? '',
            'choice': answer,
          });
        } else {
          await _gatewayRequest('approval.respond', {
            'session_id': prompt.sessionId ?? _sessionId,
            if (prompt.promptId != null) 'request_id': prompt.promptId,
            'choice': answer,
            'all': false,
            if (trimmedReason != null && trimmedReason.isNotEmpty) 'reason': trimmedReason,
          });
        }
      } else {
        final canonical = status.canonical != false;
        if (canonical) {
          await _gatewayRequest('clarify.respond', {
            'session_id': prompt.sessionId ?? _sessionId ?? '',
            'execution_generation': prompt.executionGeneration ?? _executionGeneration ?? 0,
            'prompt_id': prompt.promptId ?? '',
            'answer': answer,
          });
        } else {
          await _gatewayRequest('clarify.respond', {
            'session_id': prompt.sessionId ?? _sessionId,
            if (prompt.promptId != null) 'prompt_id': prompt.promptId,
            if (prompt.executionGeneration != null) 'execution_generation': prompt.executionGeneration,
            'answer': answer,
          });
        }
      }
      if (prompt.nativeInteraction) {
        _pendingPrompts.remove(prompt);
      } else {
        _removePrompt(prompt);
      }
      if (prompt.kind == HermesPromptKind.approval) {
        _add(HermesChatRole.notice, answer == 'deny' ? '已拒绝授权请求' : '已提交授权决定');
      } else {
        _add(HermesChatRole.notice, '已回复：$answer');
      }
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
      final result = await _mutateSession('model', {'model': model, 'provider': providerSlug});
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
      final result = await _mutateSession('model', {
        'model': pending.model,
        'provider': pending.providerSlug,
        'confirm': pending.confirmToken,
      });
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
    _applySessionPayload(result);
    final resolvedModel = _text(result['model']) ?? requestedModel;
    final resolvedProvider = _text(result['provider']) ?? requestedProvider;
    currentModel = resolvedModel;
    currentProvider = resolvedProvider;
    final deferred = _text(result['status']) == 'deferred';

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
    // The committed mutation result is authoritative for the live session.
    currentModel = resolvedModel;
    currentProvider = resolvedProvider;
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
    if (turnRunning) {
      sessionActionError = '当前任务正在运行，请先停止或等待完成后再切换会话';
      _notify();
      return false;
    }
    if (commandRunning || modelBusy || modelConfirmation != null) {
      sessionActionError = '请先完成或取消当前操作后再切换会话';
      _notify();
      return false;
    }
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      return await _resumeSessionInternal(sessionId);
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  /// Renames the current session or a stored history row. The active/live
  /// session prefers the Desktop `session.title` RPC (which also persists a
  /// runtime-only draft); older gateways fall back to
  /// `session.mutate operation=rename` without a generation fence. Cold stored
  /// rows are attached with `session.resume` first to read the revision.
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
      final isCurrent = _isCurrentHistoryId(sessionId);
      if (isCurrent) {
        await _renameCurrentSessionTitle(trimmed);
        return true;
      }
      if (status.canonical == false) {
        throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 连接不支持重命名历史会话');
      }
      final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId});
      final runtimeId = _text(snapshot['session_id']) ?? sessionId;
      final subscriptionId = _text(snapshot['subscription_id']);
      try {
        final revision = _int(snapshot['revision']);
        if (revision == null) {
          throw const HermesRuntimeException('SESSION_STATE_UNAVAILABLE', '无法读取会话版本，请刷新后重试');
        }
        final result = await _gatewayRequest('session.mutate', {
          'session_id': sessionId,
          'request_id': _newRequestId(),
          'expected_revision': revision,
          'operation': 'rename',
          'payload': {'title': trimmed},
        });
        _applyLocalSessionTitle(sessionId, _text(result['title']) ?? trimmed);
        return true;
      } finally {
        await _detachSessionAttachment(runtimeId, subscriptionId);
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
      _autoRestoreSuppressed = true;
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
    try {
      final result = await _gatewayRequest('session.title', {'session_id': runtimeId, 'title': title});
      final saved = _text(result['title']) ?? title;
      _sessionTitle = saved;
      _applyLocalSessionTitle(_storedSessionId ?? runtimeId, saved);
      return saved;
    } catch (failure) {
      if (!_isMethodUnsupported(failure)) rethrow;
    }
    final result = await _mutateSession('rename', {'title': title}, withGeneration: false);
    _applySessionPayload(result);
    final saved = _text(result['title']) ?? title;
    _sessionTitle = saved;
    _applyLocalSessionTitle(_storedSessionId ?? _sessionId ?? runtimeId, saved);
    return saved;
  }

  bool _isMethodUnsupported(Object failure) {
    final reason = _rpcReason(failure).toLowerCase();
    final code = _rpcCode(failure);
    return reason == 'method_not_found' ||
        reason == 'unsupported_command' ||
        reason.contains('method not found') ||
        reason.contains('unknown method') ||
        code == 4018 ||
        code == -32601 ||
        code == -32602;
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

  /// Pins or unpins a session through the canonical `session.mutate
  /// operation=sidebar` metadata command (revision fence only).
  Future<bool> setSessionPinned(String sessionId, bool pinned) async {
    if (sessionBusy) return false;
    _beginSessionAction();
    sessionActionError = null;
    _notify();
    try {
      await _ensureConnected();
      final isCurrent = _isCurrentHistoryId(sessionId);
      if (isCurrent) {
        await _ensureSession();
        final result = await _mutateSession('sidebar', {'pinned': pinned}, withGeneration: false);
        final saved = result['pinned'] is bool ? result['pinned'] as bool : pinned;
        _applyLocalSessionPin(_storedSessionId ?? _sessionId ?? sessionId, saved);
        return true;
      }
      if (status.canonical == false) {
        throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 连接不支持置顶历史会话');
      }
      final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId});
      final runtimeId = _text(snapshot['session_id']) ?? sessionId;
      final subscriptionId = _text(snapshot['subscription_id']);
      try {
        final revision = _int(snapshot['revision']);
        if (revision == null) {
          throw const HermesRuntimeException('SESSION_STATE_UNAVAILABLE', '无法读取会话版本，请刷新后重试');
        }
        final result = await _gatewayRequest('session.mutate', {
          'session_id': sessionId,
          'request_id': _newRequestId(),
          'expected_revision': revision,
          'operation': 'sidebar',
          'payload': {'pinned': pinned},
        });
        final saved = result['pinned'] is bool ? result['pinned'] as bool : pinned;
        _applyLocalSessionPin(sessionId, saved);
        return true;
      } finally {
        await _detachSessionAttachment(runtimeId, subscriptionId);
      }
    } catch (failure) {
      sessionActionError = _describe(failure);
      return false;
    } finally {
      _finishSessionAction();
      _notify();
    }
  }

  /// Deletes a stored session with the canonical Desktop/TUI sequence:
  /// `session.resume` for the CAS tuple, then `session.mutate operation=delete`
  /// with revision + execution generation fences. A refused delete releases the
  /// temporary viewer attachment. Older gateways use `session.delete`.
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
      final canonical = status.canonical != false;
      if (canonical) {
        final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId});
        final runtimeId = _text(snapshot['session_id']) ?? sessionId;
        final subscriptionId = _text(snapshot['subscription_id']);
        var deleted = false;
        try {
          final revision = _int(snapshot['revision']);
          final generation = _int(snapshot['execution_generation']);
          if (revision == null || generation == null) {
            throw const HermesRuntimeException('SESSION_STATE_UNAVAILABLE', '无法读取会话版本，请刷新后重试');
          }
          await _gatewayRequest('session.mutate', {
            'session_id': sessionId,
            'request_id': _newRequestId(),
            'expected_revision': revision,
            'expected_generation': generation,
            'operation': 'delete',
            'payload': <String, Object?>{},
          });
          deleted = true;
        } finally {
          if (!wasCurrent && !deleted) {
            await _detachSessionAttachment(runtimeId, subscriptionId);
          }
        }
      } else {
        await _gatewayRequest('session.delete', {'session_id': sessionId});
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
    _subscriptionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    turnRunning = false;
    sessionYolo = false;
    modelConfirmation = null;
    _sessionNeedsReattach = false;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
    pendingImages = const [];
    sendingImages = false;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
    messages.clear();
    error = null;
    _autoRestoreDone = true;
    _autoRestoreSuppressed = true;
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
      String? runtimeId;
      String? detachId;
      String? subscriptionId;
      if (isCurrent) {
        final id = _sessionId;
        if (id == null) {
          throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话，先发送一条消息再导出');
        }
        runtimeId = id;
      } else {
        final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId});
        runtimeId = _text(snapshot['session_id']) ?? sessionId;
        detachId = runtimeId;
        subscriptionId = _text(snapshot['subscription_id']);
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
        if (detachId != null) await _detachSessionAttachment(detachId, subscriptionId);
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
    final restoring = _restoreFuture;
    if (restoring != null) {
      try {
        await restoring;
      } catch (_) {
        // Ignore a failed optional auto-restore; still start a fresh session.
      }
    }
    await _waitForSessionAction();
    _autoRestoreDone = true;
    _autoRestoreSuppressed = true;
    _sessionSwitchSeq++;
    final leavingSessionId = _sessionId;
    if (leavingSessionId != null && queuedPrompts.isNotEmpty) {
      for (final queued in List<HermesQueuedPrompt>.of(queuedPrompts)) {
        try {
          await _gatewayRequest('prompt.cancel', {'session_id': leavingSessionId, 'admission_id': queued.admissionId});
        } catch (_) {
          // Best effort: leaving the session must not be blocked by a stale
          // queue row; Stop/interrupt below also halts the active turn.
        }
      }
    }
    if (turnRunning) {
      final id = _sessionId;
      final generation = _executionGeneration;
      if (id != null && generation != null) {
        try {
          await _gatewayRequest('session.interrupt', {'session_id': id, 'execution_generation': generation});
        } catch (failure) {
          error = _describe(failure);
        }
      }
    }
    final previousRuntimeId = _sessionId;
    final previousSubscriptionId = _subscriptionId;
    if (previousRuntimeId != null && previousSubscriptionId != null) {
      unawaited(_detachSessionAttachment(previousRuntimeId, previousSubscriptionId, endReason: 'tui_close'));
    }
    if (_sessionId != null) _retiredSessionIds.add(_sessionId!);
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _subscriptionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    turnRunning = false;
    sessionYolo = false;
    modelConfirmation = null;
    _sessionNeedsReattach = false;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
    pendingImages = const [];
    sendingImages = false;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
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
      final payload = <String, Object?>{};
      final trimmed = focus?.trim() ?? '';
      if (trimmed.isNotEmpty) payload['focus'] = trimmed;
      final result = await _mutateSession('compress', payload);
      _applySessionPayload(result);
      final status = _text(result['status']);
      if (status == 'cancelled') {
        _add(HermesChatRole.notice, '已取消压缩');
        return;
      }
      final lines = _strings(result['lines']);
      final text = lines.isNotEmpty
          ? lines.join('\n')
          : _text(result['summary']) ?? _text(result['message']) ?? _text(result['note']) ?? _text(result['output']);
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
      final result = await _mutateSession('rename', {'title': trimmed}, withGeneration: false);
      _applySessionPayload(result);
      _sessionTitle = trimmed;
      _applyLocalSessionTitle(_storedSessionId ?? _sessionId, trimmed);
      _add(HermesChatRole.notice, '会话标题已更新：$trimmed');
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
    final id = _sessionId;
    if (id == null || status.connection != 'connected') return;
    try {
      final result = await _gatewayRequest('approval.pending', {'session_id': id});
      final approvals = result['approvals'];
      if (approvals is List) {
        final fetchedIds = <String>{};
        for (final raw in approvals) {
          if (raw is! Map) continue;
          final request = HermesApprovalRequest.fromMap(raw.cast<Object?, Object?>());
          if (request.requestId.isEmpty) continue;
          fetchedIds.add(request.requestId);
          _upsertPrompt(
            HermesPendingPrompt(
              kind: HermesPromptKind.approval,
              sessionId: id,
              promptId: request.requestId,
              command: request.command,
              description: request.description,
              choices: request.choices,
              approvalKind: request.approvalKind,
              toolName: request.toolName,
              path: request.path,
              access: request.access,
              host: request.host,
              risk: request.risk,
              allowSession: request.allowSession,
              allowPermanent: request.allowPermanent,
              smartDenied: request.smartDenied,
            ),
          );
        }
        // Reconcile queue-backed approval cards against the authoritative
        // pending list. Cards restored from a direct server request keep their
        // bridgeRequestId and are left alone.
        _pendingPrompts.removeWhere(
          (prompt) =>
              prompt.kind == HermesPromptKind.approval &&
              !prompt.nativeInteraction &&
              prompt.bridgeRequestId == null &&
              prompt.promptId != null &&
              !fetchedIds.contains(prompt.promptId),
        );
        if (fetchedIds.isNotEmpty) {
          unawaited(_ackPendingApprovals(id, fetchedIds));
        }
        _notify();
      }
    } catch (_) {
      // Older gateways may not expose approval.pending; live events still work.
    }
  }

  Future<void> _ackPendingApprovals(String sessionId, Set<String> requestIds) async {
    for (final requestId in requestIds) {
      try {
        await _gatewayRequest('approval.received', {'session_id': sessionId, 'request_id': requestId});
      } catch (_) {
        // Acknowledgement only starts the queue's timeout bookkeeping.
      }
    }
  }

  // -------------------------------------------------------------- session rpc

  Future<Map<Object?, Object?>> _gatewayRequest(String method, Map<String, Object?> params) async {
    final result = await _gateway.call(method, params);
    return result.cast<Object?, Object?>();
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

  Future<void> _ensureSession() async {
    if (_sessionId != null) return;
    final seq = _sessionSwitchSeq;
    final params = <String, Object?>{'source': 'gui'};
    final cwd = connectionConfig.effectiveCwd;
    if (cwd.isNotEmpty) params['cwd'] = cwd;
    final result = await _gatewayRequest('session.create', params);
    final id = _text(result['session_id']);
    if (id == null) {
      throw const HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
    }
    if (seq != _sessionSwitchSeq) {
      _discardStaleAttachment(id, _text(result['subscription_id']), endReason: 'tui_close');
      throw const HermesRuntimeException('SESSION_SWITCHED', '会话状态已切换，请重试');
    }
    _sessionId = id;
    _sessionSwitchSeq++;
    final info = _map(result['info']);
    _subscriptionId = _text(result['subscription_id']);
    _storedSessionId =
        _text(result['stored_session_id']) ?? _text(result['session_key']) ?? _text(info['stored_session_id']) ?? id;
    _sessionTitle = _text(info['title']) ?? _text(result['title']);
    _sessionNeedsReattach = false;
    _applySessionPayload(result);
    final infoModel = _text(info['model']);
    if (infoModel != null) currentModel = infoModel;
    final infoProvider = _text(info['provider']);
    if (infoProvider != null) currentProvider = infoProvider;
    final infoMode = _text(info['approval_mode']);
    if (infoMode != null) {
      approvalMode = infoMode;
      approvalModeLoaded = true;
    }
    sessionYolo = info['yolo'] == true;
    _notify();
  }

  /// Revision/generation-fenced `session.mutate` with one automatic retry when
  /// another client (or a prompt settling) moved the session fences. Metadata
  /// renames carry no generation fence, matching Hermes Desktop/TUI.
  Future<Map<Object?, Object?>> _mutateSession(
    String operation,
    Map<String, Object?> payload, {
    bool allowFenceRetry = true,
    bool withGeneration = true,
  }) async {
    final targetSessionId = _sessionId;
    if (targetSessionId == null) {
      throw const HermesRuntimeException('SESSION_NOT_FOUND', '当前还没有会话');
    }
    final seq = _sessionSwitchSeq;
    bool stillCurrent() => seq == _sessionSwitchSeq && _sessionId == targetSessionId;
    for (var attempt = 0; attempt < 2; attempt++) {
      if (!stillCurrent()) {
        throw const HermesRuntimeException('SESSION_SWITCHED', '会话已切换，请重试');
      }
      final revision = _sessionRevision ?? 0;
      final generation = _executionGeneration ?? 0;
      final requestId = _newRequestId();
      try {
        final result = await _gatewayRequest('session.mutate', {
          'session_id': targetSessionId,
          'request_id': requestId,
          'expected_revision': revision,
          if (withGeneration) 'expected_generation': generation,
          'operation': operation,
          'payload': payload,
        });
        if (!stillCurrent()) {
          throw const HermesRuntimeException('SESSION_SWITCHED', '会话已切换，请重试');
        }
        _applySessionPayload(result);
        return result;
      } catch (failure) {
        if (!stillCurrent()) {
          throw const HermesRuntimeException('SESSION_SWITCHED', '会话已切换，请重试');
        }
        final reason = _rpcReason(failure);
        final fenceMoved = reason == 'revision_conflict' || reason == 'stale_generation';
        if (!fenceMoved || !allowFenceRetry || attempt > 0) rethrow;
        final data = _rpcData(failure);
        final nextRevision = _int(data['revision']);
        final nextGeneration = _int(data['execution_generation']);
        if (nextRevision != null) _sessionRevision = nextRevision;
        if (nextGeneration != null) _executionGeneration = nextGeneration;
        if (nextRevision == null || (withGeneration && nextGeneration == null)) {
          await _refreshSessionFences(expectedSessionId: targetSessionId, expectedSeq: seq);
        }
        if (!stillCurrent()) {
          throw const HermesRuntimeException('SESSION_SWITCHED', '会话已切换，请重试');
        }
      }
    }
    throw StateError('session.mutate retry loop exhausted');
  }

  String _newRequestId() => 'hermes-go-${DateTime.now().microsecondsSinceEpoch.toRadixString(16)}-${++_requestSeq}';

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

  Future<void> _detachSessionAttachment(String runtimeId, String? subscriptionId, {String? endReason}) async {
    if (subscriptionId == null) return;
    try {
      await _gatewayRequest('session.detach', {
        'session_id': runtimeId,
        'subscription_id': subscriptionId,
        'end_reason': ?endReason,
      });
    } catch (_) {
      // A best-effort viewer release; the session itself is unaffected.
    }
  }

  void _discardStaleAttachment(String runtimeId, String? subscriptionId, {String? endReason}) {
    if (subscriptionId == null) return;
    if (_sessionId == runtimeId && _subscriptionId == subscriptionId) return;
    unawaited(_detachSessionAttachment(runtimeId, subscriptionId, endReason: endReason));
  }

  Future<bool> _resumeSessionInternal(String sessionId, {bool fromAutoRestore = false}) async {
    final seq = ++_sessionSwitchSeq;
    final previousRuntimeId = _sessionId;
    final previousSubscriptionId = _subscriptionId;
    final snapshot = await _gatewayRequest('session.resume', {'session_id': sessionId});
    final runtimeId = _text(snapshot['session_id']) ?? sessionId;
    final snapshotInfo = _map(snapshot['info']);
    final nextSubscriptionId = _text(snapshot['subscription_id']);
    if (seq != _sessionSwitchSeq || status.connection != 'connected') {
      // A newer session transition superseded this resume: release the viewer
      // hold it acquired instead of leaking a live attachment.
      _discardStaleAttachment(runtimeId, nextSubscriptionId);
      return false;
    }

    final info = snapshotInfo;
    final storedId =
        _text(snapshot['stored_session_id']) ??
        _text(snapshot['session_key']) ??
        _text(snapshot['resumed']) ??
        _text(info['stored_session_id']) ??
        sessionId;

    if (previousRuntimeId != null &&
        previousSubscriptionId != null &&
        (previousRuntimeId != runtimeId || previousSubscriptionId != nextSubscriptionId)) {
      // Hermes TUI/Desktop adoptAttachment: release the previous viewer hold and
      // stamp tui_close when switching away so the old chat returns to history.
      unawaited(
        _detachSessionAttachment(
          previousRuntimeId,
          previousSubscriptionId,
          endReason: previousRuntimeId != runtimeId ? 'tui_close' : null,
        ),
      );
    }
    if (previousRuntimeId != null && previousRuntimeId != runtimeId) {
      _retiredSessionIds.add(previousRuntimeId);
    }
    _retiredSessionIds.remove(runtimeId);

    _sessionId = runtimeId;
    _storedSessionId = storedId;
    _sessionTitle = _text(info['title']) ?? _text(snapshot['title']);
    _subscriptionId = nextSubscriptionId;
    _sessionNeedsReattach = false;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    messages.clear();
    error = null;
    prefillText = null;
    sessionYolo = false;
    modelConfirmation = null;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();

    _applySessionPayload(snapshot);
    _appendTranscriptRows(snapshot['messages'] ?? snapshot['display_messages']);
    _applyPendingRows(
      snapshot['pending'] ?? snapshot['pending_submissions'] ?? info['pending_submissions'] ?? info['pending'],
    );
    _hydrateSessionPrompts(snapshot);
    // 恢复前原生层可能已收到重投，优先使用它持有的真实请求绑定。
    if (_pendingPrompts.isNotEmpty) unawaited(_refreshInteractions(runtimeId, seq));
    final statusText = _text(snapshot['status']);
    turnRunning =
        snapshot['running'] == true ||
        statusText == 'working' ||
        statusText == 'waiting' ||
        statusText == 'streaming' ||
        statusText == 'resuming';
    if (_sessionTitle != null) {
      _applyLocalSessionTitle(storedId, _sessionTitle!);
    }
    _autoRestoreDone = true;
    if (!fromAutoRestore) _autoRestoreSuppressed = true;
    _notify();
    return true;
  }

  void _appendTranscriptRows(Object? rawRows) {
    if (rawRows is! List) return;
    const timelineKinds = {
      'async_delegation_complete',
      'auto_continue',
      'model_switch',
      'personality_switch',
      'plugin_card',
      'process_complete',
    };
    for (final raw in rawRows) {
      if (raw is! Map) continue;
      final row = raw.cast<Object?, Object?>();
      final role = (_text(row['role']) ?? '').toLowerCase();
      final displayKind = _text(row['display_kind']);
      if (displayKind == 'hidden') continue;

      if (role == 'tool') {
        final name = _text(row['name']) ?? _text(row['tool_name']) ?? 'tool';
        final context = _text(row['context']);
        String? labelText;
        final labels = row['labels'];
        if (labels is List) {
          final parts = <String>[];
          for (final label in labels) {
            if (label is Map) {
              final text = _text(label['text']);
              if (text != null) parts.add(text);
            } else if (label is String && label.trim().isNotEmpty) {
              parts.add(label.trim());
            }
          }
          if (parts.isNotEmpty) labelText = parts.join(' · ');
        }
        final rawArgs = row['args'];
        final argsText = rawArgs is Map && rawArgs.isNotEmpty
            ? _pretty(rawArgs)
            : rawArgs is List && rawArgs.isNotEmpty
            ? _pretty(rawArgs)
            : null;
        final detail = context ?? labelText ?? argsText ?? _transcriptText(row['content']);
        messages.add(
          HermesChatMessage(
            id: _nextMessageId++,
            role: HermesChatRole.tool,
            toolId: _text(row['tool_call_id']),
            toolName: name,
            detail: detail,
          ),
        );
        continue;
      }

      final text = _transcriptText(row['text'] ?? row['content'])?.trim() ?? '';
      if (text.isEmpty) continue;
      if (displayKind != null && timelineKinds.contains(displayKind)) {
        messages.add(HermesChatMessage(id: _nextMessageId++, role: HermesChatRole.notice, text: text));
        continue;
      }
      switch (role) {
        case 'user':
          messages.add(HermesChatMessage(id: _nextMessageId++, role: HermesChatRole.user, text: text));
        case 'assistant':
          messages.add(HermesChatMessage(id: _nextMessageId++, role: HermesChatRole.assistant, text: text));
        case 'system':
          messages.add(HermesChatMessage(id: _nextMessageId++, role: HermesChatRole.notice, text: text));
        default:
          break;
      }
    }
  }

  static String? _transcriptText(Object? value) {
    if (value == null) return null;
    if (value is String) return value;
    if (value is num || value is bool) return value.toString();
    if (value is List) {
      final parts = <String>[];
      for (final part in value) {
        if (part is String) {
          if (part.trim().isNotEmpty) parts.add(part.trim());
          continue;
        }
        if (part is! Map) continue;
        final type = _text(part['type']);
        if (type != null && type.toLowerCase().contains('image')) {
          parts.add('[图片]');
          continue;
        }
        final text = _text(part['text']);
        if (text != null) parts.add(text);
      }
      return parts.isEmpty ? null : parts.join('\n');
    }
    if (value is Map) {
      final text = _text(value['text']);
      if (text != null) return text;
    }
    return _pretty(value);
  }

  void _hydrateSessionPrompts(Map<Object?, Object?> snapshot) {
    final prompts = snapshot['prompts'];
    if (prompts is List) {
      for (final raw in prompts) {
        if (raw is! Map) continue;
        final payload = Map<Object?, Object?>.from(raw.cast<Object?, Object?>());
        payload['session_id'] ??= _sessionId;
        _dispatchPromptPayload(payload);
      }
    }
    final pendingApproval = snapshot['pending_approval'];
    if (pendingApproval is Map) {
      final payload = Map<Object?, Object?>.from(pendingApproval.cast<Object?, Object?>());
      payload['session_id'] ??= _sessionId;
      _dispatchPromptPayload(payload);
    }
    final openRequests = snapshot['open_requests'];
    if (openRequests is List) {
      for (final raw in openRequests) {
        if (raw is! Map) continue;
        final request = raw.cast<Object?, Object?>();
        final normalized = _normalizeServerRequestMethod(_text(request['method']));
        if (normalized == null) continue;
        final requestId = _text(request['id']) ?? _text(request['request_id']);
        if (requestId == null) continue;
        final payload = Map<Object?, Object?>.from(_map(request['params']));
        payload['session_id'] ??= _sessionId;
        _upsertServerRequestPrompt(
          method: normalized,
          requestId: requestId,
          params: payload,
          generation: _int(payload['execution_generation']) ?? _executionGeneration,
        );
      }
    }
  }

  static String? _normalizeServerRequestMethod(String? method) {
    if (method == 'approval' || method == 'approval.request') return 'approval';
    if (method == 'clarify' || method == 'clarify.request') return 'clarify';
    return null;
  }

  /// Adds an unanswered server→client request (`gateway.server_request` or a
  /// replayed `session.resume.open_requests` entry). Preserves the frame's
  /// request id as `bridgeRequestId` so the answer goes back through
  /// `gateway.respond`, not the canonical `approval.respond`/`clarify.respond`.
  void _upsertServerRequestPrompt({
    required String method,
    required String requestId,
    required Map<Object?, Object?> params,
    int? generation,
  }) {
    if (method == 'approval') {
      final request = HermesApprovalRequest.fromMap(params);
      final promptId = request.requestId.isNotEmpty
          ? request.requestId
          : _text(params['prompt_id']) ?? _text(params['request_id']);
      _upsertPrompt(
        HermesPendingPrompt(
          kind: HermesPromptKind.approval,
          bridgeRequestId: requestId,
          sessionId: _text(params['session_id']) ?? _sessionId,
          promptId: promptId,
          executionGeneration: generation ?? _int(params['execution_generation']) ?? _executionGeneration,
          command: request.command,
          description: request.description,
          choices: request.choices,
          approvalKind: request.approvalKind,
          toolName: request.toolName,
          path: request.path,
          access: request.access,
          host: request.host,
          risk: request.risk,
          allowSession: request.allowSession,
          allowPermanent: request.allowPermanent,
          smartDenied: request.smartDenied,
        ),
      );
      return;
    }

    final questions = <Map<Object?, Object?>>[];
    final rawQuestions = params['questions'];
    if (rawQuestions is List) {
      for (final raw in rawQuestions) {
        if (raw is Map) questions.add(raw.cast<Object?, Object?>());
      }
    }
    String? question;
    String? promptId;
    var choices = const <String>[];
    var multiSelect = false;
    var qids = const <String>[];
    if (questions.isNotEmpty) {
      final ids = <String>[];
      for (var i = 0; i < questions.length; i++) {
        final item = questions[i];
        ids.add(_text(item['qid']) ?? _text(item['id']) ?? '${i + 1}');
      }
      qids = ids;
      if (questions.length == 1) {
        final q = questions.first;
        question = _text(q['question']) ?? _text(params['question']);
        choices = _strings(q['choices']);
        multiSelect = q['multi_select'] == true;
        promptId = ids.first;
      } else {
        final lines = <String>[];
        for (var i = 0; i < questions.length; i++) {
          final text = _text(questions[i]['question']);
          if (text != null) lines.add('${i + 1}. $text');
        }
        question = lines.isEmpty ? _text(params['question']) : lines.join('\n');
        promptId = ids.first;
        choices = const [];
        multiSelect = false;
      }
    } else {
      question = _text(params['question']);
      choices = _strings(params['choices']);
      multiSelect = params['multi_select'] == true;
      promptId = _text(params['prompt_id']) ?? _text(params['request_id']);
    }
    _upsertPrompt(
      HermesPendingPrompt(
        kind: HermesPromptKind.clarify,
        bridgeRequestId: requestId,
        sessionId: _text(params['session_id']) ?? _sessionId,
        promptId: promptId,
        executionGeneration: generation ?? _int(params['execution_generation']) ?? _executionGeneration,
        question: question,
        description: _text(params['description']),
        choices: choices,
        multiSelect: multiSelect,
        clarifyQids: List.unmodifiable(qids),
        questions: [
          for (var i = 0; i < questions.length; i++) {...questions[i], 'qid': qids[i]},
        ],
        answers: _map(params['answers']),
      ),
    );
  }

  Future<void> _maybeReattachSession() async {
    if (status.connection != 'connected' || _sessionId == null || !_sessionNeedsReattach) return;
    _sessionNeedsReattach = false;
    final future = _reattachCurrentSession();
    _restoreFuture = future;
    try {
      await future;
    } catch (_) {
      // Best effort; auto-restore or the next prompt recovers.
    } finally {
      if (identical(_restoreFuture, future)) _restoreFuture = null;
    }
  }

  Future<void> _reattachCurrentSession() async {
    final target = _storedSessionId ?? _sessionId;
    if (target == null) return;
    if (sessionBusy) {
      _sessionNeedsReattach = true;
      return;
    }
    final beforeSeq = _sessionSwitchSeq;
    _beginSessionAction();
    _notify();
    var ok = false;
    try {
      ok = await _resumeSessionInternal(target, fromAutoRestore: true);
    } catch (_) {
      ok = false;
    } finally {
      _finishSessionAction();
    }
    if (ok) {
      _notify();
      return;
    }
    // A newer transition or a dropped connection owns the state now.
    if (status.connection != 'connected' || (_sessionId != null && _sessionSwitchSeq != beforeSeq + 1)) {
      _notify();
      return;
    }
    // The gateway no longer recognises the old runtime: clear the stale handle
    // and fall back to the normal most-recent restore path.
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _subscriptionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    turnRunning = false;
    sessionYolo = false;
    modelConfirmation = null;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
    queuedPrompts = const [];
    _cancellingQueuedIds.clear();
    messages.clear();
    error = null;
    _autoRestoreDone = true;
    _autoRestoreSuppressed = false;
    _notify();
    await _restoreMostRecentSession();
  }

  Future<void> _maybeAutoRestoreSession() async {
    if (status.connection != 'connected' || _sessionId != null || messages.isNotEmpty) return;
    if (_autoRestoreDone || _autoRestoreSuppressed) return;
    _autoRestoreDone = true;
    final future = _restoreMostRecentSession();
    _restoreFuture = future;
    try {
      await future;
    } catch (_) {
      // Auto-restore is optional; keep the welcome screen on failure.
    } finally {
      if (identical(_restoreFuture, future)) _restoreFuture = null;
    }
  }

  Future<void> _restoreMostRecentSession() async {
    try {
      final recent = await _gatewayRequest('session.most_recent', const {});
      if (status.connection != 'connected' || _sessionId != null || _autoRestoreSuppressed) return;
      final id = _text(recent['session_id']);
      if (id == null || sessionBusy) return;
      _beginSessionAction();
      _notify();
      try {
        await _resumeSessionInternal(id, fromAutoRestore: true);
      } catch (_) {
        // Keep the welcome screen when the last session cannot be restored.
      } finally {
        _finishSessionAction();
        _notify();
      }
    } catch (_) {
      // `session.most_recent` is optional on older gateways.
    }
  }

  Future<void> _refreshSessionFences({String? expectedSessionId, int? expectedSeq}) async {
    final id = _sessionId;
    if (id == null) return;
    if (expectedSessionId != null && (expectedSessionId != id || expectedSeq != _sessionSwitchSeq)) return;
    try {
      final snapshot = await _gatewayRequest('session.resume', {'session_id': id});
      final runtimeId = _text(snapshot['session_id']) ?? id;
      final subscriptionId = _text(snapshot['subscription_id']);
      final stale =
          id != _sessionId ||
          (expectedSessionId != null && (expectedSessionId != _sessionId || expectedSeq != _sessionSwitchSeq));
      if (stale) {
        _discardStaleAttachment(runtimeId, subscriptionId);
        return;
      }
      _applySessionPayload(snapshot);
      _hydrateSessionPrompts(snapshot);
    } catch (_) {
      // Best effort; the next mutation reports its own fence refusal.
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
        await loadPendingApprovals();
        await loadSessions(query: sessionsQuery, silent: true);
        await _maybeReattachSession();
        await _maybeAutoRestoreSession();
      } while (_backendLoadAgain && status.connection == 'connected');
    } finally {
      _backendLoadInFlight = false;
    }
  }

  void _resetBackendState({required bool clearMessages}) {
    _sessionId = null;
    _storedSessionId = null;
    _sessionTitle = null;
    _subscriptionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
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
    _autoRestoreDone = false;
    _autoRestoreSuppressed = false;
    _sessionNeedsReattach = false;
    _restoreFuture = null;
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

  void _noteConnectionState({required bool wasConnected, String? nextState}) {
    if (wasConnected && nextState != 'connected' && _sessionId != null) {
      _sessionNeedsReattach = true;
      _subscriptionId = null;
    }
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
    if (_sessionId != id || _disposed) return;
    await _refreshInteractions(id, _sessionSwitchSeq);
  }

  Future<void> _refreshInteractions(String id, int seq) async {
    try {
      final current = await _client.pendingInteraction(id);
      if (!_disposed && _sessionId == id && _sessionSwitchSeq == seq) _onEvent(current);
    } catch (_) {
      // 旧版宿主没有原生交互队列，保留 Gateway 恢复的卡片。
    }
  }

  // 通知和聊天页共用原生队列；网关独有的旧版及快照请求仍走原有处理路径。
  void _syncInteractions(Map<Object?, Object?> event) {
    if (_sessionId == null || _sessionId != event['session_id']) return;
    final queue = event['prompts'];
    final prompts = queue is List ? queue : [event['prompt']];
    _pendingPrompts.removeWhere((item) => item.nativeInteraction);
    for (final raw in prompts.whereType<Map>()) {
      final p = _map(raw);
      final approval = p['kind'] == 'approval';
      final details = HermesApprovalRequest.fromMap(p);
      final questions = p['questions'];
      final description = [
        if (details.description != null) details.description,
        if (p['edit'] != null) _pretty(p['edit']),
      ].join('\n');
      _upsertPrompt(
        HermesPendingPrompt(
          kind: approval ? HermesPromptKind.approval : HermesPromptKind.clarify,
          nativeInteraction: true,
          sessionId: _sessionId,
          promptId: _text(p['prompt_id']),
          bridgeRequestId: _text(p['requestId']),
          executionGeneration: _int(p['execution_generation']),
          command: details.command,
          description: _text(description),
          approvalKind: _text(p['approvalKind']),
          toolName: details.toolName,
          path: details.path,
          access: details.access,
          host: details.host,
          risk: details.risk,
          smartDenied: details.smartDenied,
          allowSession: details.allowSession,
          allowPermanent: details.allowPermanent,
          choices: _strings(p['choices']),
          question: _text(p['question']),
          multiSelect: p['multi_select'] == true,
          questions: [
            if (questions is List)
              for (final q in questions.whereType<Map>()) _map(q),
          ],
          answers: _map(p['answers']),
        ),
      );
    }
    _notify();
  }

  void _onEvent(Map<Object?, Object?> event) {
    switch (_text(event['type'])) {
      case 'focus':
        final id = _text(event['session_id']);
        if (id != null) unawaited(_focusNotification(id));
        return;
      case 'interaction':
        _syncInteractions(event);
        return;
      case 'status':
        final next = event['status'];
        if (next is Map) {
          final wasConnected = status.connection == 'connected';
          status = HermesRuntimeStatus.fromMap(next.cast<Object?, Object?>());
          _noteConnectionState(wasConnected: wasConnected, nextState: status.connection);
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
        return;
    }
  }

  void _handleBridgeEvent(String name, Map<Object?, Object?> data) {
    switch (name) {
      case 'gateway.event':
        _handleGatewayEvent(data);
        return;
      case 'gateway.server_request':
        _handleServerRequest(data);
        return;
      case 'connection.state':
        final state = _text(data['state']);
        if (state != null) {
          final wasConnected = status.connection == 'connected';
          status = status.copyWithConnection(state);
          _noteConnectionState(wasConnected: wasConnected, nextState: state);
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

  void _handleGatewayEvent(Map<Object?, Object?> event) {
    final type = _text(event['type']) ?? '';
    final payload = _map(event['payload']);
    if (type == 'session.updated') {
      _handleSessionUpdatedEvent(event, payload);
      return;
    }
    final eventSession = _text(event['session_id']);
    if (eventSession != null && _retiredSessionIds.contains(eventSession)) return;
    if (_sessionId != null && eventSession != null && eventSession != _sessionId) return;
    final payloadSession = _text(payload['session_id']);
    if (payloadSession != null && _retiredSessionIds.contains(payloadSession)) return;
    if (_sessionId != null && payloadSession != null && payloadSession != _sessionId) {
      return;
    }
    final generation = _int(event['execution_generation']) ?? _int(payload['execution_generation']);
    if (generation != null) _executionGeneration = generation;
    _applySessionPayload(payload);

    switch (type) {
      case 'message.start':
        turnRunning = true;
        _beginAssistant();
        _notify();
        return;
      case 'message.delta':
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) {
          _appendAssistant(text);
          _notify();
        }
        return;
      case 'message.interim':
        if (payload['already_streamed'] == true) return;
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) {
          _appendAssistant(text);
          _notify();
        }
        return;
      case 'tool.start':
        _startTool(payload);
        _notify();
        return;
      case 'tool.progress':
        _progressTool(payload);
        _notify();
        return;
      case 'tool.complete':
        _completeTool(payload);
        _notify();
        return;
      case 'message.complete':
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) _finishAssistant(text);
        turnRunning = false;
        _notify();
        return;
      case 'error':
        final message = _text(payload['message']) ?? 'Hermes 返回错误';
        error = message;
        _add(HermesChatRole.error, message);
        turnRunning = false;
        _notify();
        return;
      case 'approval.request':
      case 'clarify.request':
        final promptPayload = Map<Object?, Object?>.from(payload);
        promptPayload['session_id'] ??= eventSession ?? _sessionId;
        if (generation != null) promptPayload['execution_generation'] ??= generation;
        _dispatchPromptPayload(promptPayload);
        return;
      case 'request.cancel':
        final requestId = _text(payload['request_id']) ?? _text(payload['id']);
        if (requestId != null) {
          final removed = _pendingPrompts.where((prompt) => prompt.bridgeRequestId == requestId).toList();
          for (final prompt in removed) {
            _removePrompt(prompt, notify: false);
          }
        }
        _notify();
        return;
      case 'approval.settled':
      case 'clarify.settled':
      case 'approval.cancelled':
      case 'clarify.cancelled':
      case 'approval.cancel':
      case 'clarify.cancel':
        final promptId = _text(payload['prompt_id']) ?? _text(payload['request_id']);
        if (promptId != null) {
          final removed = _pendingPrompts.where((prompt) => prompt.promptId == promptId).toList();
          for (final prompt in removed) {
            _removePrompt(prompt, notify: false);
          }
        } else if (type == 'approval.settled') {
          for (final prompt in _pendingPrompts.where((prompt) => prompt.kind == HermesPromptKind.approval).toList()) {
            _removePrompt(prompt, notify: false);
          }
        }
        _notify();
        return;
      case 'session.info':
        // Pending-queue fanout carries the current admission queue and fence.
        if (payload.containsKey('pending')) {
          _applyPendingRows(payload['pending']);
        } else if (payload.containsKey('pending_submissions')) {
          _applyPendingRows(payload['pending_submissions']);
        }
        _notify();
        return;
      default:
        return;
    }
  }

  void _handleSessionUpdatedEvent(Map<Object?, Object?> event, Map<Object?, Object?> payload) {
    final ids = <String>{
      ?_text(event['session_id']),
      ?_text(payload['session_id']),
      ?_text(payload['stored_session_id']),
    };
    if (ids.isEmpty) return;
    if (ids.any(_retiredSessionIds.contains)) return;
    final operation = _text(payload['operation']) ?? '';
    final revision = _int(payload['revision']);
    final title = _text(payload['title']);
    final bool? pinned = payload.containsKey('pinned') ? payload['pinned'] == true : null;
    final removed = operation == 'delete' || payload['archived'] == true || payload['hidden'] == true;
    final matchesCurrent =
        _sessionId != null && ids.contains(_sessionId) || _storedSessionId != null && ids.contains(_storedSessionId);

    if (matchesCurrent && !removed) {
      final currentRevision = _sessionRevision;
      if (revision != null && currentRevision != null && revision < currentRevision) {
        // A replayed older receipt must never rewind the current session.
        return;
      }
      _applySessionPayload(payload);
      if (revision != null) _sessionRevision = revision;
      if (title != null) _sessionTitle = title;
    }

    var changed = false;
    final next = <HermesSessionSummary>[];
    for (final row in sessions) {
      if (!_rowMatchesAnyId(row, ids)) {
        next.add(row);
        continue;
      }
      if (removed) {
        changed = true;
        continue;
      }
      var updated = row;
      if (title != null && title != row.title) {
        updated = updated.copyWith(title: title);
        changed = true;
      }
      if (pinned != null && pinned != row.pinned) {
        updated = updated.copyWith(pinned: pinned);
        changed = true;
      }
      next.add(updated);
    }
    if (changed) sessions = _sortSessions(next);
    _notify();
  }

  void _handleServerRequest(Map<Object?, Object?> data) {
    final normalized = _normalizeServerRequestMethod(_text(data['method']));
    final requestId = _text(data['requestId']);
    if (normalized == null || requestId == null) return;
    final params = Map<Object?, Object?>.from(_map(data['params']));
    params['session_id'] ??= _sessionId;
    if (_sessionId != null && params['session_id'] != _sessionId) return;
    _upsertServerRequestPrompt(
      method: normalized,
      requestId: requestId,
      params: params,
      generation: _int(data['execution_generation']),
    );
    _notify();
  }

  void _dispatchPromptPayload(Map<Object?, Object?> payload) {
    final kindRaw = _text(payload['kind']);
    final isClarify = kindRaw == 'clarify' || payload.containsKey('question') || payload.containsKey('questions');
    final generation = _int(payload['execution_generation']) ?? _executionGeneration;
    if (isClarify) {
      var question = _text(payload['question']);
      var choices = _strings(payload['choices']);
      var multiSelect = payload['multi_select'] == true;
      final rawQuestions = payload['questions'];
      if (question == null && rawQuestions is List && rawQuestions.isNotEmpty) {
        final lines = <String>[];
        for (var i = 0; i < rawQuestions.length; i++) {
          final raw = rawQuestions[i];
          if (raw is! Map) continue;
          final q = raw.cast<Object?, Object?>();
          final text = _text(q['question']) ?? _text(q['q']);
          if (text != null) lines.add(rawQuestions.length > 1 ? '${i + 1}. $text' : text);
          if (choices.isEmpty) choices = _strings(q['choices']);
          if (q['multi_select'] == true) multiSelect = true;
        }
        question = lines.isEmpty ? null : lines.join('\n');
      }
      _upsertPrompt(
        HermesPendingPrompt(
          kind: HermesPromptKind.clarify,
          sessionId: _text(payload['session_id']) ?? _sessionId,
          promptId: _text(payload['prompt_id']) ?? _text(payload['request_id']),
          executionGeneration: generation,
          question: question,
          description: _text(payload['description']),
          choices: choices,
          multiSelect: multiSelect,
        ),
      );
    } else {
      final request = HermesApprovalRequest.fromMap(payload);
      final promptId = request.requestId.isNotEmpty ? request.requestId : _text(payload['prompt_id']);
      _upsertPrompt(
        HermesPendingPrompt(
          kind: HermesPromptKind.approval,
          sessionId: _text(payload['session_id']) ?? _sessionId,
          promptId: promptId,
          executionGeneration: generation,
          command: request.command,
          description: request.description,
          choices: request.choices,
          approvalKind: request.approvalKind,
          toolName: request.toolName,
          path: request.path,
          access: request.access,
          host: request.host,
          risk: request.risk,
          allowSession: request.allowSession,
          allowPermanent: request.allowPermanent,
          smartDenied: request.smartDenied,
        ),
      );
    }
    _notify();
  }

  void _upsertPrompt(HermesPendingPrompt prompt) {
    final index = _pendingPrompts.indexWhere((existing) {
      if (existing.sessionId != prompt.sessionId || existing.kind != prompt.kind) return false;
      if (existing.bridgeRequestId != null && prompt.bridgeRequestId != null) {
        return existing.bridgeRequestId == prompt.bridgeRequestId;
      }
      if (prompt.promptId != null && existing.promptId == prompt.promptId) return true;
      return false;
    });
    if (index >= 0) {
      if (prompt.nativeInteraction) _pendingPrompts[index] = prompt;
      // Keep the richer record (usually the live event); never duplicate a
      // replayed prompt.
      return;
    }
    _pendingPrompts.add(prompt);
  }

  void _removePrompt(HermesPendingPrompt prompt, {bool notify = true}) {
    _pendingPrompts.removeWhere(
      (item) =>
          identical(item, prompt) ||
          (prompt.promptId != null && item.promptId == prompt.promptId) ||
          (prompt.bridgeRequestId != null && item.bridgeRequestId == prompt.bridgeRequestId),
    );
    _promptErrors.remove(prompt.key);
    if (notify) _notify();
  }

  /// Reads revision/generation/model/approval fields from session responses,
  /// updates and events. Unknown/absent fields leave existing state untouched.
  void _applySessionPayload(Map<Object?, Object?> payload) {
    final revision = _int(payload['revision']);
    if (revision != null) _sessionRevision = revision;
    final generation = _int(payload['execution_generation']);
    if (generation != null) _executionGeneration = generation;

    final info = payload['info'];
    if (info is Map) {
      final infoMap = info.cast<Object?, Object?>();
      final model = _text(infoMap['model']);
      if (model != null) currentModel = model;
      final provider = _text(infoMap['provider']);
      if (provider != null) currentProvider = provider;
      final title = _text(infoMap['title']);
      if (title != null) {
        _sessionTitle = title;
        _applyLocalSessionTitle(_storedSessionId ?? _sessionId, title);
      }
      final mode = _text(infoMap['approval_mode']);
      if (mode != null) {
        approvalMode = mode;
        approvalModeLoaded = true;
      }
      if (infoMap.containsKey('yolo')) sessionYolo = infoMap['yolo'] == true;
    } else {
      final model = _text(payload['model']);
      if (model != null) currentModel = model;
      final provider = _text(payload['provider']);
      if (provider != null) currentProvider = provider;
      final title = _text(payload['title']);
      if (title != null) {
        _sessionTitle = title;
        _applyLocalSessionTitle(_storedSessionId ?? _sessionId, title);
      }
      final mode = _text(payload['approval_mode']);
      if (mode != null) {
        approvalMode = mode;
        approvalModeLoaded = true;
      }
      if (payload.containsKey('yolo')) sessionYolo = payload['yolo'] == true;
    }
  }

  void _beginAssistant() {
    if (_assistantId != null) {
      final existing = _messageById(_assistantId!);
      if (existing != null && existing.text.trim().isEmpty) return;
    }
    final message = _add(HermesChatRole.assistant, '');
    _assistantId = message.id;
  }

  void _appendAssistant(String text) {
    if (_assistantId == null) _beginAssistant();
    final message = _messageById(_assistantId!);
    if (message == null) return;
    message.text += text;
  }

  void _finishAssistant(String text) {
    if (_assistantId == null) _beginAssistant();
    final message = _messageById(_assistantId!);
    if (message == null) return;
    if (text.isNotEmpty) message.text = text;
    _assistantId = null;
  }

  void _startTool(Map<Object?, Object?> payload) {
    final toolId = _text(payload['tool_id']) ?? 'tool-${_nextMessageId + 1}';
    final name = _text(payload['name']) ?? 'tool';
    final message = HermesChatMessage(
      id: _nextMessageId++,
      role: HermesChatRole.tool,
      toolId: toolId,
      toolName: name,
      detail: name.startsWith('phone_')
          ? '正在请求手机操作…'
          : _text(payload['preview']) ??
                _text(payload['args_text']) ??
                _text(payload['context']) ??
                _pretty(payload['args']),
      running: true,
    );
    messages.add(message);
  }

  void _progressTool(Map<Object?, Object?> payload) {
    final message = _toolById(_text(payload['tool_id']) ?? _text(payload['tool_call_id']));
    if (message == null) return;
    message.progress = _int(payload['percent']);
    final detail = _text(payload['message']);
    if (detail != null && message.toolName?.startsWith('phone_') != true) message.detail = detail;
  }

  void _completeTool(Map<Object?, Object?> payload) {
    final message = _toolById(_text(payload['tool_id']) ?? _text(payload['tool_call_id']));
    if (message == null) return;
    message.running = false;
    if (message.toolName?.startsWith('phone_') == true) {
      var result = _decodeResult(payload['result'] ?? payload['result_text']);
      if (result is Map && result['_multimodal'] == true) result = _decodeResult(result['text_summary']);
      if (result is Map && result['success'] is bool) {
        message.failed = result['success'] == false;
        final data = _map(result['data']);
        final error = _map(result['error']);
        message.detail = message.failed
            ? _text(error['message']) ?? '手机操作失败'
            : _text(data['text']) ?? (data['entered'] == true ? '已输入 ${data['length']} 个字符' : '手机操作已完成');
      } else {
        // Gateway 的多模态回执可能含有整张截图，不在工具卡片中输出图片编码。
        message.detail = '已收到手机工具回执';
      }
      return;
    }
    message.detail =
        _text(payload['summary']) ??
        _formatResult(payload['result']) ??
        _text(payload['result_text']) ??
        message.detail;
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

  HermesChatMessage? _toolById(String? id) {
    if (id == null) return null;
    for (final message in messages.reversed) {
      if (message.role == HermesChatRole.tool && message.toolId == id) return message;
    }
    return null;
  }

  HermesChatMessage _add(HermesChatRole role, String text, {String? label, int imageCount = 0}) {
    final message = HermesChatMessage(
      id: _nextMessageId++,
      role: role,
      text: text,
      label: label,
      imageCount: imageCount,
    );
    messages.add(message);
    return message;
  }

  HermesChatMessage? _messageById(int id) {
    for (final message in messages) {
      if (message.id == id) return message;
    }
    return null;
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
  HermesRuntimeStatus copyWithConnection(String connection) => HermesRuntimeStatus(
    phase: phase,
    bridgeReady: bridgeReady,
    connection: connection,
    canonical: canonical,
    profileId: profileId,
    instanceId: instanceId,
    error: error,
    errorCode: errorCode,
    installProgress: installProgress,
    runtimeVersion: runtimeVersion,
    runtimeHostVersion: runtimeHostVersion,
    runtimeCapabilities: runtimeCapabilities,
  );
}
