import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../phone/phone_channel.dart';
import 'hermes_connection_config.dart';
import 'hermes_control_models.dart';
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
  });

  final int id;
  final HermesChatRole role;
  String text;
  final String? toolId;
  final String? toolName;
  String? detail;
  bool running;
  bool failed = false;
  int? progress;

  /// Title shown by system cards (e.g. `/status` or `/usage`).
  final String? label;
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
  HermesChatController({HermesRuntimeClient? client, PhoneChannel? phone})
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

  /// Text a command wants placed in the composer (e.g. `/undo`).
  String? prefillText;

  StreamSubscription<Map<Object?, Object?>>? _subscription;
  String? _sessionId;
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

  String? get sessionId => _sessionId;

  List<HermesPendingPrompt> get pendingPrompts => List.unmodifiable(_pendingPrompts);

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

  Future<void> send(String raw, {String? display}) async {
    final text = raw.trim();
    if (text.isEmpty || turnRunning) return;
    final bubble = (display?.trim().isNotEmpty ?? false) ? display!.trim() : text;
    error = null;
    _pendingPrompts.clear();
    _promptErrors.clear();
    _add(HermesChatRole.user, bubble);
    _executionGeneration = null;
    turnRunning = true;
    _notify();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _gatewayRequest('prompt.submit', {
        'session_id': _sessionId,
        'text': text,
        'submission_id': 'dart-${DateTime.now().microsecondsSinceEpoch}',
      });
      _applySessionPayload(_map(result));
      final generation = _int(_map(result)['execution_generation']);
      if (generation != null) _executionGeneration ??= generation;
    } catch (failure) {
      turnRunning = false;
      error = _describe(failure);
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

  Future<void> respondToPrompt(HermesPendingPrompt prompt, String answer, {String? reason}) async {
    if (_respondingPromptKeys.contains(prompt.key)) return;
    _respondingPromptKeys.add(prompt.key);
    _promptErrors.remove(prompt.key);
    _notify();
    final trimmedReason = reason?.trim();
    try {
      if (prompt.bridgeRequestId != null) {
        final result = <String, Object?>{
          if (prompt.kind == HermesPromptKind.approval) 'choice': answer,
          if (prompt.kind == HermesPromptKind.approval && trimmedReason != null && trimmedReason.isNotEmpty)
            'reason': trimmedReason,
          if (prompt.kind == HermesPromptKind.clarify) 'answers': {prompt.promptId ?? 'answer': answer},
        };
        await _client.bridgeCall('gateway.respond', {'requestId': prompt.bridgeRequestId, 'result': result});
      } else if (prompt.kind == HermesPromptKind.approval) {
        await _gatewayRequest('approval.respond', {
          'session_id': prompt.sessionId ?? _sessionId,
          if (prompt.promptId != null) 'request_id': prompt.promptId,
          'choice': answer,
          'all': false,
          if (trimmedReason != null && trimmedReason.isNotEmpty) 'reason': trimmedReason,
        });
      } else {
        await _gatewayRequest('clarify.respond', {
          'session_id': prompt.sessionId ?? _sessionId,
          if (prompt.promptId != null) 'prompt_id': prompt.promptId,
          if (prompt.executionGeneration != null) 'execution_generation': prompt.executionGeneration,
          'answer': answer,
        });
      }
      _removePrompt(prompt);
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

  /// Clears the current conversation locally. The next prompt creates a fresh
  /// Hermes session; no slash command has to be typed.
  Future<void> runNewConversation() async {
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
    if (_sessionId != null) _retiredSessionIds.add(_sessionId!);
    _sessionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    turnRunning = false;
    sessionYolo = false;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
    prefillText = null;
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
      final result = await _mutateSession('rename', {'title': trimmed});
      _applySessionPayload(result);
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
    final result = await _client.bridgeCall('gateway.request', {'method': method, 'params': params});
    if (result is Map) return result.cast<Object?, Object?>();
    if (result == null) return const <Object?, Object?>{};
    return {'value': result};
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
    final params = <String, Object?>{'source': 'gui'};
    final cwd = connectionConfig.effectiveCwd;
    if (cwd.isNotEmpty) params['cwd'] = cwd;
    final result = await _gatewayRequest('session.create', params);
    final id = _text(result['session_id']);
    if (id == null) {
      throw const HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
    }
    _sessionId = id;
    _applySessionPayload(result);
    final info = _map(result['info']);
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
  /// another client (or a prompt settling) moved the session fences.
  Future<Map<Object?, Object?>> _mutateSession(
    String operation,
    Map<String, Object?> payload, {
    bool allowFenceRetry = true,
  }) async {
    for (var attempt = 0; attempt < 2; attempt++) {
      final revision = _sessionRevision ?? 0;
      final generation = _executionGeneration ?? 0;
      final requestId = 'hermes-go-${DateTime.now().microsecondsSinceEpoch.toRadixString(16)}-${++_requestSeq}';
      try {
        final result = await _gatewayRequest('session.mutate', {
          'session_id': _sessionId,
          'request_id': requestId,
          'expected_revision': revision,
          'expected_generation': generation,
          'operation': operation,
          'payload': payload,
        });
        _applySessionPayload(result);
        return result;
      } catch (failure) {
        final reason = _rpcReason(failure);
        final fenceMoved = reason == 'revision_conflict' || reason == 'stale_generation';
        if (!fenceMoved || !allowFenceRetry || attempt > 0) rethrow;
        final data = _rpcData(failure);
        final nextRevision = _int(data['revision']);
        final nextGeneration = _int(data['execution_generation']);
        if (nextRevision != null) _sessionRevision = nextRevision;
        if (nextGeneration != null) _executionGeneration = nextGeneration;
        if (nextRevision == null || nextGeneration == null) {
          await _refreshSessionFences();
        }
      }
    }
    throw StateError('session.mutate retry loop exhausted');
  }

  Future<void> _refreshSessionFences() async {
    final id = _sessionId;
    if (id == null) return;
    try {
      final snapshot = await _gatewayRequest('session.resume', {'session_id': id});
      _applySessionPayload(snapshot);
      final prompts = snapshot['prompts'];
      if (prompts is List) {
        for (final raw in prompts) {
          if (raw is Map) _dispatchPromptPayload(raw.cast<Object?, Object?>());
        }
      }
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
      } while (_backendLoadAgain && status.connection == 'connected');
    } finally {
      _backendLoadInFlight = false;
    }
  }

  void _resetBackendState({required bool clearMessages}) {
    _sessionId = null;
    _sessionRevision = null;
    _executionGeneration = null;
    _assistantId = null;
    turnRunning = false;
    sessionYolo = false;
    _pendingPrompts.clear();
    _respondingPromptKeys.clear();
    _promptErrors.clear();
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
    error = null;
    _profileName = null;
    if (clearMessages) messages.clear();
  }

  // -------------------------------------------------------------------- events

  void _onEvent(Map<Object?, Object?> event) {
    switch (_text(event['type'])) {
      case 'status':
        final next = event['status'];
        if (next is Map) {
          final wasConnected = status.connection == 'connected';
          status = HermesRuntimeStatus.fromMap(next.cast<Object?, Object?>());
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
    final eventSession = _text(event['session_id']);
    if (eventSession != null && _retiredSessionIds.contains(eventSession)) return;
    if (_sessionId != null && eventSession != null && eventSession != _sessionId) return;
    final type = _text(event['type']) ?? '';
    final payload = _map(event['payload']);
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
        _dispatchPromptPayload(payload);
        return;
      case 'clarify.request':
        _dispatchPromptPayload(payload);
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
        // Session snapshots can update model / approval mode in the payload.
        _notify();
        return;
      default:
        return;
    }
  }

  void _handleServerRequest(Map<Object?, Object?> data) {
    final method = _text(data['method']) ?? '';
    final requestId = _text(data['requestId']);
    if (requestId == null) return;
    final params = _map(data['params']);
    final kind = method == 'approval.request'
        ? HermesPromptKind.approval
        : method == 'clarify.request'
        ? HermesPromptKind.clarify
        : null;
    if (kind == null) return;

    if (kind == HermesPromptKind.approval) {
      final request = HermesApprovalRequest.fromMap(params);
      final promptId = request.requestId.isNotEmpty ? request.requestId : _text(params['prompt_id']);
      _upsertPrompt(
        HermesPendingPrompt(
          kind: kind,
          bridgeRequestId: requestId,
          sessionId: _text(params['session_id']) ?? _sessionId,
          promptId: promptId,
          executionGeneration: _int(data['execution_generation']) ?? _int(params['execution_generation']),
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
    } else {
      _upsertPrompt(
        HermesPendingPrompt(
          kind: kind,
          bridgeRequestId: requestId,
          sessionId: _text(params['session_id']) ?? _sessionId,
          promptId: _text(params['prompt_id']) ?? _text(params['request_id']),
          executionGeneration: _int(data['execution_generation']) ?? _int(params['execution_generation']),
          question: _text(params['question']),
          description: _text(params['description']),
          choices: _strings(params['choices']),
          multiSelect: params['multi_select'] == true,
        ),
      );
    }
    _notify();
  }

  void _dispatchPromptPayload(Map<Object?, Object?> payload) {
    final kindRaw = _text(payload['kind']);
    final isClarify = kindRaw == 'clarify' || payload.containsKey('question');
    final generation = _int(payload['execution_generation']) ?? _executionGeneration;
    if (isClarify) {
      _upsertPrompt(
        HermesPendingPrompt(
          kind: HermesPromptKind.clarify,
          sessionId: _text(payload['session_id']) ?? _sessionId,
          promptId: _text(payload['prompt_id']) ?? _text(payload['request_id']),
          executionGeneration: generation,
          question: _text(payload['question']),
          description: _text(payload['description']),
          choices: _strings(payload['choices']),
          multiSelect: payload['multi_select'] == true,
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
      if (prompt.promptId != null && existing.promptId == prompt.promptId) return true;
      if (prompt.bridgeRequestId != null && existing.bridgeRequestId == prompt.bridgeRequestId) {
        return true;
      }
      return false;
    });
    if (index >= 0) {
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

  HermesChatMessage _add(HermesChatRole role, String text, {String? label}) {
    final message = HermesChatMessage(id: _nextMessageId++, role: role, text: text, label: label);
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
    installProgress: installProgress,
  );
}
