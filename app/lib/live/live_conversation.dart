import 'dart:async';
import 'dart:convert';

import 'live_history.dart';
import 'speech_text.dart';
import 'voice_stop_word.dart';

/// Live 字幕片段（对应桌面端 `LiveTranscriptFragment`）。
class LiveTranscriptFragment {
  const LiveTranscriptFragment({required this.speaker, required this.text, required this.startMs, required this.endMs});

  final String speaker;
  final String text;
  final int startMs;
  final int endMs;

  Map<String, dynamic> toJson() => <String, dynamic>{
    'speaker': speaker,
    'text': text,
    'start_ms': startMs,
    'end_ms': endMs,
  };
}

class _ToolCall {
  _ToolCall(this.id, this.name);

  final String id;
  final String name;
}

class _PendingSubmission {
  _PendingSubmission({
    required this.token,
    required this.delegationId,
    required this.submissionId,
    required this.submittedAt,
  });

  final int token;
  final String delegationId;
  final String submissionId;
  final DateTime submittedAt;
  final List<Map<String, dynamic>> buffered = <Map<String, dynamic>>[];
}

class _ActiveTurn {
  _ActiveTurn({
    required this.token,
    required this.delegationId,
    required this.submissionId,
    required this.submittedAt,
    this.admissionId,
    this.generation,
    this.busy = false,
    this.turnObserved = false,
  });

  final int token;
  final String delegationId;
  final String submissionId;
  final DateTime submittedAt;
  String? admissionId;
  int? generation;

  // Gateway Session Authority 的内部印记状态（对齐 execution-authority.ts）：
  // 一次受理固定一个 authority_epoch/execution_generation，迟到或倒退的帧被隔离。
  String? authorityEpoch;
  int? authorityGeneration;
  bool authorityTerminal = false;
  final Set<String> retiredAuthorityEpochs = <String>{};

  bool busy;
  bool turnObserved;

  // 一次委托内的多个 assistant 气泡（interim 与最终回复）按原 hook 用空行拼接。
  final List<String> responseParts = <String>[];
  bool currentPartSealed = false;
  int spokenLength = 0;

  // 工具调用（按 start 顺序；activeToolLabel 取最后一个仍在运行的工具）。
  final Map<String, _ToolCall> tools = <String, _ToolCall>{};
  String? lastToolLabel;
  int toolFallbackCounter = 0;

  // 网关 reply frame 的 turn_id/segment/offset 去重游标（UTF-16 code units）。
  String? wireTurnId;
  bool hasSegmentCursor = false;
  int cursorSegment = 0;
  int cursorEnd = 0;

  String get responseText => responseParts.join('\n\n');
}

/// 单个实例代表一通已经打开的 GPT-Live 通话，负责 Live DataChannel 事件与
/// Gateway session 事件之间的离线编排（不做真实连接与音频设备）。
class LiveConversation {
  LiveConversation({
    required this.sessionId,
    required this.nextSubmissionId,
    required this.send,
    required this.request,
    this.onTranscript,
    this.onClosed,
    this.onError,
    this.onDelegation,
    this.onSpeakingChange,
    this.onStopWord,
    this.onStatus,
  });

  /// 本次通话所委托的 Hermes Gateway session id。
  final String sessionId;

  /// 每次 prompt.submit 生成唯一 submission_id。
  final String Function() nextSubmissionId;

  /// 输出原 DataChannel JSON（`oai-events`）。
  final void Function(Map<String, dynamic>) send;

  /// Gateway RPC 请求（method, params）。
  final Future<Map<String, dynamic>> Function(String, Map<String, dynamic>) request;

  final void Function(LiveTranscriptFragment fragment)? onTranscript;
  final void Function(String reason, num? usageSeconds)? onClosed;
  final void Function(String message, bool fatal)? onError;
  final void Function(String delegationId, List<LiveTranscriptFragment> context)? onDelegation;
  final void Function(bool speaking)? onSpeakingChange;
  final void Function()? onStopWord;
  final void Function(String status)? onStatus;

  bool _started = false;
  bool _muted = false;
  bool _speaking = false;
  bool _closing = false;
  bool _closed = false;
  bool _disposed = false;

  String _status = 'listening';
  String? _liveSessionId;
  String? _activeDelegationId;
  String? _lastError;
  String? _closeReason;
  num? _usageSeconds;
  int _eventCounter = 0;
  int _turnTokenCounter = 0;
  int? _latestGeneration;

  final List<LiveTranscriptFragment> _transcript = <LiveTranscriptFragment>[];
  String _userUtterance = '';
  Timer? _utteranceTimer;
  Timer? _submitGraceTimer;
  Timer? _closeTimer;

  _PendingSubmission? _pending;
  _ActiveTurn? _turn;

  final Set<String> _seenLiveEventIds = <String>{};
  final Set<String> _seenDelegationIds = <String>{};

  /// 当前通话状态：`idle` / `listening` / `thinking` / `speaking`。
  String get status => _status;

  bool get muted => _muted;
  bool get closed => _closed;
  bool get closing => _closing;
  bool get disposed => _disposed;
  bool get started => _started;
  bool get busy => _turn?.busy ?? false;

  String? get liveSessionId => _liveSessionId;
  String? get activeDelegationId => _activeDelegationId;
  String? get activeAdmissionId => _turn?.admissionId;
  int? get executionGeneration => _turn?.generation ?? _latestGeneration;
  String? get lastError => _lastError;
  String? get closeReason => _closeReason;
  num? get usageSeconds => _usageSeconds;

  List<LiveTranscriptFragment> get transcript => List<LiveTranscriptFragment>.unmodifiable(_transcript);
  List<LiveTranscriptFragment> get captions => transcript;

  /// 当前尚未完成（未收到 message.complete / running=false）的 Hermes 回复全文。
  String get pendingResponseText => _turn?.responseText ?? '';

  bool get _isOpen => !_disposed && !_closed && !_closing;

  String _nextEventId(String prefix) => '${prefix}_${++_eventCounter}';

  static Map<String, dynamic> _mapOf(Object? value) {
    if (value is Map<String, dynamic>) {
      return value;
    }
    if (value is Map) {
      return value.map((key, val) => MapEntry(key.toString(), val));
    }
    return const <String, dynamic>{};
  }

  static String? _stringOf(Object? value) => value is String ? value : null;

  static String? _nonEmptyString(Object? value) {
    final text = _stringOf(value);
    return (text != null && text.isNotEmpty) ? text : null;
  }

  static int? _nonNegativeInt(Object? value) {
    if (value is int && value >= 0) {
      return value;
    }
    if (value is num && value.isFinite && value >= 0 && value == value.roundToDouble()) {
      return value.toInt();
    }
    return null;
  }

  static String _coerceGatewayText(Object? value) {
    if (value is String) {
      return value;
    }
    if (value == null) {
      return '';
    }
    if (value is List) {
      final buffer = StringBuffer();
      for (final item in value) {
        if (item is String) {
          buffer.write(item);
        } else if (item is Map) {
          final row = _mapOf(item);
          final text = row['text'] ?? row['output_text'];
          if (text is String) {
            buffer.write(text);
          }
        }
      }
      return buffer.toString();
    }
    if (value is Map) {
      final row = _mapOf(value);
      final text = row['text'] ?? row['output_text'];
      if (text is String) {
        return text;
      }
      try {
        return jsonEncode(value);
      } catch (_) {
        return '';
      }
    }
    return value.toString();
  }

  Map<String, dynamic> _gatewayPayload(Map<String, dynamic> event) {
    final raw = event['payload'];
    if (raw is Map) {
      return _mapOf(raw);
    }
    return event;
  }

  void _noteGeneration(int generation) {
    final current = _latestGeneration;
    if (current == null || generation >= current) {
      _latestGeneration = generation;
    }
  }

  // 上游 execution-authority.ts 把数值 epoch 归一化成字符串身份，印记只在
  // epoch 与 generation 同时存在时才成立（只有 generation 不算带印记）。
  static String? _authorityEpochOf(Object? value) {
    if (value is String && value.isNotEmpty) {
      return value;
    }
    if (value is int) {
      return value.toString();
    }
    if (value is num && value.isFinite && value == value.roundToDouble()) {
      return value.toInt().toString();
    }
    return null;
  }

  static ({String epoch, int generation})? _authorityStampOf(Map<String, dynamic> event) {
    final epoch = _authorityEpochOf(event['authority_epoch']);
    if (epoch == null) {
      return null;
    }
    final generation = _nonNegativeInt(event['execution_generation']);
    return generation == null ? null : (epoch: epoch, generation: generation);
  }

  /// 按上游 SessionEvents 的权威印记隔离事件：印记由带印记的生命周期帧建立，
  /// 只有 session.info / message.start 能建立新 epoch，迟到的完成帧不能。
  bool _acceptAuthorityEvent(
    _ActiveTurn turn,
    String type,
    Map<String, dynamic> event,
    Map<String, dynamic> payload,
    int? topGeneration,
    int? payloadGeneration,
  ) {
    const lifecycleTypes = <String>{'session.info', 'message.start', 'message.complete', 'message.error'};
    final stamp = _authorityStampOf(event) ?? (type == 'session.info' ? _authorityStampOf(payload) : null);
    final currentEpoch = turn.authorityEpoch;
    final currentGeneration = turn.authorityGeneration;

    // 上游 execution-authority.ts:87-88：非 lifecycle 帧无印记时直接放行；
    // 带印记时须跟随当前 execution，且它尚未终结。
    if (!lifecycleTypes.contains(type)) {
      if (stamp == null || currentEpoch == null || currentGeneration == null) {
        return true;
      }
      if (turn.retiredAuthorityEpochs.contains(stamp.epoch)) {
        return false;
      }
      return stamp.epoch == currentEpoch && stamp.generation == currentGeneration && !turn.authorityTerminal;
    }

    if (stamp == null) {
      // 对齐 acceptUnstampedLifecycle：纯 admission 帧不是生命周期；
      // generation 倒退的 idle 快照不能结束当前轮。
      if (event.containsKey('authority_epoch') && event['admission_id'] is String) {
        return false;
      }
      if (currentEpoch == null || currentGeneration == null) {
        // 印记尚未建立时保留旧 generation 隔离，避免无 epoch 的过期完成帧穿透。
        final baseline = currentGeneration ?? turn.generation;
        final seen = topGeneration ?? payloadGeneration;
        return baseline == null || seen == null || seen >= baseline;
      }
      return type == 'session.info' &&
          payload['running'] != true &&
          payloadGeneration != null &&
          payloadGeneration >= currentGeneration;
    }

    // 带印记的生命周期帧：对齐 fencedByPrevious，无 previous 时直接建立印记。
    if (currentEpoch != null && currentGeneration != null) {
      if (turn.retiredAuthorityEpochs.contains(stamp.epoch)) {
        return false;
      }
      if (stamp.epoch == currentEpoch) {
        if (stamp.generation < currentGeneration) {
          return false;
        }
        if (stamp.generation == currentGeneration &&
            turn.authorityTerminal &&
            (type == 'message.start' || payload['running'] == true)) {
          return false;
        }
      } else if (type != 'session.info' && type != 'message.start') {
        return false; // 迟到的完成帧不能建立新 epoch。
      }
      if (currentEpoch != stamp.epoch) {
        turn.retiredAuthorityEpochs.add(currentEpoch);
      }
    }

    // 建立/更新印记；epoch 或 generation 改变时按上游重置 terminal。
    final sameOwner = currentEpoch == stamp.epoch && currentGeneration == stamp.generation;
    final carriedTerminal = turn.authorityTerminal;
    turn.authorityEpoch = stamp.epoch;
    turn.authorityGeneration = stamp.generation;
    final frameTerminal = type == 'message.complete' || type == 'message.error' || payload['running'] == false;
    turn.authorityTerminal = frameTerminal || (sameOwner && carriedTerminal);
    return true;
  }

  /// 最近一段对话字幕（按时间窗口与条数裁剪），对应原 `contextWindow()`。
  List<LiveTranscriptFragment> contextWindow() {
    if (_transcript.isEmpty) {
      return <LiveTranscriptFragment>[];
    }
    final last = _transcript.last;
    final floor = last.endMs - liveContextWindowMs;
    final filtered = _transcript.where((fragment) => fragment.endMs >= floor).toList(growable: false);
    if (filtered.length > liveContextMaxFragments) {
      return filtered.sublist(filtered.length - liveContextMaxFragments);
    }
    return filtered;
  }

  Map<String, String> _delegationPrompt(List<LiveTranscriptFragment> context) {
    final turns = <({String speaker, String text})>[];
    for (final fragment in context) {
      if (turns.isNotEmpty && turns.last.speaker == fragment.speaker) {
        final last = turns.removeLast();
        turns.add((speaker: last.speaker, text: '${last.text}${fragment.text}'));
      } else {
        turns.add((speaker: fragment.speaker, text: fragment.text));
      }
    }
    String? lastUser;
    for (final turn in turns.reversed) {
      if (turn.speaker == 'user') {
        lastUser = turn.text;
        break;
      }
    }
    final prompt = (lastUser ?? '').replaceAll(RegExp(r'\s+'), ' ').trim();
    final transcript = turns
        .map((turn) {
          final speaker = turn.speaker == 'user' ? 'User' : 'Voice assistant';
          return '$speaker: ${turn.text.replaceAll(RegExp(r'\s+'), ' ').trim()}';
        })
        .where((line) => !line.endsWith(': '))
        .join('\n');
    final fallback = transcript.length <= 400 ? transcript : transcript.substring(transcript.length - 400);
    return <String, String>{'context': transcript, 'prompt': prompt.isNotEmpty ? prompt : fallback};
  }

  void _refreshStatus() {
    final next = !_isOpen
        ? 'idle'
        : _speaking
        ? 'speaking'
        : (_activeDelegationId != null ? 'thinking' : 'listening');
    if (next != _status) {
      _status = next;
      onStatus?.call(next);
    }
  }

  void _sendData(Map<String, dynamic> event) {
    if (!_isOpen) {
      return;
    }
    send(event);
  }

  void _think(String? delegationId, String content) {
    var text = content.replaceAll(RegExp(r'\s+'), ' ').trim();
    if (text.length > liveAppendCharLimit) {
      text = text.substring(0, liveAppendCharLimit);
    }
    if (text.isEmpty) {
      return;
    }
    _sendData(<String, dynamic>{
      'content': text,
      'delegation_id': delegationId,
      'event_id': _nextEventId('think'),
      'type': 'session.thinking.append',
    });
  }

  void _speak(String? delegationId, String content) {
    for (final chunk in chunkForCommentary(content)) {
      _sendData(<String, dynamic>{
        'content': chunk,
        'delegation_id': delegationId,
        'event_id': _nextEventId('say'),
        'type': 'session.commentary.append',
      });
    }
  }

  void _instruct(String content) {
    var text = content.trim();
    if (text.length > liveAppendCharLimit) {
      text = text.substring(0, liveAppendCharLimit);
    }
    if (text.isEmpty) {
      return;
    }
    _sendData(<String, dynamic>{
      'content': text,
      'delegation_id': null,
      'event_id': _nextEventId('instr'),
      'type': 'session.instructions.append',
    });
  }

  /// 静音/取消静音麦克风，并向 Live 发送官方控制事件。
  void setMuted(bool muted) {
    if (!_isOpen || _muted == muted) {
      return;
    }
    _muted = muted;
    _sendData(<String, dynamic>{
      'event_id': _nextEventId(muted ? 'mute' : 'unmute'),
      'type': muted ? 'session.input_audio.mute' : 'session.input_audio.unmute',
    });
  }

  /// 提示 Live 模型用户已说完，立即回应；沿用原 hook 的 instructions.append。
  void stopTurn() {
    if (!_isOpen) {
      return;
    }
    _instruct('The user has finished speaking. Respond now to what they said.');
  }

  /// 由音频/传输层上报远端是否正在出声，用于状态映射。
  void setSpeaking(bool speaking) {
    if (!_isOpen || _speaking == speaking) {
      return;
    }
    _speaking = speaking;
    onSpeakingChange?.call(speaking);
    _refreshStatus();
  }

  /// 优雅挂断：发送 session.close，等待 session.closed（或 15s 超时）后 finalize。
  void close() {
    if (_closing || _closed || _disposed) {
      return;
    }
    _closing = true;
    _cancelUtteranceTimer();
    _cancelSubmitGraceTimer();
    _clearTurn();
    _userUtterance = '';
    if (_speaking) {
      _speaking = false;
      onSpeakingChange?.call(false);
    }
    _muted = false;
    _refreshStatus();
    send(<String, dynamic>{'type': 'session.close'});
    _closeTimer = Timer(const Duration(milliseconds: liveCloseTimeoutMs), () {
      if (!_closed && !_disposed) {
        _finalize('close_requested', null);
      }
    });
  }

  /// 释放本地资源；不发起协议挂断（需要通知对端时先调用 [close]）。
  void dispose() {
    if (_disposed) {
      return;
    }
    _disposed = true;
    _closeTimer?.cancel();
    _closeTimer = null;
    _cancelSubmitGraceTimer();
    _cancelUtteranceTimer();
    if (_pending != null) {
      _pending!.buffered.clear();
      _pending = null;
    }
    _turn = null;
    _activeDelegationId = null;
    _userUtterance = '';
    _speaking = false;
    _muted = false;
    _status = 'idle';
  }

  void _cancelUtteranceTimer() {
    _utteranceTimer?.cancel();
    _utteranceTimer = null;
  }

  void _cancelSubmitGraceTimer() {
    _submitGraceTimer?.cancel();
    _submitGraceTimer = null;
  }

  void _clearTurn() {
    if (_pending != null) {
      _pending!.buffered.clear();
      _pending = null;
    }
    _turn = null;
    _activeDelegationId = null;
    _cancelSubmitGraceTimer();
  }

  bool _isCurrentTurn(_ActiveTurn turn) => _isOpen && identical(_turn, turn);

  // ── Live DataChannel 事件 ─────────────────────────────────────────────────

  /// 处理一条 oai-events DataChannel 事件；遇到委托时会等待 prompt.submit 回执。
  Future<void> onLiveEvent(Map<String, dynamic> event) async {
    if (_disposed) {
      return;
    }
    final type = _stringOf(event['type']);
    if (type == null || type.isEmpty) {
      return;
    }
    if (_closed || _closing) {
      if (type == 'session.closed' && !_closed) {
        _finishFromClosedEvent(event);
      }
      return;
    }

    final eventId = _nonEmptyString(event['event_id']);
    if (eventId != null) {
      final dedupeKey = '$type:$eventId';
      if (!_seenLiveEventIds.add(dedupeKey)) {
        return;
      }
      if (_seenLiveEventIds.length > 4000) {
        _seenLiveEventIds.clear();
        _seenLiveEventIds.add(dedupeKey);
      }
    }

    switch (type) {
      case 'session.started':
        _started = true;
        final session = _mapOf(event['session']);
        final id = _nonEmptyString(session['id']);
        if (id != null) {
          _liveSessionId = id;
        }
        return;
      case 'session.input_transcript.delta':
      case 'session.output_transcript.delta':
        _onTranscriptDelta(type, event);
        return;
      case 'session.delegation.created':
        final delegation = _mapOf(event['delegation']);
        final id = _nonEmptyString(delegation['id']);
        if (id == null || !_seenDelegationIds.add(id)) {
          return;
        }
        if (_seenDelegationIds.length > 2000) {
          _seenDelegationIds.clear();
          _seenDelegationIds.add(id);
        }
        await _onDelegationCreated(id);
        return;
      case 'error':
        final error = _mapOf(event['error']);
        final code = _stringOf(error['code']) ?? '';
        if (code == 'context_injection_incomplete') {
          return;
        }
        final messageRaw = _stringOf(error['message']);
        final message = (messageRaw != null && messageRaw.isNotEmpty) ? messageRaw : 'GPT-Live error';
        _lastError = message;
        onError?.call(message, false);
        return;
      case 'session.closed':
        _finishFromClosedEvent(event);
        return;
      default:
        return;
    }
  }

  void _onTranscriptDelta(String type, Map<String, dynamic> event) {
    final speaker = type == 'session.input_transcript.delta' ? 'user' : 'assistant';
    final fragment = LiveTranscriptFragment(
      speaker: speaker,
      text: _stringOf(event['delta']) ?? '',
      startMs: _nonNegativeInt(event['start_ms']) ?? 0,
      endMs: _nonNegativeInt(event['end_ms']) ?? 0,
    );
    _transcript.add(fragment);
    if (_transcript.length > liveTranscriptLimit) {
      _transcript.removeRange(0, _transcript.length - liveTranscriptRetained);
    }
    onTranscript?.call(fragment);

    if (speaker == 'user') {
      _userUtterance += fragment.text;
      _cancelUtteranceTimer();
      _utteranceTimer = Timer(const Duration(milliseconds: liveUtteranceSettleMs), () {
        _utteranceTimer = null;
        if (!_isOpen) {
          return;
        }
        final utterance = _userUtterance;
        _userUtterance = '';
        if (isVoiceStopCommand(utterance)) {
          _endByStopWord();
        }
      });
    }
  }

  Future<void> _onDelegationCreated(String delegationId) async {
    final context = contextWindow();
    _activeDelegationId = delegationId;
    onDelegation?.call(delegationId, context);
    final promptInfo = _delegationPrompt(context);
    final voiceContext = promptInfo['context'] ?? '';
    final prompt = promptInfo['prompt'] ?? '';

    if (prompt.isNotEmpty && isVoiceStopCommand(prompt)) {
      _endByStopWord();
      return;
    }

    // 新委托覆盖仍在进行的上一轮 Hermes 请求：先用新版 interrupt 停止旧 generation。
    if (_turn != null || _pending != null) {
      _supersedeActiveTurn();
      _activeDelegationId = delegationId;
    }
    _refreshStatus();

    final token = ++_turnTokenCounter;
    final pending = _PendingSubmission(
      token: token,
      delegationId: delegationId,
      submissionId: nextSubmissionId(),
      submittedAt: DateTime.now(),
    );
    _pending = pending;
    _startSubmitGraceTimer(token);

    final params = <String, dynamic>{
      'session_id': sessionId,
      'text': prompt,
      'submission_id': pending.submissionId,
      'surface': 'voice-live',
      'voice_context': voiceContext,
    };

    Map<String, dynamic> receipt;
    try {
      receipt = await request('prompt.submit', params);
    } catch (error) {
      if (!_isCurrentPending(pending)) {
        return;
      }
      _failSubmission(pending.delegationId, error);
      return;
    }

    if (!_isCurrentPending(pending)) {
      return;
    }
    _onSubmitReceipt(pending, receipt);
  }

  bool _isCurrentPending(_PendingSubmission pending) =>
      _isOpen && identical(_pending, pending) && _turnTokenCounter == pending.token;

  void _onSubmitReceipt(_PendingSubmission pending, Map<String, dynamic> receipt) {
    if (receipt['voice_stopped'] == true) {
      _pending = null;
      _cancelSubmitGraceTimer();
      _endByStopWord();
      return;
    }
    if (receipt.containsKey('error') && receipt['error'] != null) {
      _failSubmission(pending.delegationId, receipt['error'].toString());
      return;
    }
    final topReceiptSession = _nonEmptyString(receipt['session_id']);
    final refReceiptSession = _nonEmptyString(_mapOf(receipt['ref'])['session_id']);
    if ((topReceiptSession != null && topReceiptSession != sessionId) ||
        (refReceiptSession != null && refReceiptSession != sessionId)) {
      _failSubmission(pending.delegationId, 'prompt.submit receipt destination mismatch');
      return;
    }

    final admissionId = _nonEmptyString(receipt['admission_id']);
    final generation = _nonNegativeInt(receipt['execution_generation']);
    if (generation != null) {
      _noteGeneration(generation);
    }

    final turn = _ActiveTurn(
      token: pending.token,
      delegationId: pending.delegationId,
      submissionId: pending.submissionId,
      submittedAt: pending.submittedAt,
      admissionId: admissionId,
      generation: generation,
      busy: receipt['status'] == 'started',
      turnObserved: receipt['status'] == 'started',
    );

    _pending = null;
    _turn = turn;
    _refreshStatus();

    final buffered = List<Map<String, dynamic>>.of(pending.buffered);
    pending.buffered.clear();
    for (final event in buffered) {
      if (!_isCurrentTurn(turn)) {
        break;
      }
      _handleGatewayEvent(event);
    }
    if (_isCurrentTurn(turn)) {
      _driveTurn(turn);
    }
  }

  void _failSubmission(String delegationId, Object error) {
    _lastError = error.toString();
    onError?.call(_lastError!, false);
    _speak(delegationId, 'Sorry, I could not reach Hermes for that request.');
    _clearTurn();
    _refreshStatus();
  }

  void _endByStopWord() {
    if (_disposed || _closed) {
      return;
    }
    _cancelUtteranceTimer();
    close();
    onStopWord?.call();
  }

  void _startSubmitGraceTimer(int token) {
    _cancelSubmitGraceTimer();
    _submitGraceTimer = Timer(const Duration(milliseconds: liveSubmitSettleGraceMs), () {
      _submitGraceTimer = null;
      if (!_isOpen || _turnTokenCounter != token) {
        return;
      }
      final turn = _turn;
      if (turn != null) {
        if (!turn.busy) {
          _settleTurnWithoutComplete(turn);
        }
        return;
      }
      final pending = _pending;
      if (pending != null && pending.token == token) {
        _failSubmission(pending.delegationId, 'request timed out: prompt.submit');
      }
    });
  }

  void _finishFromClosedEvent(Map<String, dynamic> event) {
    final reasonRaw = _stringOf(event['reason']);
    final reason = reasonRaw ?? 'closed';
    final usageMap = _mapOf(event['usage']);
    final seconds = usageMap['seconds'];
    final usage = seconds is num ? seconds : null;
    _finalize(reason, usage);
  }

  void _finalize(String reason, num? usageSeconds) {
    if (_closed || _disposed) {
      return;
    }
    _closed = true;
    _closing = false;
    _closeReason = reason;
    _usageSeconds = usageSeconds;
    _closeTimer?.cancel();
    _closeTimer = null;
    _cancelUtteranceTimer();
    _cancelSubmitGraceTimer();
    _userUtterance = '';
    if (_pending != null) {
      _pending!.buffered.clear();
      _pending = null;
    }
    _turn = null;
    _activeDelegationId = null;
    if (_speaking) {
      _speaking = false;
      onSpeakingChange?.call(false);
    }
    _muted = false;
    _refreshStatus();
    onClosed?.call(reason, usageSeconds);
  }

  // ── Gateway event.params ──────────────────────────────────────────────────

  /// 处理官方 Gateway `event.params`（含 session_id、admission_id、
  /// execution_generation、authority_epoch、payload 等）。
  void onGatewayEvent(Map<String, dynamic> event) {
    if (!_isOpen) {
      return;
    }
    final eventSession = _nonEmptyString(event['session_id']);
    if (eventSession != null && eventSession != sessionId) {
      return;
    }
    final pending = _pending;
    if (pending != null) {
      // 回执先于提交结果到达：先缓存，拿到 admission_id 后再按隔离规则回放。
      pending.buffered.add(Map<String, dynamic>.from(event));
      return;
    }
    final turn = _turn;
    if (turn == null) {
      // 空闲时也记录 session.info 的 generation，供后续控制请求携带。
      if (_stringOf(event['type']) == 'session.info') {
        _noteGenerationOrNull(_nonNegativeInt(event['execution_generation']));
        _noteGenerationOrNull(_nonNegativeInt(_gatewayPayload(event)['execution_generation']));
      }
      return;
    }
    _handleGatewayEvent(event);
  }

  void _noteGenerationOrNull(int? generation) {
    if (generation != null) {
      _noteGeneration(generation);
    }
  }

  void _handleGatewayEvent(Map<String, dynamic> event) {
    final turn = _turn;
    if (turn == null || !_isCurrentTurn(turn)) {
      return;
    }
    final eventSession = _nonEmptyString(event['session_id']);
    if (eventSession != null && eventSession != sessionId) {
      return;
    }
    final type = _stringOf(event['type']);
    if (type == null || type.isEmpty) {
      return;
    }
    final payload = _gatewayPayload(event);

    final eventAdmission = _nonEmptyString(event['admission_id']);
    if (turn.admissionId != null && eventAdmission != null && eventAdmission != turn.admissionId) {
      return;
    }
    if (turn.admissionId == null && eventAdmission != null) {
      turn.admissionId = eventAdmission;
    }

    final topGeneration = _nonNegativeInt(event['execution_generation']);
    final payloadGeneration = _nonNegativeInt(payload['execution_generation']);
    if (!_acceptAuthorityEvent(turn, type, event, payload, topGeneration, payloadGeneration)) {
      return;
    }
    if (payloadGeneration != null) {
      _noteGeneration(payloadGeneration);
    }
    if (topGeneration != null) {
      _noteGeneration(topGeneration);
      turn.generation = topGeneration;
    }

    switch (type) {
      case 'session.info':
        _onSessionInfo(turn, event, payload, payloadGeneration, topGeneration);
        return;
      case 'message.start':
        _onMessageStart(turn, payload);
        return;
      case 'message.delta':
        _onMessageDelta(turn, payload);
        return;
      case 'message.interim':
        _onMessageInterim(turn, payload);
        return;
      case 'tool.start':
        _onToolStart(turn, payload);
        return;
      case 'tool.complete':
        _onToolComplete(turn, payload);
        return;
      case 'message.complete':
        _onMessageComplete(turn, payload);
        return;
      case 'error':
      case 'message.error':
        final rawMessage = payload['message'] ?? payload['error'];
        final message = _coerceGatewayText(rawMessage);
        final text = message.isNotEmpty ? message : 'Gateway error';
        _lastError = text;
        turn.tools.clear();
        onError?.call(text, false);
        return;
      default:
        return;
    }
  }

  void _onSessionInfo(
    _ActiveTurn turn,
    Map<String, dynamic> event,
    Map<String, dynamic> payload,
    int? payloadGeneration,
    int? topGeneration,
  ) {
    final running = payload['running'];
    if (running is! bool) {
      return;
    }
    if (running) {
      turn.busy = true;
      turn.turnObserved = true;
      if (turn.generation == null && payloadGeneration != null) {
        turn.generation = payloadGeneration;
      }
      _driveTurn(turn);
      return;
    }
    final authoritative =
        (event['authority_epoch'] != null || payload['authority_epoch'] != null) && topGeneration != null;
    if (turn.turnObserved || authoritative) {
      _settleTurnWithoutComplete(turn);
    }
  }

  void _onMessageStart(_ActiveTurn turn, Map<String, dynamic> payload) {
    turn.busy = true;
    turn.turnObserved = true;
    _driveTurn(turn);
  }

  void _onMessageDelta(_ActiveTurn turn, Map<String, dynamic> payload) {
    final rawText = payload['text'];
    if (rawText == null) {
      // 官方 segment boundary：下一条正文开启新气泡。
      if (turn.responseParts.isNotEmpty) {
        turn.currentPartSealed = true;
      }
      return;
    }
    final text = rawText is String ? rawText : _coerceGatewayText(rawText);
    if (text.isEmpty) {
      return;
    }
    final admitted = _admitDelta(
      turn,
      text,
      _nonEmptyString(payload['turn_id']),
      _nonNegativeInt(payload['segment']),
      _nonNegativeInt(payload['offset']),
    );
    if (admitted == null || admitted.isEmpty) {
      return;
    }
    turn.busy = true;
    turn.turnObserved = true;
    _appendResponseText(turn, admitted);
    _driveTurn(turn);
  }

  String? _admitDelta(_ActiveTurn turn, String text, String? turnId, int? segment, int? offset) {
    if (turnId == null || segment == null) {
      return text;
    }
    final startOffset = offset ?? 0;
    final end = startOffset + text.length;
    if (!turn.hasSegmentCursor) {
      turn.wireTurnId = turnId;
      turn.hasSegmentCursor = true;
      turn.cursorSegment = segment;
      turn.cursorEnd = end;
      return text;
    }
    if (turn.wireTurnId != turnId) {
      // 新 turn_id：重置回复累积与去重游标。
      turn.responseParts.clear();
      turn.currentPartSealed = false;
      turn.spokenLength = 0;
      turn.wireTurnId = turnId;
      turn.cursorSegment = segment;
      turn.cursorEnd = end;
      return text;
    }
    if (segment > turn.cursorSegment) {
      if (turn.responseParts.isNotEmpty) {
        turn.currentPartSealed = true;
      }
      turn.cursorSegment = segment;
      turn.cursorEnd = end;
      return text;
    }
    if (segment < turn.cursorSegment || end <= turn.cursorEnd) {
      return null;
    }
    final sliceStart = turn.cursorEnd - startOffset;
    turn.cursorEnd = end;
    final from = sliceStart < 0 ? 0 : sliceStart;
    if (from >= text.length) {
      return null;
    }
    return text.substring(from);
  }

  bool _admitSeal(_ActiveTurn turn, String? turnId, int? segment) {
    if (turnId == null || segment == null) {
      return true;
    }
    if (turn.hasSegmentCursor && turn.wireTurnId == turnId && segment < turn.cursorSegment) {
      return false;
    }
    turn.wireTurnId = turnId;
    turn.hasSegmentCursor = true;
    turn.cursorSegment = segment + 1;
    turn.cursorEnd = 0;
    if (turn.responseParts.isNotEmpty) {
      turn.currentPartSealed = true;
    }
    return true;
  }

  void _appendResponseText(_ActiveTurn turn, String text, {bool newPart = false}) {
    if (text.isEmpty) {
      return;
    }
    if (turn.responseParts.isEmpty || newPart || turn.currentPartSealed) {
      turn.responseParts.add(text);
      turn.currentPartSealed = false;
    } else {
      final last = turn.responseParts.length - 1;
      turn.responseParts[last] = '${turn.responseParts[last]}$text';
    }
  }

  void _onMessageInterim(_ActiveTurn turn, Map<String, dynamic> payload) {
    final fresh = _admitSeal(turn, _nonEmptyString(payload['turn_id']), _nonNegativeInt(payload['segment']));
    if (!fresh) {
      return;
    }
    final text = _coerceGatewayText(payload['text']);
    final alreadyStreamed = payload['already_streamed'] == true;
    if (!alreadyStreamed && text.trim().isNotEmpty) {
      final last = turn.responseParts.isNotEmpty ? turn.responseParts.last : null;
      if (last == null || last.trim() != text.trim()) {
        _appendResponseText(turn, text, newPart: turn.responseParts.isNotEmpty);
      }
    }
    if (turn.responseParts.isNotEmpty) {
      turn.currentPartSealed = true;
    }
    turn.busy = true;
    turn.turnObserved = true;
    _driveTurn(turn);
  }

  void _onToolStart(_ActiveTurn turn, Map<String, dynamic> payload) {
    // 新版工具事件用 `name` / `tool_id`；Gateway bus / chat view 兼容字段为
    // `tool_name` / `tool_call_id`（见 gateway_chat_view.py::_tool_start）。
    final nameRaw = _nonEmptyString(payload['tool_name']) ?? _nonEmptyString(payload['name']);
    final name = nameRaw ?? 'tool';
    var toolId = _nonEmptyString(payload['tool_call_id']) ?? _nonEmptyString(payload['tool_id']);
    toolId ??= 'tool_${++turn.toolFallbackCounter}';
    final existing = turn.tools[toolId];
    if (existing != null && existing.name == name) {
      return; // 重放/重复的 tool.start 幂等
    }
    turn.tools[toolId] = _ToolCall(toolId, name);
    turn.busy = true;
    turn.turnObserved = true;
    _driveTurn(turn);
  }

  void _onToolComplete(_ActiveTurn turn, Map<String, dynamic> payload) {
    final toolId = _nonEmptyString(payload['tool_call_id']) ?? _nonEmptyString(payload['tool_id']);
    final name = _nonEmptyString(payload['tool_name']) ?? _nonEmptyString(payload['name']);
    if (toolId != null && turn.tools.containsKey(toolId)) {
      turn.tools.remove(toolId);
    } else if (name != null) {
      String? match;
      for (final entry in turn.tools.entries) {
        if (entry.value.name == name) {
          match = entry.key;
        }
      }
      if (match != null) {
        turn.tools.remove(match);
      }
    }
    if (turn.busy || turn.turnObserved) {
      _driveTurn(turn);
    }
  }

  String? _activeToolLabel(_ActiveTurn turn) {
    if (turn.tools.isEmpty) {
      return null;
    }
    return turn.tools.values.last.name;
  }

  void _onMessageComplete(_ActiveTurn turn, Map<String, dynamic> payload) {
    final rawFinal = payload['text'] ?? payload['rendered'];
    final finalText = _coerceGatewayText(rawFinal);
    _applyCompleteText(turn, finalText);
    turn.busy = false;
    turn.turnObserved = true;
    turn.tools.clear();
    _flushTurnResponse(turn);
    if (turn.responseText.trim().isEmpty) {
      _think(turn.delegationId, 'Hermes finished that request without a spoken result.');
    }
    _finishActiveTurn(turn);
  }

  void _applyCompleteText(_ActiveTurn turn, String finalText) {
    if (finalText.trim().isEmpty) {
      return;
    }
    if (turn.responseParts.isEmpty) {
      turn.responseParts.add(finalText);
      turn.currentPartSealed = false;
      return;
    }
    final joined = turn.responseText.trim();
    final finalTrim = finalText.trim();
    final last = turn.responseParts.last;
    if (turn.currentPartSealed) {
      if (finalTrim == last.trim() || finalTrim == joined) {
        return;
      }
      turn.responseParts.add(finalText);
      turn.currentPartSealed = false;
      return;
    }
    if (finalTrim == last.trim() || finalTrim == joined) {
      return;
    }
    turn.responseParts[turn.responseParts.length - 1] = finalText;
  }

  void _driveTurn([_ActiveTurn? target]) {
    final turn = target ?? _turn;
    if (turn == null || !_isCurrentTurn(turn)) {
      return;
    }
    final tool = _activeToolLabel(turn);
    if (tool != null && tool != turn.lastToolLabel) {
      turn.lastToolLabel = tool;
      _think(turn.delegationId, 'Hermes is working: $tool. Not done yet.');
    }
    _streamResponse(turn);
  }

  void _streamResponse(_ActiveTurn turn) {
    final raw = turn.responseText;
    if (raw.isEmpty) {
      return;
    }
    final spoken = sanitizeTextForSpeech(raw);
    if (spoken.length <= turn.spokenLength) {
      return;
    }
    final searchStart = spoken.length - 2;
    final boundary = searchStart < 0 ? -1 : spoken.lastIndexOf('. ', searchStart);
    final cut = boundary > turn.spokenLength ? boundary + 1 : turn.spokenLength;
    if (cut > turn.spokenLength && cut <= spoken.length) {
      _speak(turn.delegationId, spoken.substring(turn.spokenLength, cut));
      turn.spokenLength = cut;
    }
  }

  void _flushTurnResponse(_ActiveTurn turn) {
    final spoken = sanitizeTextForSpeech(turn.responseText);
    if (spoken.length > turn.spokenLength) {
      _speak(turn.delegationId, spoken.substring(turn.spokenLength));
      turn.spokenLength = spoken.length;
    }
  }

  void _settleTurnWithoutComplete(_ActiveTurn turn) {
    if (!_isCurrentTurn(turn)) {
      return;
    }
    turn.busy = false;
    turn.tools.clear();
    _flushTurnResponse(turn);
    if (turn.responseText.trim().isEmpty) {
      _think(turn.delegationId, 'Hermes finished that request without a spoken result.');
    }
    _finishActiveTurn(turn);
  }

  void _finishActiveTurn(_ActiveTurn turn) {
    if (!_isCurrentTurn(turn)) {
      return;
    }
    _turn = null;
    _activeDelegationId = null;
    _cancelSubmitGraceTimer();
    _refreshStatus();
  }

  void _supersedeActiveTurn() {
    // 与原版 onInterrupt 的 busy 条件一致：只有仍在运行的 live 轮次才需要中断。
    // 仅有 pending 提交（尚无 admission）或已结束的 generation 都不是 live 轮次。
    // generation 只取当前轮自己的：未分配时不回退到 _latestGeneration，
    // 否则 busy 但无 generation 的轮次会把 interrupt 打到旧任务上。
    final turn = _turn;
    if (turn != null && turn.busy && _isCurrentTurn(turn)) {
      final generation = turn.generation;
      if (generation != null) {
        unawaited(
          _sendControl('session.interrupt', <String, dynamic>{
            'session_id': sessionId,
            'execution_generation': generation,
          }),
        );
      }
    }
    if (_pending != null) {
      _pending!.buffered.clear();
      _pending = null;
    }
    _turn = null;
    _activeDelegationId = null;
    _cancelSubmitGraceTimer();
  }

  Future<void> _sendControl(String method, Map<String, dynamic> params) async {
    if (!_isOpen) {
      return;
    }
    try {
      await request(method, params);
    } catch (error) {
      _lastError = error.toString();
    }
  }

  int? _controlGeneration([int? generation]) => generation ?? _turn?.generation ?? _latestGeneration;

  Map<String, dynamic> _controlParams(Map<String, dynamic> params, int? generation) {
    final out = <String, dynamic>{'session_id': sessionId, ...params};
    final effective = _controlGeneration(generation);
    if (effective != null) {
      out['execution_generation'] = effective;
    }
    return out;
  }

  /// 新版 Gateway：把用户纠正重定向到当前执行（带 execution_generation）。
  Future<Map<String, dynamic>> redirect(String text, {int? generation}) {
    if (!_isOpen) {
      return Future<Map<String, dynamic>>.value(<String, dynamic>{});
    }
    return request('session.redirect', _controlParams(<String, dynamic>{'text': text.trim()}, generation));
  }

  /// 新版 Gateway：向当前执行注入隐藏提示（带 execution_generation）。
  Future<Map<String, dynamic>> steer(String text, {int? generation}) {
    if (!_isOpen) {
      return Future<Map<String, dynamic>>.value(<String, dynamic>{});
    }
    return request('session.steer', _controlParams(<String, dynamic>{'text': text.trim()}, generation));
  }

  /// 新版 Gateway：中断当前执行（带 execution_generation）。
  Future<Map<String, dynamic>> interrupt({int? generation}) {
    if (!_isOpen) {
      return Future<Map<String, dynamic>>.value(<String, dynamic>{});
    }
    return request('session.interrupt', _controlParams(<String, dynamic>{}, generation));
  }
}
