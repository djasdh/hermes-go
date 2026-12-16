import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../phone/phone_channel.dart';
import 'hermes_runtime_client.dart';

enum HermesChatRole { user, assistant, tool, error, notice }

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
}

/// Chat-side state machine over the native local runtime and the Hermes
/// Gateway event stream. It stays deliberately independent of widgets so the
/// device UI can be rebuilt without changing the protocol handling.
class HermesChatController extends ChangeNotifier {
  HermesChatController({HermesRuntimeClient? client, PhoneChannel? phone})
      : _client = client ?? HermesRuntimeClient(),
        _phone = phone ?? PhoneChannel();

  final HermesRuntimeClient _client;
  final PhoneChannel _phone;
  final List<HermesChatMessage> messages = [];

  HermesRuntimeStatus status = const HermesRuntimeStatus();
  HermesPendingPrompt? pendingPrompt;
  String? error;
  bool starting = false;
  bool turnRunning = false;

  StreamSubscription<Map<Object?, Object?>>? _subscription;
  String? _sessionId;
  int? _executionGeneration;
  int _nextMessageId = 0;
  int? _assistantId;
  bool _initialized = false;

  String? get sessionId => _sessionId;

  Future<void> initialize() async {
    if (_initialized) return;
    _initialized = true;
    _subscription ??= _client.events.listen(
      _onEvent,
      onError: (Object failure) {
        error = failure.toString();
        notifyListeners();
      },
    );
    await refreshStatus();
  }

  Future<void> refreshStatus() async {
    try {
      status = await _client.status();
      notifyListeners();
    } catch (failure) {
      error = _describe(failure);
      notifyListeners();
    }
  }

  Future<void> startRuntime() async {
    if (starting) return;
    starting = true;
    error = null;
    notifyListeners();
    try {
      await _client.start();
      await _waitForConnection();
    } catch (failure) {
      error = _describe(failure);
    } finally {
      starting = false;
      await refreshStatus();
      notifyListeners();
    }
  }

  Future<void> stopRuntime() async {
    try {
      await _client.stop();
      _sessionId = null;
      _executionGeneration = null;
      _assistantId = null;
      pendingPrompt = null;
      turnRunning = false;
    } catch (failure) {
      error = _describe(failure);
    } finally {
      await refreshStatus();
      notifyListeners();
    }
  }

  Future<void> send(String raw) async {
    final text = raw.trim();
    if (text.isEmpty || turnRunning) return;
    error = null;
    pendingPrompt = null;
    _add(HermesChatRole.user, text);
    _executionGeneration = null;
    turnRunning = true;
    notifyListeners();
    try {
      await _ensureConnected();
      await _ensureSession();
      final result = await _client.bridgeCall('gateway.request', {
        'method': 'prompt.submit',
        'params': {
          'session_id': _sessionId,
          'text': text,
          'submission_id': 'dart-${DateTime.now().microsecondsSinceEpoch}',
        },
      });
      final generation = _int(_map(result)['execution_generation']);
      if (generation != null) _executionGeneration ??= generation;
    } catch (failure) {
      turnRunning = false;
      error = _describe(failure);
      notifyListeners();
    }
  }

  Future<void> stopTurn() async {
    final id = _sessionId;
    final generation = _executionGeneration;
    if (!turnRunning || id == null || generation == null) {
      _add(HermesChatRole.notice, '当前没有正在运行的任务');
      notifyListeners();
      return;
    }
    try {
      // 在请求中断前固定任务编号；等 Gateway 接受本轮停止后，仅停止当时的手机任务。
      final phone = await _phone.status();
      if (id != _sessionId || generation != _executionGeneration || !turnRunning) return;
      await _client.bridgeCall('gateway.request', {
        'method': 'session.interrupt',
        'params': {
          'session_id': id,
          'execution_generation': generation,
        },
      });
      if (id != _sessionId || generation != _executionGeneration) return;
      for (final task in phone.tasks) {
        if (task.sessionId == id && task.active && task.id != null && !task.finishing) {
          await _phone.stopTask(taskId: task.id);
        }
      }
      if (id != _sessionId || generation != _executionGeneration) return;
      _add(HermesChatRole.notice, '已请求停止当前任务');
      turnRunning = false;
      notifyListeners();
    } catch (failure) {
      error = _describe(failure);
      notifyListeners();
    }
  }

  Future<void> respondPrompt(String answer) async {
    final prompt = pendingPrompt;
    if (prompt == null) return;
    pendingPrompt = null;
    notifyListeners();
    try {
      if (prompt.bridgeRequestId != null) {
        final result = prompt.kind == HermesPromptKind.approval
            ? <String, Object?>{'choice': answer}
            : <String, Object?>{
                'answers': {prompt.promptId ?? 'answer': answer},
              };
        await _client.bridgeCall('gateway.respond', {
          'requestId': prompt.bridgeRequestId,
          'result': result,
        });
      } else if (prompt.kind == HermesPromptKind.approval) {
        await _client.bridgeCall('gateway.request', {
          'method': 'approval.respond',
          'params': {
            'session_id': prompt.sessionId ?? _sessionId,
            'execution_generation': prompt.executionGeneration,
            'prompt_id': prompt.promptId,
            'choice': answer,
          },
        });
      } else {
        await _client.bridgeCall('gateway.request', {
          'method': 'clarify.respond',
          'params': {
            'session_id': prompt.sessionId ?? _sessionId,
            'execution_generation': prompt.executionGeneration,
            'prompt_id': prompt.promptId,
            'answer': answer,
          },
        });
      }
      _add(HermesChatRole.notice, '已回复：$answer');
    } catch (failure) {
      error = _describe(failure);
    }
    notifyListeners();
  }

  Future<void> _ensureConnected() async {
    if (status.connection == 'connected') return;
    if (!starting) await startRuntime();
    final deadline = DateTime.now().add(const Duration(minutes: 3));
    while (DateTime.now().isBefore(deadline)) {
      status = await _client.status();
      notifyListeners();
      if (status.connection == 'connected') return;
      if (status.phase == HermesRuntimePhase.error) {
        throw HermesRuntimeException(
          'RUNTIME_ERROR',
          status.error ?? '本机 Hermes 启动失败',
        );
      }
      await Future<void>.delayed(const Duration(seconds: 1));
    }
    throw HermesRuntimeException('CONNECT_TIMEOUT', '等待本机 Hermes 连接超时');
  }

  Future<void> _waitForConnection() async {
    final deadline = DateTime.now().add(const Duration(minutes: 3));
    while (DateTime.now().isBefore(deadline)) {
      status = await _client.status();
      notifyListeners();
      if (status.connection == 'connected') return;
      if (status.phase == HermesRuntimePhase.error) {
        throw HermesRuntimeException(
          'RUNTIME_ERROR',
          status.error ?? '本机 Hermes 启动失败',
        );
      }
      await Future<void>.delayed(const Duration(seconds: 1));
    }
    throw HermesRuntimeException('CONNECT_TIMEOUT', '等待本机 Hermes 连接超时');
  }

  Future<void> _ensureSession() async {
    if (_sessionId != null) return;
    final result = await _client.bridgeCall('gateway.request', {
      'method': 'session.create',
      'params': {
        'source': 'gui',
        'cwd': '/root/workspace',
      },
    });
    final map = _map(result);
    final id = _text(map['session_id']);
    if (id == null) {
      throw HermesRuntimeException('SESSION_CREATE_FAILED', 'Hermes 没有返回 session_id');
    }
    _sessionId = id;
    notifyListeners();
  }

  void _onEvent(Map<Object?, Object?> event) {
    switch (_text(event['type'])) {
      case 'status':
        final next = event['status'];
        if (next is Map) {
          status = HermesRuntimeStatus.fromMap(next.cast<Object?, Object?>());
          notifyListeners();
        }
        return;
      case 'bridge':
        _handleBridgeEvent(
          _text(event['event']) ?? '',
          _map(event['data']),
        );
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
          status = status.copyWithConnection(state);
          notifyListeners();
        }
        return;
      default:
        return;
    }
  }

  void _handleGatewayEvent(Map<Object?, Object?> event) {
    final eventSession = _text(event['session_id']);
    if (_sessionId != null && eventSession != null && eventSession != _sessionId) return;
    final type = _text(event['type']) ?? '';
    final payload = _map(event['payload']);
    final payloadSession = _text(payload['session_id']);
    if (_sessionId != null &&
        payloadSession != null &&
        payloadSession != _sessionId) {
      return;
    }
    final generation =
        _int(event['execution_generation']) ?? _int(payload['execution_generation']);
    if (generation != null) _executionGeneration = generation;

    switch (type) {
      case 'message.start':
        turnRunning = true;
        _beginAssistant();
        notifyListeners();
        return;
      case 'message.delta':
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) {
          _appendAssistant(text);
          notifyListeners();
        }
        return;
      case 'message.interim':
        if (payload['already_streamed'] == true) return;
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) {
          _appendAssistant(text);
          notifyListeners();
        }
        return;
      case 'tool.start':
        _startTool(payload);
        notifyListeners();
        return;
      case 'tool.progress':
        _progressTool(payload);
        notifyListeners();
        return;
      case 'tool.complete':
        _completeTool(payload);
        notifyListeners();
        return;
      case 'message.complete':
        final text = _text(payload['text']);
        if (text != null && text.isNotEmpty) _finishAssistant(text);
        turnRunning = false;
        notifyListeners();
        return;
      case 'error':
        final message = _text(payload['message']) ?? 'Hermes 返回错误';
        error = message;
        _add(HermesChatRole.error, message);
        turnRunning = false;
        notifyListeners();
        return;
      case 'approval.request':
        _showPrompt(HermesPromptKind.approval, payload);
        return;
      case 'clarify.request':
        _showPrompt(HermesPromptKind.clarify, payload);
        return;
      case 'approval.settled':
      case 'clarify.settled':
        final promptId = _text(payload['prompt_id']);
        if (pendingPrompt == null || promptId == null || pendingPrompt!.promptId == promptId) {
          pendingPrompt = null;
          notifyListeners();
        }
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
    pendingPrompt = HermesPendingPrompt(
      kind: kind,
      bridgeRequestId: requestId,
      sessionId: _text(params['session_id']) ?? _sessionId,
      promptId: _text(params['request_id']) ?? _text(params['prompt_id']),
      executionGeneration:
          _int(data['execution_generation']) ?? _int(params['execution_generation']),
      command: _text(params['command']),
      description: _text(params['description']),
      question: _text(params['question']),
      choices: _strings(params['choices']),
      multiSelect: params['multi_select'] == true,
    );
    notifyListeners();
  }

  void _showPrompt(HermesPromptKind kind, Map<Object?, Object?> payload) {
    pendingPrompt = HermesPendingPrompt(
      kind: kind,
      sessionId: _text(payload['session_id']) ?? _sessionId,
      promptId: _text(payload['prompt_id']),
      executionGeneration: _int(payload['execution_generation']) ??
          _executionGeneration,
      command: _text(payload['command']),
      description: _text(payload['description']),
      question: _text(payload['question']),
      choices: _strings(payload['choices']),
      multiSelect: payload['multi_select'] == true,
    );
    notifyListeners();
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
          : _text(payload['preview']) ?? _text(payload['args_text']) ?? _text(payload['context']) ?? _pretty(payload['args']),
      running: true,
    );
    messages.add(message);
  }

  void _progressTool(Map<Object?, Object?> payload) {
    final message = _toolById(_text(payload['tool_id']));
    if (message == null) return;
    message.progress = _int(payload['percent']);
    final detail = _text(payload['message']);
    if (detail != null && message.toolName?.startsWith('phone_') != true) message.detail = detail;
  }

  void _completeTool(Map<Object?, Object?> payload) {
    final message = _toolById(_text(payload['tool_id']));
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
    message.detail = _text(payload['summary']) ??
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

  HermesChatMessage _add(HermesChatRole role, String text) {
    final message = HermesChatMessage(id: _nextMessageId++, role: role, text: text);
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
      final details = failure.details;
      final base = failure.message ?? failure.code;
      return details == null ? '$base (${failure.code})' : '$base (${failure.code}) $details';
    }
    return failure.toString();
  }

  static Map<Object?, Object?> _map(Object? value) =>
      value is Map ? value.cast<Object?, Object?>() : const {};

  static String? _text(Object? value) =>
      value is String && value.trim().isNotEmpty ? value : null;

  static int? _int(Object? value) => value is num ? value.toInt() : null;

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

  @override
  void dispose() {
    _subscription?.cancel();
    super.dispose();
  }
}

extension on HermesRuntimeStatus {
  HermesRuntimeStatus copyWithConnection(String connection) =>
      HermesRuntimeStatus(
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
