import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_connection_config.dart';
import 'package:hermes_go/runtime/hermes_control_models.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_FakeCall>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onGateway;

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async =>
      const HermesRuntimeStatus(phase: HermesRuntimePhase.running, connection: 'connected');

  @override
  Future<Map<Object?, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_FakeCall(method, safe));
    if (method == 'desktop.request') {
      final gatewayMethod = safe['method'] as String? ?? '';
      final gatewayParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
      final handler = onGateway;
      if (handler != null) return handler(gatewayMethod, gatewayParams);
      return _defaultGateway(gatewayMethod, gatewayParams);
    }
    if (method == 'desktop.answer') return true;
    return null;
  }

  void emitEvent(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

Future<Map<Object?, Object?>> _defaultGateway(String method, Map<String, Object?> params) async {
  switch (method) {
    case 'model.options':
      return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
    case 'commands.catalog':
      return {'pairs': <Object?>[], 'categories': <Object?>[]};
    case 'config.get':
      if (params['key'] == 'approvals.mode') return {'value': 'smart'};
      if (params['key'] == 'yolo') return {'value': '0'};
      return {'value': '0'};
    case 'config.set':
      if (params['key'] == 'yolo') {
        return {'key': 'yolo', 'value': params['value'] == 'on' ? '1' : '0', 'scope': 'session'};
      }
      return {'key': params['key'], 'value': params['value']};
    case 'session.create':
      return {
        'session_id': 's1',
        'revision': 0,
        'execution_generation': 0,
        'info': {'model': 'deepseek/deepseek-chat', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
      };
    case 'session.model':
      final payload = (params['payload'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
      return {
        'session_id': 's1',
        'revision': 1,
        'execution_generation': 1,
        'status': 'ok',
        'model': payload['model'],
        'provider': payload['provider'],
      };
    case 'profiles.list':
      return {
        'profiles': [
          {'name': 'default', 'is_default': true},
        ],
      };
    case 'profiles.configure':
      return {
        'ok': true,
        'applied': {'model': true},
      };
    case 'model.save_key':
      return {
        'provider': {'slug': params['slug'], 'authenticated': true},
      };
    case 'slash.exec':
      return {'type': 'exec', 'output': 'STATUS OK'};
    case 'command.dispatch':
      return {'type': 'prefill', 'message': 'edited prompt', 'notice': 'Undone'};
    case 'approval.respond':
    case 'session.interrupt':
      return {'status': 'resolved'};
    default:
      return {};
  }
}

void main() {
  group('control-plane projections', () {
    test('parses model providers and API-key auth state', () {
      final provider = HermesModelProvider.fromMap({
        'slug': 'openai-api',
        'name': 'OpenAI API',
        'models': ['gpt-5', 'gpt-5-mini'],
        'auth_type': 'api_key',
        'authenticated': false,
        'key_env': 'OPENAI_API_KEY',
        'warning': 'paste OPENAI_API_KEY to activate',
      });
      expect(provider.supportsApiKey, isTrue);
      expect(provider.hasCredentials, isFalse);
      expect(provider.models, ['gpt-5', 'gpt-5-mini']);
      expect(provider.keyEnv, 'OPENAI_API_KEY');

      final deepseek = HermesModelProvider.fromMap({
        'slug': 'deepseek',
        'name': 'DeepSeek',
        'models': ['deepseek-flash', 'deepseek-v4-pro'],
        'authenticated': true,
        'auth_type': '',
      });
      expect(deepseek.hasCredentials, isTrue);
      expect(deepseek.supportsApiKey, isFalse);
    });

    test('catalog hides client-handled and terminal-only commands', () {
      final catalog = HermesCommandsCatalog.fromMap(
        {
          'canon': {'/reset': '/new'},
          'commands': {
            '/status': {'argument_mode': null, 'slash_exec': true, 'desktop': null},
            '/clear': {'argument_mode': null, 'slash_exec': false, 'desktop': 'terminal'},
            '/new': {'argument_mode': 'text', 'slash_exec': false, 'desktop': null},
            '/reset': {'argument_mode': 'text', 'slash_exec': false, 'desktop': null},
            '/compile': {'argument_mode': 'text', 'slash_exec': false, 'desktop': null},
          },
          'categories': [
            {
              'name': 'Session',
              'pairs': [
                ['/new', 'Start a new session'],
                ['/reset', 'Alias of new'],
                ['/clear', 'Clear screen'],
              ],
            },
            {
              'name': 'Info',
              'pairs': [
                ['/status', 'Show status'],
              ],
            },
            {
              'name': 'User commands',
              'pairs': [
                ['compile', 'Build the project'],
              ],
            },
          ],
        },
        hiddenNames: {'/new', '/reset'},
      );
      expect(catalog.commands.map((c) => c.name), ['/status', '/compile']);
      expect(catalog.commands.first.slashExec, isTrue);
      expect(catalog.commands.last.name, '/compile');
      expect(catalog.commands.last.bareName, 'compile');
      expect(catalog.commands.last.acceptsArgument, isTrue);
    });

    test('approval request redacts credential-like assignments and derives choices', () {
      final request = HermesApprovalRequest.fromMap({
        'request_id': 'r1',
        'command': 'tool --api_key=sk-secret password: hunter2 -H "Authorization: Bearer sk-bearer-secret"',
        'allow_session': true,
        'allow_permanent': false,
        'smart_denied': false,
      });
      expect(request.choices, ['once', 'session', 'deny']);
      expect(request.command, isNot(contains('sk-secret')));
      expect(request.command, isNot(contains('hunter2')));
      expect(request.command, isNot(contains('sk-bearer-secret')));
      expect(request.command, contains('***'));

      final bare = HermesApprovalRequest.fromMap({'request_id': 'r2', 'command': 'curl -H "Bearer abcdef1234567890"'});
      expect(bare.command, isNot(contains('abcdef1234567890')));
      expect(bare.command, contains('Bearer ***'));
    });
  });

  group('HermesChatController control UI', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController() async {
      client = _FakeRuntimeClient();
      controller = HermesChatController(client: client);
      await controller.initialize();
      // Let initialize's background settings/catalog/model loads settle.
      await Future<void>.delayed(const Duration(milliseconds: 5));
      client.calls.clear();
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    test('selectModel uses session.model and persists default via profiles.configure', () async {
      await setUpController();
      final ok = await controller.selectModel('deepseek-flash', 'deepseek', makeDefault: true);
      expect(ok, isTrue);
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': false,
            'model': 'deepseek-flash',
            'provider': 'deepseek',
            'revision': 1,
            'executionGeneration': 1,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.currentModel, 'deepseek-flash');
      expect(controller.currentProvider, 'deepseek');

      final modelCall = client.calls.firstWhere(
        (call) => call.method == 'desktop.request' && call.params['method'] == 'session.model',
      );
      final params = (modelCall.params['params'] as Map).cast<String, Object?>();
      expect(params['session_id'], 's1');
      expect(params.containsKey('expected_revision'), isFalse);
      expect(params.containsKey('expected_generation'), isFalse);
      expect((params['payload'] as Map)['model'], 'deepseek-flash');
      expect((params['payload'] as Map)['provider'], 'deepseek');
      expect(client.calls.where((call) => call.params['method'] == 'session.mutate'), isEmpty);

      final configure = client.calls.lastWhere(
        (call) => call.method == 'desktop.request' && call.params['method'] == 'profiles.configure',
      );
      final configureParams = (configure.params['params'] as Map).cast<String, Object?>();
      expect(configureParams['name'], 'default');
      expect(configureParams['model'], 'deepseek-flash');
      expect(configureParams['provider'], 'deepseek');
      expect(controller.modelsNotice, contains('设为默认模型'));
    });

    test('selectModel can stay session-only', () async {
      await setUpController();
      final ok = await controller.selectModel('deepseek-flash', 'deepseek', makeDefault: false);
      expect(ok, isTrue);
      expect(client.calls.where((call) => call.params['method'] == 'profiles.configure'), isEmpty);
      expect(controller.modelsNotice, contains('仅本次会话'));
    });

    test('saveApiKey sends only through gateway and never echoes the key on failure', () async {
      await setUpController();
      String? failure = await controller.saveApiKey('openai-api', 'sk-test-123');
      expect(failure, isNull);
      final save = client.calls.lastWhere((call) => call.params['method'] == 'model.save_key');
      final saveParams = (save.params['params'] as Map).cast<String, Object?>();
      expect(saveParams['slug'], 'openai-api');
      expect(saveParams['api_key'], 'sk-test-123');

      client.onGateway = (method, params) async {
        if (method == 'model.save_key') {
          throw const HermesRuntimeException('GATEWAY_RPC_ERROR', 'invalid key', {
            'rpcCode': 4001,
            'rpcData': {'reason': 'invalid_params'},
          });
        }
        return _defaultGateway(method, params);
      };
      failure = await controller.saveApiKey('openai-api', 'sk-should-not-leak');
      expect(failure, isNotNull);
      expect(failure, isNot(contains('sk-should-not-leak')));
    });

    test('queues approval/clarify prompts from desktop state and answers via desktop.answer', () async {
      await setUpController();
      await controller.send('hello');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'deepseek/deepseek-chat',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 0,
            'title': '',
            'prompts': [
              {
                'kind': 'approval',
                'prompt_id': 'req-1',
                'session_id': 's1',
                'execution_generation': 0,
                'command': 'rm -rf /tmp/hermes-test',
                'description': 'Delete temporary files',
                'choices': ['once', 'session', 'deny'],
              },
              {
                'kind': 'clarify',
                'prompt_id': 'q-1',
                'session_id': 's1',
                'execution_generation': 0,
                'question': 'Which branch?',
                'choices': ['main', 'dev'],
              },
            ],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts.length, 2);
      final approval = controller.pendingPrompts.firstWhere((prompt) => prompt.promptId == 'req-1');

      await controller.respondToPrompt(approval, 'session');
      expect(controller.pendingPrompts.length, 2);
      final respond = client.calls.lastWhere((call) => call.method == 'desktop.answer');
      expect(respond.params['epoch'], 'epoch-1');
      expect(respond.params['profile'], 'default');
      expect(respond.params['prompt_id'], 'req-1');
      expect(respond.params['execution_generation'], 0);
      expect(respond.params['kind'], 'approval');
      expect(respond.params['answer'], 'session');

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 1,
          'version': 2,
          'patch': {
            'prompts': [
              {
                'kind': 'clarify',
                'prompt_id': 'q-1',
                'session_id': 's1',
                'execution_generation': 0,
                'question': 'Which branch?',
                'choices': ['main', 'dev'],
              },
            ],
          },
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts.length, 1);
      expect(controller.pendingPrompts.single.promptId, 'q-1');

      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 2,
          'version': 3,
          'patch': {'prompts': <Object?>[]},
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts, isEmpty);
    });

    test('desktop prompt replacement removes only settled prompt', () async {
      await setUpController();
      await controller.send('hello');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 0,
            'title': '',
            'prompts': [
              {
                'kind': 'approval',
                'prompt_id': 'req-a',
                'session_id': 's1',
                'command': 'echo a',
                'choices': ['once', 'deny'],
              },
              {
                'kind': 'approval',
                'prompt_id': 'req-b',
                'session_id': 's1',
                'command': 'echo b',
                'choices': ['once', 'deny'],
              },
            ],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts.length, 2);
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 1,
          'version': 2,
          'patch': {
            'prompts': [
              {
                'kind': 'approval',
                'prompt_id': 'req-b',
                'session_id': 's1',
                'command': 'echo b',
                'choices': ['once', 'deny'],
              },
            ],
          },
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts.map((p) => p.promptId), ['req-b']);
    });

    test('new conversation resets session and ignores stale session events', () async {
      await setUpController();
      await controller.send('hello');
      expect(controller.sessionId, 's1');
      await controller.runNewConversation();
      expect(controller.sessionId, isNull);
      expect(controller.messages.single.text, '已新建会话');

      final before = controller.messages.length;
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': false,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 0,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'stale',
              'role': 'assistant',
              'parts': [
                {'type': 'text', 'text': 'stale output'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.messages.length, before);
      expect(controller.messages.any((message) => message.text.contains('stale output')), isFalse);
    });

    test('saving an unchanged connection keeps the conversation and reloads state', () async {
      await setUpController();
      await controller.send('hello');
      expect(controller.sessionId, 's1');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 1,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': 'hello'},
              ],
            },
          ],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.messages.length, 1);
      client.calls.clear();

      await controller.configure(const HermesConnectionConfig());
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.messages.length, 1);
      expect(controller.messages.single.text, 'hello');
      expect(controller.sessionId, 's1');
      expect(client.calls.where((call) => call.params['method'] == 'model.options'), isNotEmpty);
    });

    test('session YOLO uses Hermes v1.0.4 session control (no global scope)', () async {
      await setUpController();
      final ok = await controller.setSessionYolo(true);
      expect(ok, isTrue);
      expect(controller.sessionYolo, isTrue);
      final call = client.calls.lastWhere((call) => call.params['method'] == 'config.set');
      final params = (call.params['params'] as Map).cast<String, Object?>();
      expect(params['session_id'], 's1');
      expect(params['key'], 'yolo');
      expect(params['value'], 'on');
      expect(params.containsKey('scope'), isFalse);
    });

    test('desktop.state prompts are authoritative without legacy approval.pending RPC', () async {
      await setUpController();
      await controller.send('hello');
      expect(controller.sessionId, 's1');
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 0,
            'title': '',
            'prompts': [
              {
                'kind': 'approval',
                'prompt_id': 'stale-approval',
                'session_id': 's1',
                'command': 'echo hi',
                'choices': ['once', 'deny'],
              },
            ],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': <Object?>[],
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(controller.pendingPrompts.length, 1);

      client.calls.clear();
      await controller.loadPendingApprovals();
      expect(controller.pendingPrompts.length, 1);
      expect(client.calls.where((call) => call.params['method'] == 'approval.pending'), isEmpty);
    });

    test('catalog command output becomes a command card and prefill fills composer', () async {
      await setUpController();
      await controller.runCatalogCommand(
        const HermesCommandInfo(name: '/status', description: 'Show status', category: 'Info', slashExec: true),
      );
      final commandMessage = controller.messages.lastWhere((message) => message.role == HermesChatRole.command);
      expect(commandMessage.label, '/status');
      expect(commandMessage.text, 'STATUS OK');

      final slash = client.calls.lastWhere((call) => call.params['method'] == 'slash.exec');
      expect((slash.params['params'] as Map)['command'], '/status');

      await controller.runCatalogCommand(
        const HermesCommandInfo(
          name: '/undo',
          description: 'Undo last turn',
          category: 'Session',
          slashExec: false,
          argumentMode: 'text',
        ),
      );
      expect(controller.prefillText, 'edited prompt');
      expect(controller.consumePrefill(), 'edited prompt');
      expect(controller.prefillText, isNull);

      final dispatch = client.calls.lastWhere((call) => call.params['method'] == 'command.dispatch');
      final dispatchParams = (dispatch.params['params'] as Map).cast<String, Object?>();
      expect(dispatchParams['name'], 'undo');
    });
  });
}
