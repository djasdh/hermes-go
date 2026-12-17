import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_gateway_client.dart';
import 'package:hermes_go/runtime/hermes_runtime_api.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();
  final calls = <_FakeCall>[];
  Map<String, Object?> describeResult = const {
    'instance_id': 'i-1',
    'profile_id': 'p-1',
    'authority_epoch': 2,
    'capabilities': ['session.export', 'plugin-rpc-v1'],
    'session_create': <String, Object?>{},
  };

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    calls.add(_FakeCall(method, safe));
    if (method != 'desktop.request') return null;
    final rpc = safe['method'] as String? ?? '';
    final rpcParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
    if (rpc == 'runtime.describe') return describeResult;
    return {'method': rpc, 'params': rpcParams};
  }

  List<_FakeCall> rpcCalls(String method) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == method) call,
  ];

  Future<void> close() => _events.close();
}

void main() {
  late _FakeRuntimeClient runtime;
  late HermesRuntimeApi api;

  setUp(() {
    runtime = _FakeRuntimeClient();
    api = HermesRuntimeApi(gateway: HermesGatewayClient(client: runtime));
  });

  tearDown(() async {
    await runtime.close();
  });

  test('session facade forwards list/resume/export and Desktop mutation arguments', () async {
    await api.sessions.storedList(query: 'date', cursor: 'c1', limit: 20);
    await api.sessions.liveList(limit: 40);
    await api.sessions.resume('stored-1');
    await api.sessions.info('runtime-1');
    await api.sessions.exportSession('runtime-1');
    await api.sessions.title('runtime-1', '新标题');
    await api.sessions.sidebar('runtime-1', true);
    await api.sessions.model('runtime-1', model: 'm1', provider: 'p1');
    await api.sessions.compress('runtime-1', focus: '重点');
    await api.sessions.delete('runtime-1');
    await api.sessions.detach('runtime-1', consumer: 'flutter-temp-1');
    await api.sessions.interrupt('runtime-1', 7);
    await api.sessions.steer('runtime-1', 7, '换个方向');
    await api.sessions.branchStored('stored-1');
    await api.sessions.moveWorkspace('key-1', '/root/workspace');

    expect(runtime.rpcCalls('session.list').map((c) => c.params['params']).toList(), [
      {'scope': 'stored', 'limit': 20, 'picker': true, 'query': 'date', 'cursor': 'c1'},
      {'scope': 'live', 'limit': 40, 'picker': true},
    ]);
    expect(runtime.rpcCalls('session.resume').single.params['params'], {'session_id': 'stored-1'});
    expect(runtime.rpcCalls('session.info').single.params['params'], {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('session.export').single.params['params'], {
      'session_id': 'runtime-1',
      'format': 'md',
      'redact': false,
    });
    expect(runtime.rpcCalls('session.title').single.params['params'], {
      'session_id': 'runtime-1',
      'title': '新标题',
    });
    expect(runtime.rpcCalls('session.sidebar').single.params['params'], {
      'session_id': 'runtime-1',
      'pinned': true,
    });
    expect(runtime.rpcCalls('session.model').single.params['params'], {
      'session_id': 'runtime-1',
      'payload': {'model': 'm1', 'provider': 'p1'},
    });
    expect(runtime.rpcCalls('session.compress').single.params['params'], {
      'session_id': 'runtime-1',
      'focus_topic': '重点',
    });
    expect(runtime.rpcCalls('session.mutate'), isEmpty);
    expect(runtime.rpcCalls('session.detach').single.params['consumer'], 'flutter-temp-1');
    expect(runtime.rpcCalls('session.detach').single.params['params'], {
      'session_id': 'runtime-1',
      'end_reason': 'tui_close',
    });
    expect(runtime.rpcCalls('session.interrupt').single.params['params'], {
      'session_id': 'runtime-1',
      'execution_generation': 7,
    });
    expect(runtime.rpcCalls('session.steer').single.params['params'], {
      'session_id': 'runtime-1',
      'execution_generation': 7,
      'text': '换个方向',
    });
    expect(runtime.rpcCalls('session.branch_stored').single.params['params'], {
      'parent_session_id': 'stored-1',
    });
    expect(runtime.rpcCalls('session.workspace.move').single.params['params'], {
      'session_key': 'key-1',
      'cwd': '/root/workspace',
    });
  });

  test('tools, mcp, skills and processes use contract parameter names', () async {
    await api.tools.list(sessionId: 'runtime-1');
    await api.tools.configure('enable', ['terminal'], sessionId: 'runtime-1');
    await api.tools.skillsManage(action: 'list', query: 'git');
    await api.tools.mcpServersList();
    await api.tools.mcpServersStatus();
    await api.tools.mcpServersSetApiKey('github', 'secret-value', envVar: 'GITHUB_TOKEN');
    await api.tools.mcpOAuthPoll('notion', 'runtime-1');
    await api.tools.processKill('runtime-1', 'proc-2');
    await api.tools.processStop('runtime-1');

    expect(runtime.rpcCalls('tools.list').single.params['params'], {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('tools.configure').single.params['params'], {
      'action': 'enable',
      'names': ['terminal'],
      'session_id': 'runtime-1',
    });
    expect(runtime.rpcCalls('skills.manage').single.params['params'], {'action': 'list', 'query': 'git'});
    expect(runtime.rpcCalls('mcp.servers.status').single.params['params'], const <String, Object?>{});
    expect(runtime.rpcCalls('mcp.servers.set_api_key').single.params['params'], {
      'name': 'github',
      'value': 'secret-value',
      'env_var': 'GITHUB_TOKEN',
    });
    expect(runtime.rpcCalls('mcp.servers.oauth.poll').single.params['params'], {
      'name': 'notion',
      'session_id': 'runtime-1',
    });
    expect(runtime.rpcCalls('process.kill').single.params['params'], {
      'session_id': 'runtime-1',
      'process_id': 'proc-2',
    });
    expect(runtime.rpcCalls('process.stop').single.params['params'], {'session_id': 'runtime-1'});
  });

  test('cron, projects, commands, approvals, config and attachments pack arguments', () async {
    await api.cron.manage();
    await api.cron.manage(params: {'action': 'add', 'name': 'nightly', 'schedule': '0 3 * * *'});
    await api.projects.list();
    await api.projects.addFolder('p-1', '/root/workspace/app');
    await api.projects.facts('/root/workspace');
    await api.projects.discoverRepos(scan: true);
    await api.commands.dispatch('help', arg: 'session', sessionId: 'runtime-1');
    await api.commands.observe('runtime-1', 'compress');
    await api.commands.slashExec('runtime-1', '/status');
    await api.approvals.pending('runtime-1');
    await api.approvals.received('runtime-1', 'req-1');
    await api.config.get('approvals.mode', sessionId: 'runtime-1');
    await api.config.set('approvals.mode', 'manual');
    await api.subagents.roster();
    await api.subagents.steer('runtime-1', 'sub-1', '继续');
    await api.attachments.imageAttachBytes('runtime-1', 'a.png', 'iVBORw0KGgo=');
    await api.info.i18nCatalog('zh');
    await api.info.usageBars();

    expect(runtime.rpcCalls('cron.manage').map((c) => c.params['params']).toList(), [
      {'action': 'list'},
      {'action': 'add', 'name': 'nightly', 'schedule': '0 3 * * *'},
    ]);
    expect(runtime.rpcCalls('projects.add_folder').single.params['params'], {
      'id': 'p-1',
      'path': '/root/workspace/app',
    });
    expect(runtime.rpcCalls('project.facts').single.params['params'], {'cwd': '/root/workspace'});
    expect(runtime.rpcCalls('projects.discover_repos').single.params['params'], {'scan': true});
    expect(runtime.rpcCalls('command.dispatch').single.params['params'], {
      'name': 'help',
      'arg': 'session',
      'session_id': 'runtime-1',
    });
    expect(runtime.rpcCalls('command.observe').single.params['params'], {
      'session_id': 'runtime-1',
      'name': 'compress',
    });
    expect(runtime.rpcCalls('slash.exec').single.params['params'], {
      'session_id': 'runtime-1',
      'command': '/status',
    });
    expect(runtime.rpcCalls('approval.pending').single.params['params'], {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('approval.received').single.params['params'], {
      'session_id': 'runtime-1',
      'request_id': 'req-1',
    });
    expect(runtime.rpcCalls('config.get').single.params['params'], {
      'key': 'approvals.mode',
      'session_id': 'runtime-1',
    });
    expect(runtime.rpcCalls('config.set').single.params['params'], {
      'key': 'approvals.mode',
      'value': 'manual',
    });
    expect(runtime.rpcCalls('subagent.roster').single.params['params'], const <String, Object?>{});
    expect(runtime.rpcCalls('subagent.steer').single.params['params'], {
      'session_id': 'runtime-1',
      'subagent_id': 'sub-1',
      'text': '继续',
    });
    expect(runtime.rpcCalls('image.attach_bytes').single.params['params'], {
      'session_id': 'runtime-1',
      'filename': 'a.png',
      'content_base64': 'iVBORw0KGgo=',
    });
    expect(runtime.rpcCalls('i18n.catalog').single.params['params'], {'lang': 'zh', 'surface': 'mobile'});
    expect(runtime.rpcCalls('usage.bars').single.params['params'], const <String, Object?>{});
  });

  test('plugin namespace call is gated on plugin-rpc-v1 capability', () async {
    expect(await api.plugins.call('echo', 'ping', const {'text': 'hi'}), {
      'method': 'plugin.echo.ping',
      'params': {'text': 'hi'},
    });
    expect(runtime.rpcCalls('plugin.echo.ping'), hasLength(1));

    runtime.describeResult = const {
      'instance_id': 'i-1',
      'profile_id': 'p-1',
      'authority_epoch': 2,
      'capabilities': ['session.export'],
      'session_create': <String, Object?>{},
    };
    await api.gateway.supports('plugin-rpc-v1', refresh: true);
    await expectLater(
      api.plugins.call('echo', 'ping'),
      throwsA(isA<HermesRuntimeException>().having((e) => e.code, 'code', 'UNSUPPORTED')),
    );
    expect(runtime.rpcCalls('plugin.echo.ping'), hasLength(1));
  });

  test('queued prompt controls and session control wrap canonical fence params', () async {
    await api.sessions.promptReplaceQueued(
      sessionId: 'runtime-1',
      admissionId: 'adm-1',
      submissionId: 'sub-2',
      text: '改成这个',
      displayKind: 'user',
    );
    await api.sessions.promptResumeQueue('runtime-1');
    await api.sessions.promptSteerQueued('runtime-1', 'adm-1');
    await api.sessions.promptResolveUnknown('runtime-1', 'adm-1', 9);
    await api.sessions.control('runtime-1', 'model', args: {'model': 'm'});
    await api.sessions.controlRead('runtime-1');

    expect(runtime.rpcCalls('prompt.replace_queued').single.params['params'], {
      'session_id': 'runtime-1',
      'admission_id': 'adm-1',
      'submission_id': 'sub-2',
      'text': '改成这个',
      'display_kind': 'user',
    });
    expect(runtime.rpcCalls('prompt.resume_queue').single.params['params'], {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('prompt.steer_queued').single.params['params'], {
      'session_id': 'runtime-1',
      'admission_id': 'adm-1',
    });
    expect(runtime.rpcCalls('prompt.resolve_unknown').single.params['params'], {
      'session_id': 'runtime-1',
      'admission_id': 'adm-1',
      'execution_generation': 9,
    });
    expect(runtime.rpcCalls('session.control').single.params['params'], {
      'session_id': 'runtime-1',
      'action': 'model',
      'args': {'model': 'm'},
    });
    expect(runtime.rpcCalls('session.control.read').single.params['params'], {'session_id': 'runtime-1'});
  });

  test('vault, learning, side prompts, extension attachments and utility RPCs forward args', () async {
    await api.sessions.background('runtime-1', '检查日志');
    await api.sessions.btw('runtime-1', '这个问题什么意思');
    await api.attachments.fileAttach('runtime-1', path: '/root/workspace/report.pdf', name: '报告');
    await api.attachments.pdfAttach('runtime-1', filename: 'a.pdf', contentBase64: 'JVBERi0=', firstPage: 1, lastPage: 2);
    await api.attachments.mediaAttach('runtime-1', '/root/workspace/demo.mp3');
    await api.attachments.mediaAttachFileBytes('runtime-1', filename: 'demo.mp3', contentBase64: 'SUQz', ext: 'mp3');
    await api.vault.list();
    await api.vault.add(kind: 'login', label: 'GitHub', origin: 'github.com', secret: {'password': 'x'});
    await api.vault.update('v-1', label: 'GitHub 2');
    await api.vault.remove('v-1');
    await api.vault.unlock(name: 'default', password: 'pw');
    await api.vault.lock(name: 'default');
    await api.vault.sources();
    await api.vault.setSource('browser', true);
    await api.vault.previewFill('h-1', 'github.com');
    await api.learning.frames(cols: 80, rows: 24, frames: 36);
    await api.learning.detail('l-1');
    await api.learning.edit('l-1', '新内容');
    await api.learning.delete('l-1');
    await api.info.clipboardPaste('runtime-1');
    await api.info.collapsePaste('line1\nline2');
    await api.info.terminalResize('runtime-1', 100);
    await api.info.browserManage(action: 'status', sessionId: 'runtime-1');

    expect(runtime.rpcCalls('prompt.background').single.params['params'], {'session_id': 'runtime-1', 'text': '检查日志'});
    expect(runtime.rpcCalls('prompt.btw').single.params['params'], {'session_id': 'runtime-1', 'text': '这个问题什么意思'});
    expect(runtime.rpcCalls('file.attach').single.params['params'], {
      'session_id': 'runtime-1',
      'path': '/root/workspace/report.pdf',
      'name': '报告',
    });
    expect(runtime.rpcCalls('pdf.attach').single.params['params'], {
      'session_id': 'runtime-1',
      'filename': 'a.pdf',
      'content_base64': 'JVBERi0=',
      'first_page': 1,
      'last_page': 2,
    });
    expect(runtime.rpcCalls('media.attach').single.params['params'], {
      'session_id': 'runtime-1',
      'path': '/root/workspace/demo.mp3',
    });
    expect(runtime.rpcCalls('media.attach_bytes').single.params['params'], {
      'session_id': 'runtime-1',
      'filename': 'demo.mp3',
      'content_base64': 'SUQz',
      'ext': 'mp3',
    });
    expect(runtime.rpcCalls('vault.list').single.params['params'], const <String, Object?>{});
    expect(runtime.rpcCalls('vault.add').single.params['params'], {
      'kind': 'login',
      'label': 'GitHub',
      'origin': 'github.com',
      'secret': {'password': 'x'},
    });
    expect(runtime.rpcCalls('vault.update').single.params['params'], {'id': 'v-1', 'label': 'GitHub 2'});
    expect(runtime.rpcCalls('vault.remove').single.params['params'], {'id': 'v-1'});
    expect(runtime.rpcCalls('vault.unlock').single.params['params'], {'name': 'default', 'password': 'pw'});
    expect(runtime.rpcCalls('vault.lock').single.params['params'], {'name': 'default'});
    expect(runtime.rpcCalls('vault.sources').single.params['params'], const <String, Object?>{});
    expect(runtime.rpcCalls('vault.source.set').single.params['params'], {'name': 'browser', 'enabled': true});
    expect(runtime.rpcCalls('vault.preview.fill').single.params['params'], {'handle': 'h-1', 'target': 'github.com'});
    expect(runtime.rpcCalls('learning.frames').single.params['params'], {'cols': 80, 'rows': 24, 'frames': 36});
    expect(runtime.rpcCalls('learning.detail').single.params['params'], {'id': 'l-1'});
    expect(runtime.rpcCalls('learning.edit').single.params['params'], {'id': 'l-1', 'content': '新内容'});
    expect(runtime.rpcCalls('learning.delete').single.params['params'], {'id': 'l-1'});
    expect(runtime.rpcCalls('clipboard.paste').single.params['params'], {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('paste.collapse').single.params['params'], {'text': 'line1\nline2'});
    expect(runtime.rpcCalls('terminal.resize').single.params['params'], {'session_id': 'runtime-1', 'cols': 100});
    expect(runtime.rpcCalls('browser.manage').single.params['params'], {
      'action': 'status',
      'session_id': 'runtime-1',
    });
  });

  test('escape hatches and contract metadata expose all methods', () async {
    await api.call('tools.list', {'session_id': 'runtime-1'});
    expect(runtime.rpcCalls('tools.list'), hasLength(1));
    final spec = api.describeMethod('session.export', canonical: true);
    expect(spec, isNotNull);
    expect(spec!.requiredParams, contains('session_id'));
    expect(spec.resultFields, containsAll(['format', 'filename', 'content']));
  });
}
