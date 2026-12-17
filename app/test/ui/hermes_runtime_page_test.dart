import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_gateway_client.dart';
import 'package:hermes_go/runtime/hermes_runtime_api.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_runtime_page.dart';

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <({String method, Map<String, Object?> params})>[];
  final lifecycleCalls = <String>[];

  HermesRuntimeStatus runtimeStatus = const HermesRuntimeStatus(
    phase: HermesRuntimePhase.stopped,
    runtimeVersion: '2.0.0',
    runtimeHostVersion: '1.0.0',
  );
  List<Map<Object?, Object?>> runtimeVersions = [
    {
      'id': '1.0.0',
      'runtimeVersion': '1.0.0',
      'hostVersion': '1.0.0',
      'hermesVersion': '0.9.0',
      'nodeVersion': '24.0.0',
      'abi': 'arm64-v8a',
      'active': false,
    },
    {
      'id': '2.0.0',
      'runtimeVersion': '2.0.0',
      'hostVersion': '1.0.0',
      'hermesVersion': '1.0.0',
      'nodeVersion': '24.0.0',
      'abi': 'arm64-v8a',
      'active': true,
    },
  ];

  @override
  Future<HermesRuntimeStatus> status() async => runtimeStatus;

  @override
  Future<List<Map<Object?, Object?>>> runtimes() async => runtimeVersions;

  @override
  Future<void> install() async {
    lifecycleCalls.add('install');
    runtimeStatus = const HermesRuntimeStatus(phase: HermesRuntimePhase.installing, installProgress: 20);
  }

  @override
  Future<void> start() async {
    lifecycleCalls.add('start');
    runtimeStatus = HermesRuntimeStatus(
      phase: HermesRuntimePhase.running,
      connection: 'connected',
      runtimeVersion: runtimeStatus.runtimeVersion,
      runtimeHostVersion: runtimeStatus.runtimeHostVersion,
    );
  }

  @override
  Future<void> stop() async {
    lifecycleCalls.add('stop');
    runtimeStatus = HermesRuntimeStatus(
      phase: HermesRuntimePhase.stopped,
      runtimeVersion: runtimeStatus.runtimeVersion,
      runtimeHostVersion: runtimeStatus.runtimeHostVersion,
    );
  }

  @override
  Future<Map<Object?, Object?>> selectRuntime(String version) async {
    lifecycleCalls.add('select:$version');
    runtimeStatus = HermesRuntimeStatus(
      phase: HermesRuntimePhase.stopped,
      runtimeVersion: version,
      runtimeHostVersion: runtimeStatus.runtimeHostVersion,
    );
    runtimeVersions = [
      for (final row in runtimeVersions) {...row, 'active': row['id'] == version},
    ];
    return {'active': version, 'versions': runtimeVersions};
  }

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    if (method != 'gateway.request') return null;
    final rpc = safe['method'] as String? ?? '';
    final p = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
    calls.add((method: rpc, params: p));
    switch (rpc) {
      case 'runtime.describe':
        return {
          'instance_id': 'inst-42',
          'profile_id': '/root/.hermes',
          'authority_epoch': 3,
          'capabilities': ['session.export', 'plugin-rpc-v1'],
          'session_create': <String, Object?>{},
        };
      case 'tools.list':
        return {
          'toolsets': [
            {'name': 'terminal', 'description': 'Shell commands', 'tool_count': 2, 'enabled': true, 'tools': ['terminal']},
            {'name': 'browser', 'description': 'Browser automation', 'tool_count': 4, 'enabled': false, 'tools': ['browser_exec']},
          ],
        };
      case 'tools.configure':
        return {
          'changed': (p['names'] as List?) ?? const [],
          'enabled_toolsets': ['terminal'],
          'unknown': <Object?>[],
          'missing_servers': <Object?>[],
        };
      case 'skills.manage':
        if (p['action'] == 'search') {
          return {
            'results': [
              {'name': 'git-helper', 'description': 'Git workflow helper'},
            ],
          };
        }
        if (p['action'] == 'install') {
          return {'installed': true, 'name': p['query']};
        }
        return {
          'skills': {
            'general': ['git-helper', 'pdf-tools'],
          },
        };
      case 'skills.reload':
        return {'output': 'Reloading skills...\n2 skill(s) available', 'result': <String, Object?>{}};
      case 'mcp.servers.list':
        return {
          'servers': [
            {
              'name': 'notion',
              'transport': 'http',
              'url': 'https://example.com/mcp',
              'args': <Object?>[],
              'enabled': true,
              'source': 'config',
            },
          ],
        };
      case 'mcp.servers.test':
        return {'ok': true, 'tools': ['search', 'fetch'], 'oauth_needed': false};
      case 'mcp.servers.remove':
        return {'ok': true, 'removed': true};
      case 'mcp.servers.add':
        return {'ok': true, 'name': p['name'], 'server': <String, Object?>{}};
      case 'cron.manage':
        if (p['action'] == 'list' || p['action'] == null) {
          return {
            'jobs': [
              {
                'job_id': 'job-1',
                'name': 'nightly',
                'schedule': '0 3 * * *',
                'enabled': true,
                'next_run_at': '2026-12-18T03:00:00',
                'prompt_preview': 'build report',
              },
            ],
            'count': 1,
          };
        }
        return {'success': true, 'job_id': 'job-1', 'job': <String, Object?>{}};
      case 'projects.list':
        return {
          'active_id': 'p1',
          'projects': [
            {
              'id': 'p1',
              'name': 'Demo',
              'description': 'Workspace project',
              'archived': false,
              'folders': [
                {'path': '/root/workspace', 'is_primary': true},
              ],
            },
            {
              'id': 'p2',
              'name': 'Side',
              'archived': false,
              'folders': <Object?>[],
            },
          ],
        };
      case 'projects.create':
        return {'project': {'id': 'p3', 'name': p['name']}};
      case 'projects.set_active':
      case 'projects.add_folder':
      case 'projects.archive':
      case 'projects.delete':
        return {'project': {'id': p['id']}};
      case 'profiles.list':
        return {
          'profiles': [
            {
              'name': 'default',
              'is_default': true,
              'model': 'deepseek-chat',
              'provider': 'deepseek',
              'description': '主档案',
            },
          ],
        };
      case 'profiles.describe':
        return {'name': p['name'], 'model': 'deepseek-chat', 'skills': <Object?>[]};
      case 'profiles.create':
        return {'ok': true, 'name': p['name'], 'path': '/root/.hermes/profiles/${p['name']}', 'mirrored': <Object?>[]};
      case 'rollback.list':
        return {
          'enabled': true,
          'checkpoints': [
            {'hash': 'abc12345deadbeef', 'message': 'before edit', 'timestamp': '2026-12-17T10:00:00'},
          ],
        };
      case 'rollback.restore':
        return {'success': true};
      case 'subagent.list':
        return {
          'subagents': [
            {'subagent_id': 'sub-1', 'status': 'running', 'goal': 'check tests'},
          ],
          'delegations': <Object?>[],
        };
      case 'subagent.steer':
        return {'status': 'ok', 'subagent_id': p['subagent_id'], 'text': p['text']};
      case 'subagent.interrupt':
        return {'found': true, 'subagent_id': p['subagent_id']};
      case 'subagent.tail':
        return {'subagent_id': p['subagent_id'], 'available': true, 'text': 'running tests...', 'truncated': false};
      case 'session.worktrees':
        return {
          'worktrees': [
            {'path': '/root/workspace/.worktrees/feature-a', 'branch': 'feature-a'},
          ],
        };
      case 'config.set':
        return {'key': p['key'], 'value': p['value'], 'scope': 'global'};
      case 'reload.env':
        return {'updated': ['DEEPSEEK_API_KEY']};
      case 'reload.mcp':
        return {'status': 'ok', 'message': '1 server reloaded'};
      case 'session.branch':
        return {
          'session_id': 'runtime-2',
          'stored_session_id': 'stored-2',
          'title': '分支会话',
          'message_count': 1,
        };
      default:
        return <String, Object?>{'ok': true, 'method': rpc};
    }
  }

  void emitStatus(HermesRuntimeStatus status) {
    _events.add({'type': 'status', 'status': {
      'phase': switch (status.phase) {
        HermesRuntimePhase.notInstalled => 'notInstalled',
        HermesRuntimePhase.installing => 'installing',
        HermesRuntimePhase.starting => 'starting',
        HermesRuntimePhase.running => 'running',
        HermesRuntimePhase.stopping => 'stopping',
        HermesRuntimePhase.stopped => 'stopped',
        HermesRuntimePhase.error => 'error',
      },
      'bridgeReady': status.bridgeReady,
      'connection': status.connection,
      'error': status.error,
      'errorCode': status.errorCode,
      'installProgress': status.installProgress,
      'runtimeVersion': status.runtimeVersion,
      'runtimeHostVersion': status.runtimeHostVersion,
    }});
  }

  Future<void> close() => _events.close();
}

Future<HermesRuntimeApi> _pumpPanel(WidgetTester tester, _FakeRuntimeClient client, {String? sessionId}) async {
  tester.view.physicalSize = const Size(1080, 2400);
  tester.view.devicePixelRatio = 1.0;
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  final api = HermesRuntimeApi(gateway: HermesGatewayClient(client: client));
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: HermesRuntimePanel(api: api, sessionId: sessionId, runtimeClient: client),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return api;
}

Future<void> _scrollTo(WidgetTester tester, Finder finder) async {
  await tester.scrollUntilVisible(finder, 260, scrollable: find.byType(Scrollable).first);
  await tester.pumpAndSettle();
}

/// Lets the 4-second SnackBar timer elapse so it no longer covers bottom controls.
Future<void> _clearSnack(WidgetTester tester) async {
  await tester.pump(const Duration(seconds: 5));
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('runtime panel toggles toolsets, runs probes and uses the raw RPC console', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client, sessionId: 'runtime-1');

    expect(find.text('terminal'), findsOneWidget);
    expect(find.text('2 个工具'), findsOneWidget);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'tools.configure').single.params, {
      'action': 'disable',
      'names': ['terminal'],
      'session_id': 'runtime-1',
    });
    await _clearSnack(tester);

    await _scrollTo(tester, find.text('运行时描述'));
    await tester.tap(find.text('运行时描述'));
    await tester.pumpAndSettle();
    expect(find.textContaining('"instance_id": "inst-42"'), findsOneWidget);

    await _scrollTo(tester, find.text('自定义 RPC'));
    await _scrollTo(tester, find.text('执行 RPC'));
    final methodField = find.widgetWithText(TextField, '方法名（OpenRPC）');
    final paramsField = find.widgetWithText(TextField, '参数 JSON 对象');
    await tester.enterText(methodField, 'session.title');
    await tester.enterText(paramsField, '{"session_id":"runtime-1","title":"新标题"}');
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '执行 RPC'));
    await tester.pumpAndSettle();
    expect(client.calls.last.method, 'session.title');
    expect(client.calls.last.params, {'session_id': 'runtime-1', 'title': '新标题'});
    expect(find.textContaining('"ok": true'), findsOneWidget);
  });

  testWidgets('skills, MCP and cron actions call the matching gateway RPCs', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client, sessionId: 'runtime-1');

    await _scrollTo(tester, find.text('已安装技能'));
    expect(find.textContaining('git-helper'), findsOneWidget);
    final searchField = find.widgetWithText(TextField, '搜索技能中心');
    await tester.enterText(searchField, 'git');
    await tester.tap(find.widgetWithText(FilledButton, '搜索'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'skills.manage').last.params, {
      'action': 'search',
      'query': 'git',
    });
    expect(find.text('Git workflow helper'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '安装'));
    await tester.pumpAndSettle();
    expect(
      client.calls
          .where((c) => c.method == 'skills.manage' && c.params['action'] == 'install')
          .single
          .params,
      {'action': 'install', 'query': 'git-helper'},
    );
    await _clearSnack(tester);

    await _scrollTo(tester, find.text('MCP 服务器管理'));
    await tester.tap(find.widgetWithText(TextButton, '测试'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'mcp.servers.test').single.params, {'name': 'notion'});
    await _clearSnack(tester);

    await tester.tap(find.widgetWithText(TextButton, '移除'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '移除'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'mcp.servers.remove').single.params, {'name': 'notion'});
    await _clearSnack(tester);

    await _scrollTo(tester, find.text('定时任务管理'));
    await tester.tap(find.widgetWithText(TextButton, '新建任务'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '名称 *'), 'daily');
    await tester.enterText(find.widgetWithText(TextField, '调度 *'), '0 8 * * *');
    await tester.enterText(find.widgetWithText(TextField, '任务提示词 *'), '写日报');
    await tester.tap(find.widgetWithText(FilledButton, '确定'));
    await tester.pumpAndSettle();
    expect(
      client.calls.where((c) => c.method == 'cron.manage' && c.params['action'] == 'add').single.params,
      {
        'action': 'add',
        'name': 'daily',
        'schedule': '0 8 * * *',
        'prompt': '写日报',
      },
    );
    await _clearSnack(tester);

    await tester.tap(find.widgetWithText(TextButton, '暂停'));
    await tester.pumpAndSettle();
    expect(
      client.calls.where((c) => c.method == 'cron.manage' && c.params['action'] == 'pause').single.params,
      {
        'action': 'pause',
        'name': 'job-1',
      },
    );
    await _clearSnack(tester);
  });

  testWidgets('projects and profiles list/edit actions work', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client, sessionId: 'runtime-1');

    await _scrollTo(tester, find.text('项目管理'));
    expect(find.text('Demo'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '添加文件夹').first);
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '文件夹路径 *'), '/root/workspace/sub');
    await tester.tap(find.widgetWithText(FilledButton, '确定'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'projects.add_folder').single.params, {
      'id': 'p1',
      'path': '/root/workspace/sub',
    });
    await _clearSnack(tester);

    await _scrollTo(tester, find.text('配置档案管理'));
    expect(find.textContaining('deepseek/deepseek-chat'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '详情'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'profiles.describe').single.params, {'name': 'default'});
    expect(find.textContaining('"name": "default"'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '关闭'));
    await tester.pumpAndSettle();
  });

  testWidgets('session actions restore rollback checkpoint and steer subagent', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client, sessionId: 'runtime-1');

    await _scrollTo(tester, find.text('会话操作'));
    expect(find.text('before edit'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '恢复'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '恢复'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'rollback.restore').single.params, {
      'session_id': 'runtime-1',
      'hash': 'abc12345deadbeef',
    });
    await _clearSnack(tester);

    final worktreeCalls = client.calls.where((c) => c.method == 'session.worktrees');
    expect(worktreeCalls, isNotEmpty);
    expect(worktreeCalls.every((c) => c.params['session_id'] == 'runtime-1'), isTrue);
    await _scrollTo(tester, find.textContaining('feature-a'));
    expect(find.textContaining('feature-a'), findsOneWidget);

    await _scrollTo(tester, find.text('sub-1'));
    await tester.tap(find.widgetWithText(TextButton, '日志'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'subagent.tail').single.params, {
      'session_id': 'runtime-1',
      'subagent_id': 'sub-1',
    });
    expect(find.textContaining('running tests...'), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, '关闭'));
    await tester.pumpAndSettle();

    await tester.tap(find.widgetWithText(TextButton, '引导'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '指令 *'), '加快进度');
    await tester.tap(find.widgetWithText(FilledButton, '确定'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'subagent.steer').single.params, {
      'session_id': 'runtime-1',
      'subagent_id': 'sub-1',
      'text': '加快进度',
    });
    await _clearSnack(tester);

    await tester.tap(find.widgetWithText(TextButton, '中断'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '中断'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'subagent.interrupt').single.params, {
      'session_id': 'runtime-1',
      'subagent_id': 'sub-1',
    });
  });

  testWidgets('maintenance section reloads env/MCP and sets typed config values', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client, sessionId: 'runtime-1');

    await _scrollTo(tester, find.text('配置与维护'));
    await tester.tap(find.widgetWithText(OutlinedButton, '重载环境变量'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'reload.env').single.params, const <String, Object?>{});
    expect(find.textContaining('已重载环境变量：DEEPSEEK_API_KEY'), findsOneWidget);
    await _clearSnack(tester);

    await tester.tap(find.widgetWithText(OutlinedButton, '重载 MCP 配置'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'reload.mcp').single.params, const <String, Object?>{});
    expect(find.textContaining('1 server reloaded'), findsOneWidget);
    await _clearSnack(tester);

    await tester.tap(find.widgetWithText(FilledButton, '设置配置项'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '配置键 *'), 'agent.max_turns');
    await tester.enterText(find.widgetWithText(TextField, '值 *'), '25');
    await tester.tap(find.widgetWithText(FilledButton, '保存'));
    await tester.pumpAndSettle();
    expect(client.calls.where((c) => c.method == 'config.set').single.params, {
      'key': 'agent.max_turns',
      'value': 25,
    });
    expect(find.textContaining('已更新配置 agent.max_turns'), findsOneWidget);
    await _clearSnack(tester);
  });

  testWidgets('session section shows a hint when there is no active session', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client);

    await _scrollTo(tester, find.text('当前没有活动会话，先发送一条消息后可使用会话级操作（分支、检查点、子代理）。'));
    expect(find.textContaining('当前没有活动会话'), findsOneWidget);
    expect(client.calls.where((c) => c.method.startsWith('rollback.') || c.method.startsWith('subagent.')), isEmpty);
  });

  testWidgets('runtime section lists versions and drives install/start/stop/select', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client);

    expect(find.text('运行时状态'), findsOneWidget);
    expect(find.text('2.0.0'), findsWidgets);
    expect(find.text('2 个'), findsOneWidget);
    expect(find.text('当前'), findsWidgets);
    expect(find.textContaining('Hermes 1.0.0'), findsOneWidget);

    await tester.tap(find.widgetWithText(OutlinedButton, '安装 / 更新'));
    await tester.pumpAndSettle();
    expect(client.lifecycleCalls, ['install']);
    expect(find.text('正在安装'), findsWidgets);
    expect(find.textContaining('安装进度 20%'), findsOneWidget);

    client.runtimeStatus = HermesRuntimeStatus(
      phase: HermesRuntimePhase.stopped,
      runtimeVersion: client.runtimeStatus.runtimeVersion,
      runtimeHostVersion: client.runtimeStatus.runtimeHostVersion,
    );
    client.emitStatus(client.runtimeStatus);
    await tester.pumpAndSettle();
    expect(find.text('已停止'), findsWidgets);

    await tester.tap(find.widgetWithText(OutlinedButton, '启动'));
    await tester.pumpAndSettle();
    expect(client.lifecycleCalls, ['install', 'start']);
    expect(find.textContaining('运行中'), findsWidgets);
    expect(find.text('切换版本前请先停止运行时。'), findsOneWidget);
    expect(find.widgetWithText(TextButton, '切换'), findsNWidgets(1));
    await tester.tap(find.widgetWithText(TextButton, '切换'));
    await tester.pumpAndSettle();
    expect(client.lifecycleCalls, ['install', 'start']);

    await tester.tap(find.widgetWithText(OutlinedButton, '停止'));
    await tester.pumpAndSettle();
    expect(client.lifecycleCalls, ['install', 'start', 'stop']);

    await tester.tap(find.widgetWithText(TextButton, '切换'));
    await tester.pumpAndSettle();
    expect(client.lifecycleCalls, ['install', 'start', 'stop', 'select:1.0.0']);
    expect(find.text('切换版本前请先停止运行时。'), findsNothing);
    expect(find.text('1.0.0'), findsWidgets);
    await _clearSnack(tester);
  });

  testWidgets('runtime section displays action and status errors', (tester) async {
    final client = _FakeRuntimeClient();
    addTearDown(client.close);
    await _pumpPanel(tester, client);

    client.runtimeStatus = const HermesRuntimeStatus(
      phase: HermesRuntimePhase.error,
      runtimeVersion: '2.0.0',
      error: 'Hermes bridge exited with code 1',
      errorCode: 'BRIDGE_EXITED',
    );
    client.emitStatus(client.runtimeStatus);
    await tester.pumpAndSettle();
    expect(find.textContaining('运行时进程意外退出 (BRIDGE_EXITED)'), findsOneWidget);
    expect(find.text('运行出错'), findsWidgets);
  });
}
