// 官方 Desktop 会话判定黑盒录制脚本。
//
// 只从参数指定的上游 apps/desktop/src 原样导入模块并调用公开导出函数，记录具名
// 输入/输出；不加载 bridge/src，不实现任何业务逻辑。无值导入的模块使用 Node 24
// 原生 TS 直接导入；store/reconnect-scope.ts 需要上游 @hermes/shared 的
// backendScopePrefix，因此用 esbuild 把该模块与仓库现有 third_party/hermes-shared
// （同一锁定提交 446e305fe5508432c6980f06e43d92dab74d0ba0）一起打包后导入。
//
// 样本来源（均来自锁定提交的官方合成测试）：
// - resume-verdicts.ts:
//   app/session/hooks/use-session-actions/resume-verdicts.test.ts
//   app/session/hooks/use-session-actions/utils.test.ts 的
//   isSessionGoneError / goneSessionVerdict / resolveResumedBusy 用例
// - replay-gap-owner.ts: lib/replay-gap-owner.test.ts
// - reconnect-scope.ts: store/session-states-reconnect.test.ts 中
//   reconcileBusyStatesOnReconnect 的主连接、独立连接、focused runtime、
//   本地 secondary profile 与同连接 live secondary socket 场景（按测试里记录的
//   event scope 调用官方 matchesReconnectScope 判定）
// - session-ids.ts: lib/session-ids.test.ts
//
// 用法：node scripts/record-session.mjs <绝对路径 apps/desktop/src> [--write]
// 默认逐字校验 bridge/test/session-golden.json；加 --write 才重写基线。
import { existsSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { build } from 'esbuild'

const args = process.argv.slice(2)
const write = args.includes('--write')
const sourceArg = args.find(arg => arg !== '--write')

if (!sourceArg) {
  throw new Error('用法：node scripts/record-session.mjs <绝对路径 apps/desktop/src> [--write]')
}

if (!path.isAbsolute(sourceArg)) {
  throw new Error('上游 apps/desktop/src 参数必须是绝对路径')
}

const srcRoot = sourceArg
if (!existsSync(srcRoot) || !statSync(srcRoot).isDirectory()) {
  throw new Error(`上游源码目录不存在：${srcRoot}`)
}

const sharedEntry = fileURLToPath(new URL('../../third_party/hermes-shared/src/index.ts', import.meta.url))
const sharedScopeFile = fileURLToPath(new URL('../../third_party/hermes-shared/src/backend-scope.ts', import.meta.url))
if (!existsSync(sharedEntry) || !existsSync(sharedScopeFile)) {
  throw new Error(`缺少同版 @hermes/shared 入口：${sharedEntry}`)
}

async function importUpstream(relativePath) {
  const file = path.join(srcRoot, relativePath)
  if (!existsSync(file)) {
    throw new Error(`缺少上游模块：${file}`)
  }

  return import(pathToFileURL(file).href)
}

function resolveTsFile(base) {
  const candidates = [base, `${base}.ts`, `${base}.tsx`, path.join(base, 'index.ts'), path.join(base, 'index.tsx')]

  for (const candidate of candidates) {
    if (existsSync(candidate) && statSync(candidate).isFile()) {
      return candidate
    }
  }

  throw new Error(`无法解析上游模块：${base}`)
}

async function importUpstreamBundled(relativePath) {
  const entryPoint = path.join(srcRoot, relativePath)
  if (!existsSync(entryPoint)) {
    throw new Error(`缺少上游模块：${entryPoint}`)
  }

  const result = await build({
    absWorkingDir: srcRoot,
    bundle: true,
    entryPoints: [entryPoint],
    format: 'esm',
    legalComments: 'none',
    logLevel: 'silent',
    platform: 'node',
    plugins: [
      {
        name: 'upstream-aliases',
        setup(pluginBuild) {
          pluginBuild.onResolve({ filter: /^@hermes\/shared$/ }, () => ({ path: sharedEntry }))
          pluginBuild.onResolve({ filter: /^@\// }, resolveArgs => ({
            path: resolveTsFile(path.join(srcRoot, resolveArgs.path.slice(2)))
          }))
        }
      }
    ],
    sourcemap: false,
    target: 'node24',
    write: false
  })

  const code = result.outputFiles[0].text
  return import(`data:text/javascript;base64,${Buffer.from(code, 'utf8').toString('base64')}`)
}

const resumeVerdicts = await importUpstream('app/session/hooks/use-session-actions/resume-verdicts.ts')
const replayGapOwner = await importUpstream('lib/replay-gap-owner.ts')
const sessionIds = await importUpstream('lib/session-ids.ts')
const reconnectScope = await importUpstreamBundled('store/reconnect-scope.ts')
const { registryBackendScopeKey } = await import(pathToFileURL(sharedScopeFile).href)

// JSON 无法携带 undefined/Set，样本输入里用缺省字段或 null 表示 undefined，
// liveSecondaryScopes 用数组表示，调用官方函数时再还原。
function recordSection(definitions) {
  return definitions.map(({ name, input, run }) => ({ name, input, output: run(input) }))
}

const isSessionGoneErrorCases = recordSection([
  {
    name: '404-error-is-gone',
    input: { error: { message: 'Request failed 404' } },
    run: ({ error }) => resumeVerdicts.isSessionGoneError(new Error(error.message))
  },
  {
    name: 'session-not-found-error-is-gone',
    input: { error: { message: 'Session not found' } },
    run: ({ error }) => resumeVerdicts.isSessionGoneError(new Error(error.message))
  },
  {
    name: 'connection-refused-is-not-gone',
    input: { error: { message: 'ECONNREFUSED' } },
    run: ({ error }) => resumeVerdicts.isSessionGoneError(new Error(error.message))
  },
  {
    name: 'null-is-not-gone',
    input: { error: null },
    run: () => resumeVerdicts.isSessionGoneError(null)
  }
])

const goneSessionVerdictCases = recordSection([
  {
    name: 'calm-genuinely-gone-drafts',
    input: { createdThisRun: false, stillListed: false, switchInFlight: false },
    run: input => resumeVerdicts.goneSessionVerdict(input)
  },
  {
    name: 'switch-in-flight-retries',
    input: { createdThisRun: false, stillListed: false, switchInFlight: true },
    run: input => resumeVerdicts.goneSessionVerdict(input)
  },
  {
    name: 'still-listed-retries',
    input: { createdThisRun: false, stillListed: true, switchInFlight: false },
    run: input => resumeVerdicts.goneSessionVerdict(input)
  },
  {
    name: 'created-this-run-retries',
    input: { createdThisRun: true, stillListed: false, switchInFlight: false },
    run: input => resumeVerdicts.goneSessionVerdict(input)
  }
])

const resolveResumedBusyCases = recordSection([
  {
    name: 'stale-idle-snapshot-keeps-live-busy',
    input: { snapshotRunning: false, liveBusy: true },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'undefined-snapshot-keeps-live-busy',
    input: { liveBusy: true },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'null-snapshot-keeps-live-busy',
    input: { snapshotRunning: null, liveBusy: true },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'snapshot-and-live-agree-idle',
    input: { snapshotRunning: false, liveBusy: false },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'undefined-snapshot-and-live-idle',
    input: { liveBusy: false },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'running-snapshot-adopted-without-live-state',
    input: { snapshotRunning: true, liveBusy: false },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  },
  {
    name: 'running-snapshot-and-live-busy',
    input: { snapshotRunning: true, liveBusy: true },
    run: input => resumeVerdicts.resolveResumedBusy(input.snapshotRunning, input.liveBusy)
  }
])

const busyChangedDuringResumeCases = recordSection([
  {
    name: 'stale-pre-disconnect-busy-is-not-new',
    input: {
      latest: { busy: true, turnLive: true, turnStartedAt: 10000 },
      baseline: { busy: true, turnLive: true, turnStartedAt: 10000 }
    },
    run: ({ latest, baseline }) => resumeVerdicts.busyChangedDuringResume(latest, baseline)
  },
  {
    name: 'idle-baseline-new-busy-is-new',
    input: {
      latest: { busy: true, turnLive: true, turnStartedAt: 20000 },
      baseline: { busy: false, turnLive: false, turnStartedAt: null }
    },
    run: ({ latest, baseline }) => resumeVerdicts.busyChangedDuringResume(latest, baseline)
  },
  {
    name: 'advanced-turn-start-is-new',
    input: {
      latest: { busy: true, turnLive: true, turnStartedAt: 20000 },
      baseline: { busy: true, turnLive: true, turnStartedAt: 10000 }
    },
    run: ({ latest, baseline }) => resumeVerdicts.busyChangedDuringResume(latest, baseline)
  },
  {
    name: 'turn-became-live-is-new',
    input: {
      latest: { busy: true, turnLive: true, turnStartedAt: 10000 },
      baseline: { busy: true, turnLive: false, turnStartedAt: 10000 }
    },
    run: ({ latest, baseline }) => resumeVerdicts.busyChangedDuringResume(latest, baseline)
  },
  {
    name: 'new-stream-identity-on-stale-busy-is-new',
    input: {
      latest: { busy: true, turnLive: true, turnStartedAt: 10000, streamTurnId: 'turn-new', streamId: 's-new' },
      baseline: { busy: true, turnLive: true, turnStartedAt: 10000, streamTurnId: 'turn-old', streamId: 's-old' }
    },
    run: ({ latest, baseline }) => resumeVerdicts.busyChangedDuringResume(latest, baseline)
  }
])

const gatewayEventSourceCases = recordSection([
  {
    name: 'tagged-remote-source',
    input: { event: { connectionId: 'backend-a', profile: 'work' } },
    run: ({ event }) => replayGapOwner.gatewayEventSource(event)
  },
  {
    name: 'untagged-local-source',
    input: { event: { profile: 'work' } },
    run: ({ event }) => replayGapOwner.gatewayEventSource(event)
  }
])

const eventSourceMatchesOwnerCases = recordSection([
  {
    name: 'exact-route-same-connection-and-profile',
    input: {
      event: { connectionId: 'backend-a', profile: 'work' },
      owner: { connectionId: 'backend-a', profile: 'work' }
    },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  },
  {
    name: 'exact-route-other-connection-does-not-match',
    input: {
      event: { connectionId: 'backend-a', profile: 'work' },
      owner: { connectionId: 'backend-b', profile: 'work' }
    },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  },
  {
    name: 'exact-route-other-profile-does-not-match',
    input: {
      event: { connectionId: 'backend-a', profile: 'work' },
      owner: { connectionId: 'backend-a', profile: 'default' }
    },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  },
  {
    name: 'bare-profile-matches-untagged-local-event',
    input: { event: { profile: 'work' }, owner: 'work' },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  },
  {
    name: 'bare-profile-rejects-tagged-remote-event',
    input: { event: { connectionId: 'backend-a', profile: 'work' }, owner: 'work' },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  },
  {
    name: 'missing-owner-does-not-match',
    input: { event: { profile: 'work' }, owner: null },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(
        replayGapOwner.gatewayEventSource(event),
        owner === null ? undefined : owner
      )
  },
  {
    name: 'empty-owner-does-not-match',
    input: { event: { profile: 'work' }, owner: '' },
    run: ({ event, owner }) =>
      replayGapOwner.eventSourceMatchesOwner(replayGapOwner.gatewayEventSource(event), owner)
  }
])

const scopeA = registryBackendScopeKey('connA', 'default')
const scopeB = registryBackendScopeKey('connB', 'default')
const scopeHomelab = registryBackendScopeKey('homelab', 'default')
const scopeOtherHost = registryBackendScopeKey('other-host', 'default')
const scopeJody = registryBackendScopeKey('homelab', 'jody')

function decodeReconnectScope(scope) {
  if (scope === null) {
    return undefined
  }

  if (typeof scope === 'string') {
    return scope
  }

  const { liveSecondaryScopes, ...rest } = scope
  return liveSecondaryScopes === undefined
    ? rest
    : { ...rest, liveSecondaryScopes: new Set(liveSecondaryScopes) }
}

const reconnectScopeCases = recordSection([
  {
    name: 'primary-clears-untagged-busy',
    input: { recorded: null, scope: null, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-skips-registry-scoped-session',
    input: { recorded: scopeA, scope: null, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'scoped-reconcile-retires-own-focused-runtime',
    input: { recorded: scopeA, scope: scopeA, focused: true },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'scoped-reconcile-skips-other-connection',
    input: { recorded: scopeB, scope: scopeA, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'scoped-reconcile-skips-primary-untagged',
    input: { recorded: null, scope: scopeA, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-skips-local-secondary-profile-scope',
    input: { recorded: 'jody', scope: null, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'profile-scoped-reconcile-clears-local-secondary',
    input: { recorded: 'jody', scope: 'jody', focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-reconnect-retires-own-connection-runtime',
    input: { recorded: scopeHomelab, scope: { connectionId: 'homelab', primary: true }, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-reconnect-skips-other-connection-runtime',
    input: { recorded: scopeOtherHost, scope: { connectionId: 'homelab', primary: true }, focused: false },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-reconnect-leaves-focused-runtime-to-resume',
    input: { recorded: scopeHomelab, scope: { connectionId: 'homelab', primary: true }, focused: true },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-reconnect-spares-live-secondary-on-same-connection',
    input: {
      recorded: scopeJody,
      scope: { connectionId: 'homelab', liveSecondaryScopes: [scopeJody], primary: true },
      focused: false
    },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  },
  {
    name: 'primary-reconnect-retires-primary-profile-on-same-connection',
    input: {
      recorded: scopeHomelab,
      scope: { connectionId: 'homelab', liveSecondaryScopes: [scopeJody], primary: true },
      focused: false
    },
    run: ({ recorded, scope, focused }) =>
      reconnectScope.matchesReconnectScope(recorded ?? undefined, decodeReconnectScope(scope), focused)
  }
])

const storedSessionIdForNotificationCases = recordSection([
  {
    name: 'translates-runtime-id-to-stored-id',
    input: { id: 'runtime-123', map: [['stored-abc', 'runtime-123']] },
    run: ({ id, map }) => sessionIds.storedSessionIdForNotification(id, new Map(map))
  },
  {
    name: 'unknown-id-passes-through',
    input: { id: 'stored-xyz', map: [['stored-abc', 'runtime-123']] },
    run: ({ id, map }) => sessionIds.storedSessionIdForNotification(id, new Map(map))
  },
  {
    name: 'empty-map-passes-through',
    input: { id: 'runtime-123', map: [] },
    run: ({ id, map }) => sessionIds.storedSessionIdForNotification(id, new Map(map))
  },
  {
    name: 'selects-matching-stored-id-among-several',
    input: {
      id: 'runtime-2',
      map: [
        ['stored-1', 'runtime-1'],
        ['stored-2', 'runtime-2'],
        ['stored-3', 'runtime-3']
      ]
    },
    run: ({ id, map }) => sessionIds.storedSessionIdForNotification(id, new Map(map))
  },
  {
    name: 'stored-key-is-not-treated-as-runtime-id',
    input: { id: 'stored-1', map: [['stored-1', 'runtime-1']] },
    run: ({ id, map }) => sessionIds.storedSessionIdForNotification(id, new Map(map))
  }
])

const golden = {
  resumeVerdicts: {
    isSessionGoneError: isSessionGoneErrorCases,
    goneSessionVerdict: goneSessionVerdictCases,
    resolveResumedBusy: resolveResumedBusyCases,
    busyChangedDuringResume: busyChangedDuringResumeCases
  },
  replayGapOwner: {
    gatewayEventSource: gatewayEventSourceCases,
    eventSourceMatchesOwner: eventSourceMatchesOwnerCases
  },
  reconnectScope: {
    matchesReconnectScope: reconnectScopeCases
  },
  storedRuntimeIds: {
    storedSessionIdForNotification: storedSessionIdForNotificationCases
  }
}

const output = `${JSON.stringify(golden, null, 2)}\n`
const goldenFile = new URL('../test/session-golden.json', import.meta.url)

if (write) {
  writeFileSync(goldenFile, output)
} else if (readFileSync(goldenFile, 'utf8') !== output) {
  throw new Error('官方会话录制结果与锁定数据不符')
}

const count = [
  ...Object.values(golden.resumeVerdicts),
  ...Object.values(golden.replayGapOwner),
  ...Object.values(golden.reconnectScope),
  ...Object.values(golden.storedRuntimeIds)
].reduce((total, cases) => total + cases.length, 0)

console.log(`会话判定样本 ${count} 条 → ${write ? '写入' : '校验'} session-golden.json`)
