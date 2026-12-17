import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _Call {
  _Call(this.method, this.params);
  final String method;
  final Map<String, Object?> params;
}

class _DesktopRuntime extends HermesRuntimeClient {
  final _stream = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_Call>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onRequest;

  @override
  Stream<Map<Object?, Object?>> get events => _stream.stream;

  @override
  Future<HermesRuntimeStatus> status() async =>
      const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected', canonical: true);

  @override
  Future<Map<Object?, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_Call(method, safe));
    if (method == 'desktop.request') {
      final rpc = safe['method'] as String? ?? '';
      final rpcParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
      final handler = onRequest;
      if (handler != null) return handler(rpc, rpcParams);
      return _defaultRequest(rpc, rpcParams);
    }
    return null;
  }

  void emit(Map<Object?, Object?> event) => _stream.add(event);

  Future<void> close() => _stream.close();
}

Future<Map<Object?, Object?>> _defaultRequest(String method, Map<String, Object?> params) async {
  switch (method) {
    case 'model.options':
      return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
    case 'commands.catalog':
      return {'pairs': <Object?>[], 'categories': <Object?>[]};
    case 'config.get':
      return {'value': params['key'] == 'approvals.mode' ? 'smart' : '0'};
    case 'session.list':
      return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    default:
      return <Object?, Object?>{};
  }
}

Map<String, Object?> _snapshot({
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  String epoch = 'epoch-1',
  String profile = 'default',
  int version = 1,
  bool busy = false,
  List<Object?> messages = const [],
  Map<String, Object?>? usage,
  Object? turnStartedAt,
  Object? turnStartedAtSeconds,
}) => {
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'revision': 7,
  'execution_generation': 3,
  'desktopState': {
    'epoch': epoch,
    'profile': profile,
    'session_id': sessionId,
    'stored_session_id': storedSessionId,
    'version': version,
    'state': {
      'messages': messages,
      'busy': busy,
      'model': 'old-model',
      'provider': 'old-provider',
      'revision': 7,
      'executionGeneration': 3,
      'title': '测试会话',
      'prompts': <Object?>[],
      'queue': <Object?>[],
      'usage': ?usage,
      'turnStartedAt': ?turnStartedAt,
      'turn_started_at': ?turnStartedAtSeconds,
    },
  },
};

void _emitDesktopPatch(
  _DesktopRuntime runtime, {
  required int baseVersion,
  required int version,
  Map<String, Object?> patch = const {},
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  String epoch = 'epoch-1',
  String profile = 'default',
}) {
  runtime.emit({
    'type': 'bridge',
    'event': 'desktop.changed',
    'data': {
      'epoch': epoch,
      'profile': profile,
      'session_id': sessionId,
      'stored_session_id': storedSessionId,
      'baseVersion': baseVersion,
      'version': version,
      'patch': patch,
    },
  });
}

Future<void> _settle() => Future<void>.delayed(const Duration(milliseconds: 5));

void main() {
  late _DesktopRuntime runtime;
  late HermesChatController controller;

  Future<void> setUpController() async {
    runtime = _DesktopRuntime();
    controller = HermesChatController(client: runtime);
    await controller.initialize();
    await Future<void>.delayed(const Duration(milliseconds: 5));
    runtime.calls.clear();
  }

  tearDown(() async {
    controller.dispose();
    await runtime.close();
  });

  test('reasoning parts stay separate from text and multiple reasoning parts join in order', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          messages: [
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': '  先分析问题\n细节一'},
                {'type': 'text', 'text': '答案'},
                {'type': 'reasoning', 'text': '再检查细节\n第二行  '},
                {'type': 'text', 'text': '继续'},
              ],
            },
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.messages, hasLength(1));
    final message = controller.messages.single;
    expect(message.role, HermesChatRole.assistant);
    expect(message.text, '答案继续');
    expect(message.reasoning, '先分析问题\n细节一\n\n再检查细节\n第二行');
  });

  test('reasoning-only assistant renders and hidden reasoning rows stay hidden', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          messages: [
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': '只有思考'},
              ],
            },
            {
              'id': 'h1',
              'role': 'assistant',
              'hidden': true,
              'parts': [
                {'type': 'reasoning', 'text': '隐藏思考'},
                {'type': 'text', 'text': '隐藏回答'},
              ],
            },
            {
              'id': 'h2',
              'role': 'assistant',
              'hidden': true,
              'parts': [
                {'type': 'reasoning', 'text': '另一条隐藏思考'},
              ],
            },
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.messages, hasLength(1));
    final message = controller.messages.single;
    expect(message.role, HermesChatRole.assistant);
    expect(message.text, isEmpty);
    expect(message.reasoning, '只有思考');
    expect(controller.messages.any((m) => m.text.contains('隐藏回答')), isFalse);
    expect(controller.messages.any((m) => m.reasoning.contains('隐藏思考')), isFalse);
    expect(controller.messages.any((m) => m.reasoning.contains('另一条隐藏思考')), isFalse);
  });

  test('explicit tokens_per_s and avg_tps update with snapshots', () async {
    await setUpController();
    final startedAtMs = DateTime.now().millisecondsSinceEpoch - 1000;
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          busy: true,
          usage: {'tokens_per_s': 42.5},
          turnStartedAt: startedAtMs,
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.turnRunning, isTrue);
    expect(controller.tokensPerSecond, 42.5);

    _emitDesktopPatch(runtime, baseVersion: 1, version: 2, patch: {
      'usage': {'avg_tps': 31.0},
    });
    await _settle();
    expect(controller.tokensPerSecond, 31.0);

    // Explicit rate fields at the Desktop state top level are also accepted.
    _emitDesktopPatch(runtime, baseVersion: 2, version: 3, patch: {
      'usage': <Object?, Object?>{},
      'tokens_per_s': 17.5,
    });
    await _settle();
    expect(controller.tokensPerSecond, 17.5);
  });

  test('cumulative output delta over turn duration yields token rate', () async {
    await setUpController();
    final startedAtMs = DateTime.now().millisecondsSinceEpoch - 2000;
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          busy: true,
          usage: {'output': 100},
          turnStartedAt: startedAtMs,
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    // Baseline is recorded at turn start, so no positive delta exists yet.
    expect(controller.tokensPerSecond, isNull);

    _emitDesktopPatch(runtime, baseVersion: 1, version: 2, patch: {
      'usage': {'output': 160},
    });
    await _settle();
    final rate = controller.tokensPerSecond;
    expect(rate, isNotNull);
    expect(rate!.isFinite, isTrue);
    expect(rate, closeTo(30, 5));
  });

  test('assistant message length estimates token rate when no token usage exists', () async {
    await setUpController();
    final startedAtMs = DateTime.now().millisecondsSinceEpoch - 2000;
    final text = '回' * 80;
    final reasoning = '想' * 40;
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          busy: true,
          turnStartedAt: startedAtMs,
          messages: [
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': reasoning},
                {'type': 'text', 'text': text},
              ],
            },
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    final rate = controller.tokensPerSecond;
    expect(rate, isNotNull);
    // (80 + 40) / 4 / ~2s = ~15 tok/s.
    expect(rate!, closeTo(15, 3));
  });

  test('tokensPerSecond is null without data and keeps last valid value after turn ends', () async {
    await setUpController();
    expect(controller.tokensPerSecond, isNull);

    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          busy: true,
          usage: {'tokens_per_s': 48.0},
          turnStartedAt: DateTime.now().millisecondsSinceEpoch - 1000,
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    expect(controller.tokensPerSecond, 48.0);

    _emitDesktopPatch(runtime, baseVersion: 1, version: 2, patch: {
      'busy': false,
      'usage': null,
    });
    await _settle();
    expect(controller.turnRunning, isFalse);
    expect(controller.tokensPerSecond, 48.0);

    // Starting the next turn resets the previous turn's retained value.
    _emitDesktopPatch(runtime, baseVersion: 2, version: 3, patch: {
      'busy': true,
    });
    await _settle();
    expect(controller.turnRunning, isTrue);
    expect(controller.tokensPerSecond, isNull);
  });

  test('assistant reasoning, tool calls and text render in timeline order', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          messages: [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': '画齿轮'},
              ],
            },
            {
              'id': 'a1',
              'role': 'assistant',
              'parts': [
                {'type': 'reasoning', 'text': '先写 SVG 再检查'},
                {
                  'type': 'tool-call',
                  'toolName': 'terminal',
                  'toolCallId': 'tc1',
                  'args': {'command': 'ls'},
                  'result': {'output': 'ok', 'exit_code': 0},
                  'completedAt': 10,
                },
                {'type': 'text', 'text': '完成了'},
              ],
            },
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    final rendered = controller.messages;
    expect(rendered.map((m) => m.role).toList(), [
      HermesChatRole.user,
      HermesChatRole.assistant,
      HermesChatRole.tool,
      HermesChatRole.assistant,
    ]);
    expect(rendered[1].reasoning, '先写 SVG 再检查');
    expect(rendered[1].text, isEmpty);
    expect(rendered[2].toolName, 'terminal');
    expect(rendered[3].text, '完成了');
    expect(rendered[3].reasoning, isEmpty);
  });

  test('assistant text before and after a tool call stays split around the tool', () async {
    await setUpController();
    runtime.onRequest = (method, params) async {
      if (method == 'session.resume') {
        return _snapshot(
          messages: [
            {
              'id': 'a2',
              'role': 'assistant',
              'parts': [
                {'type': 'text', 'text': '我先查一下。'},
                {'type': 'tool-call', 'toolName': 'terminal', 'toolCallId': 'tc2', 'result': {'output': 'ok'}},
                {'type': 'text', 'text': '查到了。'},
              ],
            },
          ],
        );
      }
      return _defaultRequest(method, params);
    };

    expect(await controller.resumeSession('stored-1'), isTrue);
    final rendered = controller.messages;
    expect(rendered.map((m) => m.role).toList(), [
      HermesChatRole.assistant,
      HermesChatRole.tool,
      HermesChatRole.assistant,
    ]);
    expect(rendered[0].text, '我先查一下。');
    expect(rendered[1].toolName, 'terminal');
    expect(rendered[2].text, '查到了。');
  });
}
