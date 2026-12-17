// Thin, pass-through facades over [HermesGatewayClient].
//
// None of these classes reimplements Hermes behaviour: each method only maps
// its arguments onto the canonical Gateway RPC and returns the raw JSON object.
// The runtime inside PRoot (or the remote server) remains the single source of
// truth. For any method not wrapped here use [HermesGatewayClient.callRaw].

import 'hermes_gateway_client.dart';
import 'hermes_gateway_contract.g.dart';
import 'hermes_runtime_client.dart';

/// Entry point that wires all domain facades to one [HermesGatewayClient].
class HermesRuntimeApi {
  HermesRuntimeApi({HermesGatewayClient? gateway}) : gateway = gateway ?? HermesGatewayClient();

  final HermesGatewayClient gateway;

  late final HermesSessionApi sessions = HermesSessionApi(gateway);
  late final HermesModelApi models = HermesModelApi(gateway);
  late final HermesProfileApi profiles = HermesProfileApi(gateway);
  late final HermesConfigApi config = HermesConfigApi(gateway);
  late final HermesToolsApi tools = HermesToolsApi(gateway);
  late final HermesCommandsApi commands = HermesCommandsApi(gateway);
  late final HermesApprovalsApi approvals = HermesApprovalsApi(gateway);
  late final HermesCronApi cron = HermesCronApi(gateway);
  late final HermesProjectsApi projects = HermesProjectsApi(gateway);
  late final HermesRollbackApi rollback = HermesRollbackApi(gateway);
  late final HermesSubagentApi subagents = HermesSubagentApi(gateway);
  late final HermesAttachmentApi attachments = HermesAttachmentApi(gateway);
  late final HermesPluginApi plugins = HermesPluginApi(gateway);
  late final HermesVaultApi vault = HermesVaultApi(gateway);
  late final HermesLearningApi learning = HermesLearningApi(gateway);
  late final HermesRuntimeInfoApi info = HermesRuntimeInfoApi(gateway);

  /// Escape hatch for any method in the OpenRPC catalog.
  Future<Map<String, Object?>> call(String method, [Map<String, Object?> params = const {}]) =>
      gateway.call(method, params);

  /// Escape hatch preserving non-object JSON results.
  Future<Object?> callRaw(String method, [Map<String, Object?> params = const {}, Duration? timeout]) =>
      gateway.callRaw(method, params, timeout);

  /// Contract metadata for [method].
  HermesContractMethod? describeMethod(String method, {bool canonical = false}) =>
      HermesGatewayContract.lookupMethod(method, canonical: canonical);
}

class HermesSessionApi {
  const HermesSessionApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> create([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.create', params);

  Future<Map<String, Object?>> list([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.list', params);

  Future<Map<String, Object?>> liveList({int limit = 40, bool picker = true, String? profile}) =>
      _gateway.call('session.list', {
        'scope': 'live',
        'limit': limit,
        'picker': picker,
        'profile': ?profile,
      });

  Future<Map<String, Object?>> storedList({
    String? query,
    int limit = 40,
    String? cursor,
    bool picker = true,
    String? profile,
  }) =>
      _gateway.call('session.list', {
        'scope': 'stored',
        'limit': limit,
        'picker': picker,
        if (query != null && query.isNotEmpty) 'query': query,
        'cursor': ?cursor,
        'profile': ?profile,
      });

  Future<Map<String, Object?>> mostRecent([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.most_recent', params);

  Future<Map<String, Object?>> resume(String sessionId, {String? profile}) =>
      _gateway.call('session.resume', {
        'session_id': sessionId,
        'profile': ?profile,
      });

  Future<Map<String, Object?>> info(String sessionId) =>
      _gateway.call('session.info', {'session_id': sessionId});

  Future<Map<String, Object?>> transcript(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.transcript', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> history(String sessionId) =>
      _gateway.call('session.history', {'session_id': sessionId});

  Future<Map<String, Object?>> eventsSince(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.events.since', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> eventsStats(String sessionId) =>
      _gateway.call('session.events.stats', {'session_id': sessionId});

  Future<Map<String, Object?>> stats(String sessionId) =>
      _gateway.call('session.stats', {'session_id': sessionId});

  Future<Map<String, Object?>> usage(String sessionId) =>
      _gateway.call('session.usage', {'session_id': sessionId});

  Future<Map<String, Object?>> accountUsage([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.account_usage', params);

  Future<Map<String, Object?>> contextBreakdown(String sessionId) =>
      _gateway.call('session.context_breakdown', {'session_id': sessionId});

  Future<Map<String, Object?>> exportSession(
    String sessionId, {
    String format = 'md',
    bool redact = false,
  }) =>
      _gateway.call('session.export', {
        'session_id': sessionId,
        'format': format,
        'redact': redact,
      });

  Future<Map<String, Object?>> mutate(Map<String, Object?> params) => _gateway.call('session.mutate', params);

  /// Typed helper for `session.mutate` including the revision fence.
  Future<Map<String, Object?>> mutateSession({
    required String sessionId,
    required String operation,
    required int expectedRevision,
    String? requestId,
    Map<String, Object?> payload = const {},
    int? expectedGeneration,
  }) =>
      _gateway.call('session.mutate', {
        'session_id': sessionId,
        'request_id': requestId ?? 'hermes-go-${DateTime.now().microsecondsSinceEpoch}',
        'expected_revision': expectedRevision,
        'operation': operation,
        'payload': payload,
        'expected_generation': ?expectedGeneration,
      });

  Future<Map<String, Object?>> title(String sessionId, String title) =>
      _gateway.call('session.title', {'session_id': sessionId, 'title': title});

  Future<Map<String, Object?>> delete(String sessionId) =>
      _gateway.call('session.delete', {'session_id': sessionId});

  Future<Map<String, Object?>> detach(
    String sessionId, {
    String? subscriptionId,
    String? endReason = 'tui_close',
  }) =>
      _gateway.call('session.detach', {
        'session_id': sessionId,
        'subscription_id': ?subscriptionId,
        'end_reason': ?endReason,
      });

  Future<Map<String, Object?>> interrupt(String sessionId, int executionGeneration) =>
      _gateway.call('session.interrupt', {
        'session_id': sessionId,
        'execution_generation': executionGeneration,
      });

  Future<Map<String, Object?>> promptSubmit(Map<String, Object?> params) =>
      _gateway.call('prompt.submit', params);

  Future<Map<String, Object?>> promptCancel(String sessionId, String admissionId) =>
      _gateway.call('prompt.cancel', {'session_id': sessionId, 'admission_id': admissionId});

  Future<Map<String, Object?>> promptReceipt(
    String sessionId,
    String admissionId, {
    bool includeResult = false,
  }) =>
      _gateway.call('prompt.receipt', {
        'session_id': sessionId,
        'admission_id': admissionId,
        if (includeResult) 'include_result': true,
      });

  Future<Map<String, Object?>> promptReplaceQueued({
    required String sessionId,
    required String admissionId,
    required String submissionId,
    required String text,
    List<Map<String, Object?>>? attachments,
    String? displayKind,
    String? titlePreview,
  }) =>
      _gateway.call('prompt.replace_queued', {
        'session_id': sessionId,
        'admission_id': admissionId,
        'submission_id': submissionId,
        'text': text,
        'attachments': ?attachments,
        'display_kind': ?displayKind,
        'title_preview': ?titlePreview,
      });

  Future<Map<String, Object?>> promptResumeQueue(String sessionId) =>
      _gateway.call('prompt.resume_queue', {'session_id': sessionId});

  Future<Map<String, Object?>> promptSteerQueued(String sessionId, String admissionId) =>
      _gateway.call('prompt.steer_queued', {'session_id': sessionId, 'admission_id': admissionId});

  Future<Map<String, Object?>> promptResolveUnknown(
    String sessionId,
    String admissionId,
    int executionGeneration,
  ) =>
      _gateway.call('prompt.resolve_unknown', {
        'session_id': sessionId,
        'admission_id': admissionId,
        'execution_generation': executionGeneration,
      });

  Future<Map<String, Object?>> control(String sessionId, String action, {Object? args}) =>
      _gateway.call('session.control', {
        'session_id': sessionId,
        'action': action,
        'args': ?args,
      });

  Future<Map<String, Object?>> controlRead(String sessionId) =>
      _gateway.call('session.control.read', {'session_id': sessionId});

  Future<Map<String, Object?>> promptHistoryList([Map<String, Object?> params = const {}]) =>
      _gateway.call('prompt.history.list', params);

  Future<Map<String, Object?>> promptHistoryAdd(Map<String, Object?> params) =>
      _gateway.call('prompt.history.add', params);

  /// Starts a background side-agent task (`prompt.background`).
  Future<Map<String, Object?>> background(String sessionId, String text) =>
      _gateway.call('prompt.background', {'session_id': sessionId, 'text': text});

  /// Asks a side question without polluting the main turn (`prompt.btw`).
  Future<Map<String, Object?>> btw(String sessionId, String text) =>
      _gateway.call('prompt.btw', {'session_id': sessionId, 'text': text});

  Future<Map<String, Object?>> steer(String sessionId, int executionGeneration, String text) =>
      _gateway.call('session.steer', {
        'session_id': sessionId,
        'execution_generation': executionGeneration,
        'text': text,
      });

  Future<Map<String, Object?>> redirect(String sessionId, int executionGeneration, String text) =>
      _gateway.call('session.redirect', {
        'session_id': sessionId,
        'execution_generation': executionGeneration,
        'text': text,
      });

  Future<Map<String, Object?>> branch(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.branch', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> branchStored(String parentSessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.branch_stored', {'parent_session_id': parentSessionId, ...params});

  Future<Map<String, Object?>> branchWhole(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.branch_whole', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> undo(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.undo', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> compress(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.compress', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> save(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.save', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> close(String sessionId) =>
      _gateway.call('session.close', {'session_id': sessionId});

  Future<Map<String, Object?>> archive(String sessionId, {bool archived = true}) =>
      _gateway.call('session.archive', {'session_id': sessionId, 'archived': archived});

  Future<Map<String, Object?>> setHidden(String sessionId, bool hidden) =>
      _gateway.call('session.set_hidden', {'session_id': sessionId, 'hidden': hidden});

  Future<Map<String, Object?>> prune([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.prune', params);

  Future<Map<String, Object?>> setCwd(String sessionId, String cwd) =>
      _gateway.call('session.cwd.set', {'session_id': sessionId, 'cwd': cwd});

  Future<Map<String, Object?>> moveWorkspace(String sessionKey, String cwd) =>
      _gateway.call('session.workspace.move', {'session_key': sessionKey, 'cwd': cwd});

  Future<Map<String, Object?>> worktrees(String sessionId) =>
      _gateway.call('session.worktrees', {'session_id': sessionId});

  Future<Map<String, Object?>> activate(String sessionId) =>
      _gateway.call('session.activate', {'session_id': sessionId});

  Future<Map<String, Object?>> automation(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('session.automation', {'session_id': sessionId, ...params});

  Future<Map<String, Object?>> activeList([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.active_list', params);

  Future<Map<String, Object?>> status(String sessionId) =>
      _gateway.call('session.status', {'session_id': sessionId});

  Future<Map<String, Object?>> foreignList([Map<String, Object?> params = const {}]) =>
      _gateway.call('session.foreign.list', params);

  Future<Map<String, Object?>> foreignPreview(Map<String, Object?> params) =>
      _gateway.call('session.foreign.preview', params);

  Future<Map<String, Object?>> foreignImport(Map<String, Object?> params) =>
      _gateway.call('session.foreign.import', params);
}

class HermesModelApi {
  const HermesModelApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> options({bool includeUnconfigured = true, String? sessionId}) =>
      _gateway.call('model.options', {
        'include_unconfigured': includeUnconfigured,
        'session_id': ?sessionId,
      });

  Future<Map<String, Object?>> saveKey(String slug, String apiKey) =>
      _gateway.call('model.save_key', {'slug': slug, 'api_key': apiKey});

  Future<Map<String, Object?>> disconnect(String slug) =>
      _gateway.call('model.disconnect', {'slug': slug});
}

class HermesProfileApi {
  const HermesProfileApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list({bool includeSessions = false}) =>
      _gateway.call('profiles.list', {'include_sessions': includeSessions});

  Future<Map<String, Object?>> configure(Map<String, Object?> params) =>
      _gateway.call('profiles.configure', params);

  Future<Map<String, Object?>> create(Map<String, Object?> params) =>
      _gateway.call('profiles.create', params);

  Future<Map<String, Object?>> describe(String name) =>
      _gateway.call('profiles.describe', {'name': name});

  Future<Map<String, Object?>> getAsset(String name, String asset) =>
      _gateway.call('profiles.get_asset', {'name': name, 'asset': asset});

  Future<Map<String, Object?>> setAsset(String name, String asset, Object? data) =>
      _gateway.call('profiles.set_asset', {'name': name, 'asset': asset, 'data': data});
}

class HermesConfigApi {
  const HermesConfigApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> show([Map<String, Object?> params = const {}]) =>
      _gateway.call('config.show', params);

  Future<Map<String, Object?>> get(String key, {String? sessionId}) =>
      _gateway.call('config.get', {'key': key, 'session_id': ?sessionId});

  Future<Map<String, Object?>> set(String key, Object? value, {String? sessionId}) =>
      _gateway.call('config.set', {
        'key': key,
        'value': value,
        'session_id': ?sessionId,
      });

  Future<Map<String, Object?>> reloadEnv([Map<String, Object?> params = const {}]) =>
      _gateway.call('reload.env', params);

  Future<Map<String, Object?>> reloadMcp([Map<String, Object?> params = const {}]) =>
      _gateway.call('reload.mcp', params);
}

class HermesToolsApi {
  const HermesToolsApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list({String? sessionId}) =>
      _gateway.call('tools.list', {'session_id': ?sessionId});

  Future<Map<String, Object?>> show({String? sessionId}) =>
      _gateway.call('tools.show', {'session_id': ?sessionId});

  Future<Map<String, Object?>> configure(String action, List<String> names, {String? sessionId}) =>
      _gateway.call('tools.configure', {
        'action': action,
        'names': names,
        'session_id': ?sessionId,
      });

  Future<Map<String, Object?>> toolsetsList({String? sessionId}) =>
      _gateway.call('toolsets.list', {'session_id': ?sessionId});

  Future<Map<String, Object?>> skillsManage({String action = 'list', String? query, int? page, int? pageSize}) =>
      _gateway.call('skills.manage', {
        'action': action,
        'query': ?query,
        'page': ?page,
        'page_size': ?pageSize,
      });

  Future<Map<String, Object?>> skillsReload() => _gateway.call('skills.reload', const {});

  Future<Map<String, Object?>> mcpCatalog() => _gateway.call('mcp.catalog', const {});

  Future<Map<String, Object?>> mcpServersList() => _gateway.call('mcp.servers.list', const {});

  Future<Map<String, Object?>> mcpServersAdd(Map<String, Object?> params) =>
      _gateway.call('mcp.servers.add', params);

  Future<Map<String, Object?>> mcpServersRemove(String name) =>
      _gateway.call('mcp.servers.remove', {'name': name});

  Future<Map<String, Object?>> mcpServersTest(String name) =>
      _gateway.call('mcp.servers.test', {'name': name});

  Future<Map<String, Object?>> mcpServersStatus() => _gateway.call('mcp.servers.status', const {});

  Future<Map<String, Object?>> mcpServersSetApiKey(String name, String value, {String? envVar}) =>
      _gateway.call('mcp.servers.set_api_key', {
        'name': name,
        'value': value,
        'env_var': ?envVar,
      });

  Future<Map<String, Object?>> mcpOAuthStart(String name, {String? clientRedirectUri}) =>
      _gateway.call('mcp.servers.oauth.start', {
        'name': name,
        'client_redirect_uri': ?clientRedirectUri,
      });

  Future<Map<String, Object?>> mcpOAuthPoll(String name, String sessionId) =>
      _gateway.call('mcp.servers.oauth.poll', {'name': name, 'session_id': sessionId});

  Future<Map<String, Object?>> mcpOAuthCallback(String name, String sessionId, Map<String, Object?> params) =>
      _gateway.call('mcp.servers.oauth.callback', {'name': name, 'session_id': sessionId, ...params});

  Future<Map<String, Object?>> mcpOAuthCancel(String name, String sessionId) =>
      _gateway.call('mcp.servers.oauth.cancel', {'name': name, 'session_id': sessionId});

  Future<Map<String, Object?>> processList(String sessionId) =>
      _gateway.call('process.list', {'session_id': sessionId});

  Future<Map<String, Object?>> processKill(String sessionId, String processId) =>
      _gateway.call('process.kill', {'session_id': sessionId, 'process_id': processId});

  Future<Map<String, Object?>> processStop(String sessionId) =>
      _gateway.call('process.stop', {'session_id': sessionId});

  Future<Object?> shellExec(String command, {String? sessionId, Duration? timeout}) =>
      _gateway.callRaw('shell.exec', {
        'command': command,
        'session_id': ?sessionId,
      }, timeout);
}

class HermesCommandsApi {
  const HermesCommandsApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> catalog({String? sessionId}) =>
      _gateway.call('commands.catalog', {'session_id': ?sessionId});

  Future<Map<String, Object?>> dispatch(
    String name, {
    String? arg,
    String? sessionId,
    Map<String, Object?> params = const {},
  }) =>
      _gateway.call('command.dispatch', {
        'name': name,
        'arg': ?arg,
        'session_id': ?sessionId,
        ...params,
      });

  Future<Map<String, Object?>> resolve(String name) =>
      _gateway.call('command.resolve', {'name': name});

  Future<Map<String, Object?>> observe(String sessionId, String name, {String? arg}) =>
      _gateway.call('command.observe', {
        'session_id': sessionId,
        'name': name,
        'arg': ?arg,
      });

  Future<Map<String, Object?>> slashExec(String sessionId, String command, {bool askOwner = false}) =>
      _gateway.call('slash.exec', {
        'session_id': sessionId,
        'command': command,
        if (askOwner) 'ask_owner': true,
      });

  Future<Map<String, Object?>> completeSlash(String text, {String? sessionId}) =>
      _gateway.call('complete.slash', {
        'text': text,
        'session_id': ?sessionId,
      });

  Future<Map<String, Object?>> completePath(String word, {String? cwd, String? sessionId}) =>
      _gateway.call('complete.path', {
        'word': word,
        'cwd': ?cwd,
        'session_id': ?sessionId,
      });
}

class HermesApprovalsApi {
  const HermesApprovalsApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> pending(String sessionId) =>
      _gateway.call('approval.pending', {'session_id': sessionId});

  Future<Map<String, Object?>> received(String sessionId, String requestId) =>
      _gateway.call('approval.received', {'session_id': sessionId, 'request_id': requestId});

  Future<Map<String, Object?>> respond(Map<String, Object?> params) =>
      _gateway.call('approval.respond', params);

  Future<Map<String, Object?>> clarifyRespond(Map<String, Object?> params) =>
      _gateway.call('clarify.respond', params);

  Future<Map<String, Object?>> clarifyLock(Map<String, Object?> params) =>
      _gateway.call('clarify.lock', params);
}

class HermesCronApi {
  const HermesCronApi(this._gateway);

  final HermesGatewayClient _gateway;

  /// Lists cron jobs (`cron.manage` defaults to `action: "list"`).
  Future<Map<String, Object?>> manage({Map<String, Object?> params = const {}}) =>
      _gateway.call('cron.manage', {'action': 'list', ...params});

  Future<Map<String, Object?>> status(String sessionId, String admissionId) =>
      _gateway.call('cron.status', {'session_id': sessionId, 'admission_id': admissionId});

  Future<Map<String, Object?>> submit(String jobId, String requestId, {String extraPrompt = ''}) =>
      _gateway.call('cron.submit', {
        'job_id': jobId,
        'request_id': requestId,
        'extra_prompt': extraPrompt,
      });

  Future<Map<String, Object?>> cancel(String jobId) =>
      _gateway.call('cron.cancel', {'job_id': jobId});

  Future<Map<String, Object?>> recover([Map<String, Object?> params = const {}]) =>
      _gateway.call('cron.recover', params);
}

class HermesProjectsApi {
  const HermesProjectsApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list() => _gateway.call('projects.list', const {});

  Future<Map<String, Object?>> get(String id) => _gateway.call('projects.get', {'id': id});

  Future<Map<String, Object?>> create(Map<String, Object?> params) =>
      _gateway.call('projects.create', params);

  Future<Map<String, Object?>> update(Map<String, Object?> params) =>
      _gateway.call('projects.update', params);

  Future<Map<String, Object?>> archive(String id, {bool restore = false}) =>
      _gateway.call('projects.archive', {'id': id, 'restore': restore});

  Future<Map<String, Object?>> delete(String id) => _gateway.call('projects.delete', {'id': id});

  Future<Map<String, Object?>> addFolder(String id, String path, {bool? isPrimary}) =>
      _gateway.call('projects.add_folder', {
        'id': id,
        'path': path,
        'is_primary': ?isPrimary,
      });

  Future<Map<String, Object?>> removeFolder(String id, String path) =>
      _gateway.call('projects.remove_folder', {'id': id, 'path': path});

  Future<Map<String, Object?>> setActive(String id) => _gateway.call('projects.set_active', {'id': id});

  Future<Map<String, Object?>> setPrimary(String id, String path) =>
      _gateway.call('projects.set_primary', {'id': id, 'path': path});

  Future<Map<String, Object?>> discoverRepos({bool? scan}) =>
      _gateway.call('projects.discover_repos', {'scan': ?scan});

  Future<Map<String, Object?>> recordRepos(List<Object?> repos, {Map<String, Object?> params = const {}}) =>
      _gateway.call('projects.record_repos', {'repos': repos, ...params});

  Future<Map<String, Object?>> forCwd(String cwd) => _gateway.call('projects.for_cwd', {'cwd': cwd});

  Future<Map<String, Object?>> tree([Map<String, Object?> params = const {}]) =>
      _gateway.call('projects.tree', params);

  Future<Map<String, Object?>> facts(String cwd) => _gateway.call('project.facts', {'cwd': cwd});

  Future<Map<String, Object?>> projectSessions(String projectId) =>
      _gateway.call('projects.project_sessions', {'project_id': projectId});
}

class HermesRollbackApi {
  const HermesRollbackApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list(String sessionId) =>
      _gateway.call('rollback.list', {'session_id': sessionId});

  Future<Map<String, Object?>> diff(String sessionId, String hash) =>
      _gateway.call('rollback.diff', {'session_id': sessionId, 'hash': hash});

  Future<Map<String, Object?>> restore(String sessionId, String hash, {Map<String, Object?> params = const {}}) =>
      _gateway.call('rollback.restore', {'session_id': sessionId, 'hash': hash, ...params});

  Future<Map<String, Object?>> sessionDiff(String sessionId, {Map<String, Object?> params = const {}}) =>
      _gateway.call('rollback.session_diff', {'session_id': sessionId, ...params});
}

class HermesSubagentApi {
  const HermesSubagentApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> agentsList() => _gateway.call('agents.list', const {});

  Future<Map<String, Object?>> list(String sessionId) =>
      _gateway.call('subagent.list', {'session_id': sessionId});

  Future<Map<String, Object?>> roster() => _gateway.call('subagent.roster', const {});

  Future<Map<String, Object?>> steer(String sessionId, String subagentId, String text) =>
      _gateway.call('subagent.steer', {
        'session_id': sessionId,
        'subagent_id': subagentId,
        'text': text,
      });

  Future<Map<String, Object?>> interrupt(String sessionId, String subagentId) =>
      _gateway.call('subagent.interrupt', {'session_id': sessionId, 'subagent_id': subagentId});

  Future<Map<String, Object?>> tail(String sessionId, String subagentId) =>
      _gateway.call('subagent.tail', {'session_id': sessionId, 'subagent_id': subagentId});

  Future<Map<String, Object?>> delegationStatus() => _gateway.call('delegation.status', const {});

  Future<Map<String, Object?>> delegationPause({bool? paused}) =>
      _gateway.call('delegation.pause', {'paused': ?paused});

  Future<Map<String, Object?>> spawnTreeList([Map<String, Object?> params = const {}]) =>
      _gateway.call('spawn_tree.list', params);

  Future<Map<String, Object?>> spawnTreeLoad(String path) =>
      _gateway.call('spawn_tree.load', {'path': path});

  Future<Map<String, Object?>> spawnTreeSave(Map<String, Object?> params) =>
      _gateway.call('spawn_tree.save', params);
}

class HermesAttachmentApi {
  const HermesAttachmentApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> imageAttachBytes(String sessionId, String filename, String contentBase64) =>
      _gateway.call('image.attach_bytes', {
        'session_id': sessionId,
        'filename': filename,
        'content_base64': contentBase64,
      });

  Future<Map<String, Object?>> imageAttach(Map<String, Object?> params) =>
      _gateway.call('image.attach', params);

  Future<Map<String, Object?>> imageDetach(String sessionId, String path) =>
      _gateway.call('image.detach', {'session_id': sessionId, 'path': path});

  Future<Map<String, Object?>> fileAttach(
    String sessionId, {
    String? path,
    String? name,
    String? dataUrl,
    bool? stagedUpload,
  }) =>
      _gateway.call('file.attach', {
        'session_id': sessionId,
        'path': ?path,
        'name': ?name,
        'data_url': ?dataUrl,
        'staged_upload': ?stagedUpload,
      });

  Future<Map<String, Object?>> pdfAttach(
    String sessionId, {
    String? path,
    String? filename,
    String? contentBase64,
    String? data,
    int? firstPage,
    int? lastPage,
  }) =>
      _gateway.call('pdf.attach', {
        'session_id': sessionId,
        'path': ?path,
        'filename': ?filename,
        'content_base64': ?contentBase64,
        'data': ?data,
        'first_page': ?firstPage,
        'last_page': ?lastPage,
      });

  Future<Map<String, Object?>> mediaAttach(String sessionId, String path) =>
      _gateway.call('media.attach', {'session_id': sessionId, 'path': path});

  Future<Map<String, Object?>> mediaAttachFileBytes(
    String sessionId, {
    String? filename,
    String? contentBase64,
    String? data,
    String? ext,
  }) =>
      _gateway.call('media.attach_bytes', {
        'session_id': sessionId,
        'filename': ?filename,
        'content_base64': ?contentBase64,
        'data': ?data,
        'ext': ?ext,
      });
}

class HermesPluginApi {
  const HermesPluginApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list() => _gateway.call('plugins.list', const {});

  Future<Map<String, Object?>> manage(Map<String, Object?> params) =>
      _gateway.call('plugins.manage', params);

  Future<Map<String, Object?>> catalogLookup(String name) =>
      _gateway.call('plugins.catalog.lookup', {'name': name});

  /// Calls a plugin-registered RPC (`plugin.<pluginId>.<name>`), gated on the
  /// `plugin-rpc-v1` capability advertised by `runtime.describe`.
  Future<Map<String, Object?>> call(String pluginId, String name, [Map<String, Object?> params = const {}]) async {
    if (!await _gateway.supports('plugin-rpc-v1')) {
      throw const HermesRuntimeException('UNSUPPORTED', '当前 Hermes 不支持插件 RPC（plugin-rpc-v1）');
    }
    return _gateway.call('plugin.$pluginId.$name', params);
  }
}

/// Read-only runtime introspection and usage probes used by the Runtime screen.
class HermesRuntimeInfoApi {
  const HermesRuntimeInfoApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> describe({bool refresh = false}) async =>
      await _gateway.describe(refresh: refresh) ?? const <String, Object?>{};

  Future<List<String>> capabilities({bool refresh = false}) => _gateway.capabilities(refresh: refresh);

  Future<Map<String, Object?>> gatewayCapabilities() => _gateway.call('gateway.capabilities', const {});

  Future<Map<String, Object?>> ping() => _gateway.call('ping', const {});

  Future<Map<String, Object?>> setupStatus() => _gateway.call('setup.status', const {});

  Future<Map<String, Object?>> setupRuntimeCheck() => _gateway.call('setup.runtime_check', const {});

  Future<Map<String, Object?>> verificationStatus() => _gateway.call('verification.status', const {});

  Future<Map<String, Object?>> usageBars() => _gateway.call('usage.bars', const {});

  Future<Map<String, Object?>> insights() => _gateway.call('insights.get', const {});

  Future<Map<String, Object?>> i18nLanguages() => _gateway.call('i18n.languages', const {});

  Future<Map<String, Object?>> i18nCatalog(String lang, {String surface = 'mobile'}) =>
      _gateway.call('i18n.catalog', {'lang': lang, 'surface': surface});

  Future<Map<String, Object?>> clipboardPaste(String sessionId) =>
      _gateway.call('clipboard.paste', {'session_id': sessionId});

  Future<Map<String, Object?>> collapsePaste(String text) =>
      _gateway.call('paste.collapse', {'text': text});

  Future<Map<String, Object?>> terminalResize(String sessionId, int cols) =>
      _gateway.call('terminal.resize', {'session_id': sessionId, 'cols': cols});

  Future<Map<String, Object?>> browserManage({String action = 'status', String? url, String? sessionId}) =>
      _gateway.call('browser.manage', {
        'action': action,
        'url': ?url,
        'session_id': ?sessionId,
      });
}

/// Local encrypted credential store (`vault.*`).
class HermesVaultApi {
  const HermesVaultApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> list() => _gateway.call('vault.list', const {});

  Future<Map<String, Object?>> add({
    String? kind,
    String? label,
    String? origin,
    Map<String, Object?>? secret,
  }) =>
      _gateway.call('vault.add', {
        'kind': ?kind,
        'label': ?label,
        'origin': ?origin,
        'secret': ?secret,
      });

  Future<Map<String, Object?>> update(
    String id, {
    String? label,
    String? origin,
    Map<String, Object?>? secret,
  }) =>
      _gateway.call('vault.update', {
        'id': id,
        'label': ?label,
        'origin': ?origin,
        'secret': ?secret,
      });

  Future<Map<String, Object?>> remove(String id) => _gateway.call('vault.remove', {'id': id});

  Future<Map<String, Object?>> unlock({String? name, String? password}) =>
      _gateway.call('vault.unlock', {'name': ?name, 'password': ?password});

  Future<Map<String, Object?>> lock({String? name}) =>
      _gateway.call('vault.lock', {'name': ?name});

  Future<Map<String, Object?>> sources() => _gateway.call('vault.sources', const {});

  Future<Map<String, Object?>> setSource(String name, bool enabled) =>
      _gateway.call('vault.source.set', {'name': name, 'enabled': enabled});

  Future<Map<String, Object?>> previewFill(String handle, String target) =>
      _gateway.call('vault.preview.fill', {'handle': handle, 'target': target});
}

/// Agent learning graph (`learning.*`).
class HermesLearningApi {
  const HermesLearningApi(this._gateway);

  final HermesGatewayClient _gateway;

  Future<Map<String, Object?>> frames({int? cols, int? rows, int? frames}) =>
      _gateway.call('learning.frames', {'cols': ?cols, 'rows': ?rows, 'frames': ?frames});

  Future<Map<String, Object?>> detail(String id) =>
      _gateway.call('learning.detail', {'id': id});

  Future<Map<String, Object?>> edit(String id, String content) =>
      _gateway.call('learning.edit', {'id': id, 'content': content});

  Future<Map<String, Object?>> delete(String id) =>
      _gateway.call('learning.delete', {'id': id});
}
