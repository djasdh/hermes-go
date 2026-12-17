import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_history_sheet.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

Map<String, Object?> _innerParams(_FakeCall call) {
  final raw = call.params['params'];
  return raw is Map ? raw.cast<String, Object?>() : const <String, Object?>{};
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_FakeCall>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onGateway;

  HermesRuntimeStatus statusValue = const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connected',
    canonical: true,
  );

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => statusValue;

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
      final rawParams = safe['params'];
      final gatewayParams = rawParams is Map ? rawParams.cast<String, Object?>() : const <String, Object?>{};
      final handler = onGateway;
      if (handler != null) return handler(gatewayMethod, gatewayParams);
      return _defaultGateway(gatewayMethod, gatewayParams);
    }
    return null;
  }

  List<Map<String, Object?>> gatewayParamsFor(String gatewayMethod) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == gatewayMethod) _innerParams(call),
  ];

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
      if (params['key'] == 'yolo') return {'value': '0'};
      return {'value': 'smart'};
    case 'approval.pending':
      return {'approvals': <Object?>[]};
    case 'session.list':
      return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    default:
      return <Object?, Object?>{};
  }
}

Map<String, Object?> _row(
  String id, {
  String? title,
  String? preview,
  String source = 'cli',
  String model = 'deepseek-chat',
  String cwd = '/root/workspace',
  String gitBranch = 'main',
  int startedAt = 1700000000,
  int messageCount = 12,
  bool running = false,
  bool pinned = false,
  int lastActiveAt = 1700000100,
  String? resolvedId,
}) => {
  'id': id,
  'session_id': id,
  'resolved_id': resolvedId ?? 'runtime-$id',
  'root_title': title ?? id,
  'title': title ?? '会话 $id',
  'preview': preview ?? '预览 $id',
  'source': source,
  'model': model,
  'cwd': cwd,
  'git_branch': gitBranch,
  'started_at': startedAt,
  'message_count': messageCount,
  'running': running,
  'pinned': pinned,
  'last_active_at': lastActiveAt,
};

Map<String, Object?> _snapshot({
  String sessionId = 'runtime-1',
  String storedSessionId = 'stored-1',
  int revision = 3,
  int executionGeneration = 1,
  bool running = false,
  String title = '历史会话 A',
  String model = 'deepseek-chat',
  String provider = 'deepseek',
  String approvalMode = 'smart',
  List<Object?> messages = const [],
  List<Object?> prompts = const [],
  String? subscriptionId,
}) => {
  'session_id': sessionId,
  'stored_session_id': storedSessionId,
  'revision': revision,
  'execution_generation': executionGeneration,
  'subscription_id': ?subscriptionId,
  'running': running,
  'info': {'model': model, 'provider': provider, 'approval_mode': approvalMode, 'title': title},
  'desktopState': {
    'epoch': 'epoch-1',
    'profile': 'default',
    'session_id': sessionId,
    'stored_session_id': storedSessionId,
    'version': 1,
    'state': {
      'messages': messages,
      'busy': running,
      'model': model,
      'provider': provider,
      'revision': revision,
      'executionGeneration': executionGeneration,
      'title': title,
      'prompts': prompts,
      'queue': <Object?>[],
    },
  },
};

List<Map<String, Object?>> _defaultStoredRows() => [
  _row(
    'stored-1',
    title: '历史会话 A',
    preview: '预览 A',
    source: 'cli',
    model: 'deepseek-chat',
    cwd: '/root/workspace',
    gitBranch: 'main',
    startedAt: 1700000000,
    messageCount: 12,
    running: false,
    pinned: true,
    lastActiveAt: 1700000100,
    resolvedId: 'runtime-1',
  ),
  _row(
    'stored-2',
    title: '历史会话 B',
    preview: '预览 B',
    messageCount: 4,
    lastActiveAt: 1700000200,
    resolvedId: 'runtime-2',
  ),
];

class _HistoryGateway {
  _HistoryGateway({List<Map<String, Object?>>? storedRows}) : storedRows = storedRows ?? _defaultStoredRows();

  final List<Map<String, Object?>> storedRows;

  final Map<String, Map<String, Object?>> snapshots = {
    'stored-1': _snapshot(
      sessionId: 'runtime-1',
      storedSessionId: 'stored-1',
      revision: 3,
      executionGeneration: 1,
      title: '历史会话 A',
    ),
    'stored-2': _snapshot(
      sessionId: 'runtime-2',
      storedSessionId: 'stored-2',
      revision: 4,
      executionGeneration: 1,
      title: '历史会话 B',
      subscriptionId: 'sub-2',
      messages: [
        {
          'id': 'u1',
          'role': 'user',
          'parts': [
            {'type': 'text', 'text': '恢复的问题'},
          ],
        },
        {
          'id': 'a1',
          'role': 'assistant',
          'parts': [
            {'type': 'text', 'text': '恢复的回答'},
          ],
        },
      ],
    ),
  };

  Future<Map<Object?, Object?>> call(String method, Map<String, Object?> params) async {
    switch (method) {
      case 'session.list':
        if (params['scope'] == 'live') {
          return {'sessions': <Object?>[], 'scope': 'live'};
        }
        return {'sessions': storedRows, 'scope': 'stored', 'next_cursor': null};
      case 'session.resume':
        final id = params['session_id'] as String? ?? '';
        final snapshot = snapshots[id];
        if (snapshot == null) return <Object?, Object?>{};
        return Map<Object?, Object?>.from(snapshot);
      case 'session.create':
        return {
          'session_id': 'runtime-new',
          'stored_session_id': 'stored-new',
          'revision': 0,
          'execution_generation': 0,
          'subscription_id': 'sub-new',
          'info': {'title': null, 'model': 'deepseek-chat', 'provider': 'deepseek', 'approval_mode': 'smart'},
        };
      case 'session.mutate':
        final operation = params['operation'] as String? ?? '';
        final sessionId = params['session_id'] as String? ?? '';
        final payload = (params['payload'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
        final revision = (params['expected_revision'] as int? ?? 0) + 1;
        final generation = params['expected_generation'] as int? ?? 0;
        if (operation == 'rename') {
          return {
            'session_id': sessionId,
            'revision': revision,
            'execution_generation': generation,
            'operation': 'rename',
            'title': payload['title'] ?? '',
          };
        }
        if (operation == 'sidebar') {
          return {
            'session_id': sessionId,
            'revision': revision,
            'execution_generation': generation,
            'operation': 'sidebar',
            ...payload,
          };
        }
        if (operation == 'delete') {
          return {
            'session_id': sessionId,
            'revision': revision,
            'execution_generation': generation,
            'operation': 'delete',
            'deleted': true,
          };
        }
        return {
          'session_id': sessionId,
          'revision': revision,
          'execution_generation': generation,
          'operation': operation,
        };
      case 'session.title':
        return {'title': params['title'] ?? '', 'session_key': params['session_id'] ?? ''};
      case 'session.sidebar':
        return {'session_id': params['session_id'] ?? '', 'pinned': params['pinned'] == true};
      case 'session.delete':
        return {'session_id': params['session_id'] ?? '', 'deleted': true};
      case 'session.detach':
        return {'ok': true};
      case 'session.most_recent':
        return {'session_id': null};
      default:
        return _defaultGateway(method, params);
    }
  }
}

Future<({_FakeRuntimeClient client, HermesChatController controller})> _setUpHistory() async {
  final client = _FakeRuntimeClient()..onGateway = _HistoryGateway().call;
  final controller = HermesChatController(client: client);
  await controller.initialize();
  await controller.loadSessions();
  return (client: client, controller: controller);
}

Future<void> _pumpPanel(WidgetTester tester, HermesChatController controller) async {
  await tester.pumpWidget(
    MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(useMaterial3: true, colorScheme: ColorScheme.fromSeed(seedColor: Colors.blue)),
      home: Scaffold(body: HermesHistoryPanel(controller: controller)),
    ),
  );
  await tester.pumpAndSettle();
}

Finder _rowMenu(String rowId) =>
    find.descendant(of: find.byKey(ValueKey<String>('hermes-session-$rowId')), matching: find.byIcon(Icons.more_vert));

void main() {
  testWidgets('renders canonical history rows, new-conversation tile and current badge', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    expect(await controller.resumeSession('stored-1'), isTrue);
    await _pumpPanel(tester, controller);

    expect(find.text('历史会话 A'), findsOneWidget);
    expect(find.text('历史会话 B'), findsOneWidget);
    expect(find.text('预览 A'), findsOneWidget);
    expect(find.text('新建会话'), findsOneWidget);
    expect(find.text('当前'), findsOneWidget);
    expect(find.text('置顶'), findsOneWidget);
    expect(find.text('更早'), findsOneWidget);
    final firstCard = find.byKey(const ValueKey<String>('hermes-session-stored-1'));
    expect(find.descendant(of: firstCard, matching: find.text('当前')), findsOneWidget);
    expect(find.descendant(of: firstCard, matching: find.textContaining('12 条消息')), findsOneWidget);
    expect(find.descendant(of: firstCard, matching: find.textContaining('CLI')), findsOneWidget);
    expect(controller.isCurrentSession(controller.sessions.first), isTrue);
    expect(controller.sessions, hasLength(2));
  });

  testWidgets('search debounces and sends canonical stored query', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    await _pumpPanel(tester, controller);
    client.calls.clear();

    final searchField = find.byType(TextField);
    expect(searchField, findsOneWidget);
    await tester.enterText(searchField, '历史');
    await tester.pump();

    List<Map<String, Object?>> storedCalls() =>
        client.gatewayParamsFor('session.list').where((params) => params['scope'] == 'stored').toList();
    expect(storedCalls().where((params) => params['query'] == '历史'), isEmpty);

    await tester.pump(const Duration(milliseconds: 350));
    await tester.pumpAndSettle();

    final queryCalls = storedCalls().where((params) => params['query'] == '历史').toList();
    expect(queryCalls, hasLength(1));
    expect(queryCalls.single, equals({'scope': 'stored', 'limit': 40, 'picker': true, 'query': '历史'}));
    expect(controller.sessionsQuery, '历史');

    expect(find.byTooltip('清除'), findsOneWidget);
    await tester.tap(find.byTooltip('清除'));
    await tester.pumpAndSettle();

    expect(controller.sessionsQuery, '');
    expect(storedCalls().last.containsKey('query'), isFalse);
    expect(tester.widget<TextField>(searchField).controller?.text, isEmpty);
    expect(find.text('历史会话 A'), findsOneWidget);
  });

  testWidgets('tapping a non-current session resumes it', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    await _pumpPanel(tester, controller);
    client.calls.clear();

    await tester.ensureVisible(find.text('历史会话 B'));
    await tester.tap(find.text('历史会话 B'));
    await tester.pumpAndSettle();

    final resumes = client.gatewayParamsFor('session.resume');
    expect(resumes.where((params) => params['session_id'] == 'stored-2'), hasLength(1));
    expect(controller.sessionId, 'runtime-2');
    expect(controller.storedSessionId, 'stored-2');
    expect(controller.messages.map((message) => message.text), containsAll(['恢复的问题', '恢复的回答']));
    expect(controller.sessionsQuery, '');
    expect(find.text('当前'), findsOneWidget);
  });

  testWidgets('rename via popup menu updates row title', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    expect(await controller.resumeSession('stored-1'), isTrue);
    await _pumpPanel(tester, controller);
    client.calls.clear();

    await tester.tap(_rowMenu('stored-1'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('重命名'));
    await tester.pumpAndSettle();

    final dialogField = find.descendant(of: find.byType(AlertDialog), matching: find.byType(TextField));
    expect(dialogField, findsOneWidget);
    expect(tester.widget<TextField>(dialogField).controller?.text, '历史会话 A');
    await tester.enterText(dialogField, '新标题');
    await tester.pump();
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();

    final rename = client.gatewayParamsFor('session.title');
    expect(rename, hasLength(1));
    expect(rename.single['session_id'], 'runtime-1');
    expect(rename.single['title'], '新标题');
    expect(client.gatewayParamsFor('session.mutate'), isEmpty);
    expect(controller.sessions.first.title, '新标题');
    expect(find.text('新标题'), findsOneWidget);
    expect(find.text('历史会话 A'), findsNothing);
  });

  testWidgets('delete opens confirmation dialog and removes row only after confirming', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    await _pumpPanel(tester, controller);
    client.calls.clear();

    await tester.tap(_rowMenu('stored-2'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await tester.pumpAndSettle();

    expect(find.byType(AlertDialog), findsOneWidget);
    expect(find.text('删除会话？'), findsOneWidget);
    expect(find.textContaining('历史会话 B'), findsWidgets);

    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(client.gatewayParamsFor('session.mutate'), isEmpty);
    expect(controller.sessions.map((session) => session.id), contains('stored-2'));
    expect(find.text('历史会话 B'), findsOneWidget);

    await tester.tap(_rowMenu('stored-2'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '删除'));
    await tester.pumpAndSettle();

    final delete = client.gatewayParamsFor('session.delete');
    expect(delete, hasLength(1));
    expect(delete.single, {'session_id': 'runtime-2'});
    expect(client.gatewayParamsFor('session.mutate'), isEmpty);
    expect(controller.sessions.map((session) => session.id), ['stored-1']);
    expect(find.text('历史会话 B'), findsNothing);
  });

  testWidgets('provisional draft row is shown and renamed via session.title', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    expect(controller.hasProvisionalSession, isTrue);
    await _pumpPanel(tester, controller);
    expect(find.byKey(const ValueKey<String>('hermes-provisional-session')), findsOneWidget);
    expect(find.text('新会话'), findsOneWidget);
    expect(find.text('尚未发送消息'), findsOneWidget);

    final menu = find.descendant(
      of: find.byKey(const ValueKey<String>('hermes-provisional-session')),
      matching: find.byIcon(Icons.more_vert),
    );
    await tester.tap(menu);
    await tester.pumpAndSettle();
    await tester.tap(find.text('重命名'));
    await tester.pumpAndSettle();
    final dialogField = find.descendant(of: find.byType(AlertDialog), matching: find.byType(TextField));
    await tester.enterText(dialogField, '草稿标题');
    await tester.pump();
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();

    final titleCalls = client.gatewayParamsFor('session.title');
    expect(titleCalls, hasLength(1), reason: '$titleCalls');
    expect(titleCalls.single, {'session_id': 'runtime-new', 'title': '草稿标题'});
    client.emitEvent({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 'runtime-new',
        'stored_session_id': 'stored-new',
        'baseVersion': 0,
        'version': 1,
        'patch': {
          'busy': false,
          'model': 'deepseek-chat',
          'provider': 'deepseek',
          'revision': 1,
          'executionGeneration': 0,
          'title': '草稿标题',
          'prompts': <Object?>[],
          'queue': <Object?>[],
        },
        'messageStart': 0,
        'messageTail': <Object?>[],
      },
    });
    await tester.pumpAndSettle();
    expect(controller.hasProvisionalSession, isFalse);
    expect(controller.sessionTitle, '草稿标题');
    expect(controller.sessions.firstWhere((row) => row.id == 'stored-new').title, '草稿标题');
    expect(find.byKey(const ValueKey<String>('hermes-provisional-session')), findsNothing);
    expect(find.text('草稿标题'), findsOneWidget);
    expect(find.text('当前'), findsOneWidget);
  });

  testWidgets('pin menu action sends sidebar mutation and updates the row', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    await controller.loadSessions();
    await _pumpPanel(tester, controller);
    client.calls.clear();

    await tester.ensureVisible(find.text('历史会话 B'));
    await tester.tap(_rowMenu('stored-2'));
    await tester.pumpAndSettle();
    final pinItem = find.widgetWithText(PopupMenuItem<String>, '置顶');
    expect(pinItem, findsOneWidget);
    await tester.tap(pinItem);
    await tester.pumpAndSettle();

    final sidebar = client.gatewayParamsFor('session.sidebar').single;
    expect(sidebar, {'session_id': 'runtime-2', 'pinned': true});
    expect(client.gatewayParamsFor('session.mutate'), isEmpty);
    final row = controller.sessions.firstWhere((item) => item.id == 'stored-2');
    expect(row.pinned, isTrue);
    expect(controller.sessions.first.pinned, isTrue);
    expect(find.byTooltip('已置顶'), findsNWidgets(2));
  });

  testWidgets('export menu renders markdown through session.export and opens native share', (tester) async {
    final setup = await _setUpHistory();
    final client = setup.client;
    final controller = setup.controller;
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });

    final gateway = _HistoryGateway();
    client.onGateway = (method, params) async {
      if (method == 'session.export') {
        return {'format': 'md', 'filename': 'hermes_session_stored-1.md', 'content': '# 历史会话 A\n\n导出正文'};
      }
      return gateway.call(method, params);
    };
    expect(await controller.resumeSession('stored-1'), isTrue);
    Map<Object?, Object?>? sharedArgs;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      const MethodChannel('hermes/app'),
      (call) async {
        if (call.method == 'shareText') {
          sharedArgs = (call.arguments as Map?)?.cast<Object?, Object?>();
          return true;
        }
        return null;
      },
    );
    addTearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
        const MethodChannel('hermes/app'),
        null,
      );
    });

    await _pumpPanel(tester, controller);
    client.calls.clear();
    await tester.tap(_rowMenu('stored-1'));
    await tester.pumpAndSettle();
    final exportItem = find.widgetWithText(PopupMenuItem<String>, '导出');
    expect(exportItem, findsOneWidget);
    await tester.tap(exportItem);
    await tester.pumpAndSettle();

    final request = client.gatewayParamsFor('session.export').single;
    expect(request, {'session_id': 'runtime-1', 'format': 'md', 'redact': false});
    expect(sharedArgs?['subject'], 'hermes_session_stored-1.md');
    expect(sharedArgs?['text'], contains('导出正文'));
  });
}
