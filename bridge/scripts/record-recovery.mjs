// 黑盒录制锁定版 Hermes Desktop 的会话恢复与已准备提交日志行为。
// 来源：NousResearch/hermes-agent @ 446e305fe5508432c6980f06e43d92dab74d0ba0（MIT）。
// 只读取并执行上游 apps/desktop/src 与同级 apps/desktop/electron 的官方模块；
// 不加载 bridge/src，不访问账户、网络、模型或终端，也不在脚本中重写被测业务逻辑。
//
// 样本来源：
// - apps/desktop/src/app/session/session-state-cache.test.ts：LRU 计数与所有权清理、
//   字节容量、增量称重、工具载荷、大数组近似称重、引用/忙碌/等待/需输入保护、
//   未保存草稿与 pending 消息、#95189 权威存活探针（断线孤儿快照清理/记录消失/无探针）。
// - apps/desktop/electron/prepared-submissions.test.ts 与同一文件中的 preparedJournal：
//   已确认写入跨重开与 origin 隔离、删除，以及损坏日志原字节隔离后恢复发送；
//   CAS（create-if-absent/compare-and-set/compare-and-delete）按 compareAndSet 契约补录，
//   并覆盖跨实例重开与非法 JSON 类型隔离。
//
// 运行：node scripts/record-recovery.mjs <绝对路径 apps/desktop/src> [--write]
// 默认只校验 bridge/test/recovery-golden.json；--write 才显式更新基线。
import { build } from 'esbuild'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const args = process.argv.slice(2)
const srcArg = args.find(arg => !arg.startsWith('--'))
const write = args.includes('--write')

if (!srcArg || !path.isAbsolute(srcArg)) {
  throw new Error('参数：上游 apps/desktop/src 的绝对路径 [--write]')
}

const srcRoot = path.resolve(srcArg)
const desktopRoot = path.dirname(srcRoot)
const electronRoot = path.join(desktopRoot, 'electron')
const sessionCacheFile = path.join(srcRoot, 'app/session/session-state-cache.ts')
const preparedSubmissionsFile = path.join(electronRoot, 'prepared-submissions.ts')

for (const file of [sessionCacheFile, preparedSubmissionsFile, path.join(electronRoot, 'hardening.ts')]) {
  if (!fs.existsSync(file)) throw new Error(`缺少上游文件：${file}`)
}

// Node 24 直接加载原版 TypeScript 源码（仅含类型导入，运行时擦除即可）。
const { SessionStateCache, DEFAULT_WARM_SESSION_TRANSCRIPT_COUNT, DEFAULT_WARM_SESSION_TRANSCRIPT_BYTES } =
  await import(pathToFileURL(sessionCacheFile).href)

// 官方 prepared-submissions.ts 导入 electron，且其 hardening.ts 依赖 UI/共享文案模块。
// 只用 esbuild 把这些宿主导入解析成空壳；writeSecretFileAtomic / preparedJournal 仍取官方源码。
const preparedModule = await loadPreparedSubmissions(electronRoot)

async function loadPreparedSubmissions(root) {
  const stubs = {
    electron: `
      export const app = {};
      export const ipcMain = { handle() { throw new Error('electron IPC unavailable in recording'); } };
      export default { app, ipcMain };
    `,
    'data-url-read-max': `
      export const DATA_URL_READ_DEFAULT_MAX_MB = 1;
      export const DATA_URL_READ_MIN_MAX_MB = 1;
      export const DATA_URL_READ_MAX_MAX_MB = 64;
      export const clampDataUrlReadMaxMb = value => value;
    `,
    'window-chrome': `
      export const portalShellPreferred = () => false;
    `,
  }

  const result = await build({
    entryPoints: [path.join(root, 'prepared-submissions.ts')],
    absWorkingDir: root,
    bundle: true,
    write: false,
    platform: 'node',
    format: 'esm',
    target: 'node24',
    sourcemap: false,
    legalComments: 'none',
    logLevel: 'silent',
    plugins: [{
      name: 'desktop-host-stubs',
      setup(plugin) {
        plugin.onResolve({ filter: /^electron$/ }, () => ({ path: 'electron', namespace: 'stub' }))
        plugin.onResolve({ filter: /(^|\/)shared\/src\/data-url-read-max$/ }, () => ({ path: 'data-url-read-max', namespace: 'stub' }))
        plugin.onResolve({ filter: /(^|\/)window-chrome$/ }, () => ({ path: 'window-chrome', namespace: 'stub' }))
        plugin.onLoad({ filter: /.*/, namespace: 'stub' }, args => ({ contents: stubs[args.path], loader: 'js' }))
      },
    }],
  })

  const code = result.outputFiles[0].text
  const url = `data:text/javascript;base64,${Buffer.from(code).toString('base64')}`
  return import(url)
}

// 模拟官方测试的合成会话状态。SessionStateCache 只读取这些字段；消息形状与官方
// transcript/settled 夹具一致（user 文本 + assistant 回复）。
function transcript(id, text = id) {
  return [
    { id: `${id}-user`, role: 'user', parts: [{ type: 'text', text }] },
    { id: `${id}-assistant`, role: 'assistant', parts: [{ type: 'text', text: `reply ${text}` }] },
  ]
}

function settled(storedSessionId, text = storedSessionId, extra = {}) {
  return {
    storedSessionId,
    messages: transcript(storedSessionId, text),
    busy: false,
    awaitingResponse: false,
    needsInput: false,
    ...extra,
  }
}

const sortedKeys = cache => [...cache.keys()].sort()

function recordSessionStateCache() {
  const cases = []
  const add = (id, source, input, run) => cases.push({ id, source, input, output: run() })

  // session-state-cache.test.ts:27-65，LRU 计数淘汰与 storedSessionId 反向所有权原子清理。
  add(
    'eviction-lru-count-and-owner-cleanup',
    'apps/desktop/src/app/session/session-state-cache.test.ts:27-65',
    {
      limits: { maxBytes: 'Infinity', maxCount: 2 },
      initialSets: ['a', 'b', 'c'].map(id => ({ runtimeId: `runtime-${id}`, storedSessionId: `stored-${id}` })),
      readBeforeFirstPrune: 'runtime-a',
      ownerRecycle: { storedSessionId: 'stored-a', runtimeId: 'runtime-new-owner' },
      laterSet: { runtimeId: 'runtime-d', storedSessionId: 'stored-d' },
    },
    () => {
      const owners = new Map()
      const evicted = []
      const cache = new SessionStateCache(
        {
          isReferenced: () => false,
          onEvict: (runtimeId, state) => {
            if (state.storedSessionId && owners.get(state.storedSessionId) === runtimeId) {
              owners.delete(state.storedSessionId)
            }
            evicted.push(runtimeId)
          },
        },
        { maxBytes: Number.POSITIVE_INFINITY, maxCount: 2 },
      )

      for (const id of ['a', 'b', 'c']) {
        owners.set(`stored-${id}`, `runtime-${id}`)
        cache.set(`runtime-${id}`, settled(`stored-${id}`))
      }

      cache.get('runtime-a')
      cache.prune()
      const afterFirstPrune = {
        keys: sortedKeys(cache),
        evicted: [...evicted],
        owners: Object.fromEntries([...owners.entries()].sort()),
      }

      owners.set('stored-a', 'runtime-new-owner')
      cache.set('runtime-d', settled('stored-d'))
      owners.set('stored-d', 'runtime-d')
      cache.prune()

      return {
        afterFirstPrune,
        afterRecycleAndSecondPrune: {
          keys: sortedKeys(cache),
          evicted: [...evicted],
          owners: Object.fromEntries([...owners.entries()].sort()),
        },
      }
    },
  )

  // session-state-cache.test.ts:67-81，字节上限独立触发淘汰。
  add(
    'eviction-byte-capacity',
    'apps/desktop/src/app/session/session-state-cache.test.ts:67-81',
    {
      limits: { maxBytes: 600, maxCount: 10 },
      sets: [
        { runtimeId: 'small', storedSessionId: 'small', text: 'x' },
        { runtimeId: 'large', storedSessionId: 'large', text: 'x'.repeat(500) },
      ],
    },
    () => {
      const evicted = []
      const cache = new SessionStateCache(
        { isReferenced: () => false, onEvict: runtimeId => evicted.push(runtimeId) },
        { maxBytes: 600, maxCount: 10 },
      )
      cache.set('small', settled('small', 'x'))
      cache.set('large', settled('large', 'x'.repeat(500)))
      cache.prune()
      return { evicted, keys: sortedKeys(cache), size: cache.size }
    },
  )

  // session-state-cache.test.ts:83-121，不序列化称重，只称新增消息（复用消息身份）。
  add(
    'weigh-incremental-without-serializing',
    'apps/desktop/src/app/session/session-state-cache.test.ts:83-121',
    {
      limits: 'defaults',
      runtimeId: 'runtime-a',
      storedSessionId: 'stored-a',
      firstMessages: transcript('a'),
      appendedMessages: transcript('b'),
      note: '前两条消息的 parts 用可枚举 getter 计数访问；JSON.stringify 计数应保持为 0',
    },
    () => {
      let partsReads = 0
      let stringifyCalls = 0
      const counted = message => {
        const { parts, ...rest } = message
        return Object.defineProperty({ ...rest }, 'parts', {
          enumerable: true,
          get: () => {
            partsReads += 1
            return parts
          },
        })
      }
      const first = transcript('a').map(counted)
      const cache = new SessionStateCache({ isReferenced: () => false, onEvict: () => undefined })
      const originalStringify = JSON.stringify
      JSON.stringify = (...stringifyArgs) => {
        stringifyCalls += 1
        return originalStringify(...stringifyArgs)
      }
      try {
        cache.set('runtime-a', { ...settled('stored-a'), messages: first })
        cache.prune()
        const readsAfterFirstWeigh = partsReads
        cache.set('runtime-a', { ...settled('stored-a'), messages: [...first, ...transcript('b')] })
        cache.prune()
        return { readsAfterFirstWeigh, readsAfterGrowth: partsReads, stringifyCalls }
      } finally {
        JSON.stringify = originalStringify
      }
    },
  )

  // session-state-cache.test.ts:123-152，工具参数与嵌套结果计入字节上限。
  const toolHeavy = [
    {
      id: 'tool-assistant',
      role: 'assistant',
      parts: [
        {
          type: 'tool-call',
          toolCallId: 'call-1',
          toolName: 'terminal',
          args: { command: 'x'.repeat(400) },
          argsText: '{}',
          result: { output: ['y'.repeat(400), { nested: 'z'.repeat(400) }] },
        },
      ],
    },
  ]
  add(
    'weigh-tool-payloads',
    'apps/desktop/src/app/session/session-state-cache.test.ts:123-152',
    {
      limits: { maxBytes: 2000, maxCount: 10 },
      runtimeId: 'tool-heavy',
      storedSessionId: 'tool-heavy',
      messages: toolHeavy,
    },
    () => {
      const evicted = []
      const cache = new SessionStateCache(
        { isReferenced: () => false, onEvict: runtimeId => evicted.push(runtimeId) },
        { maxBytes: 2000, maxCount: 10 },
      )
      cache.set('tool-heavy', { ...settled('tool-heavy'), messages: toolHeavy })
      cache.prune()
      return { evicted, keys: sortedKeys(cache), size: cache.size }
    },
  )

  // session-state-cache.test.ts:154-194，大数组工具输出的称重与 JSON 序列化大小相差两倍以内。
  const weightCases = [
    { label: 'empty strings', make: () => Array.from({ length: 100_000 }, () => '') },
    { label: 'short strings', make: () => Array.from({ length: 100_000 }, (_, index) => (index % 2 ? 'ok' : '')) },
    {
      label: 'short strings beside long text',
      make: () => [...Array.from({ length: 50_000 }, () => 'ok'), 'x'.repeat(200_000)],
    },
  ]
  const weightSpecs = {
    'empty strings': { length: 100000, pattern: 'all empty strings' },
    'short strings': { length: 100000, pattern: 'index % 2 ? "ok" : ""' },
    'short strings beside long text': { prefix: { length: 50000, value: 'ok' }, suffix: { length: 200000, value: 'x' } },
  }
  const weightInputs = weightCases.map(({ label }) => ({ label, ...weightSpecs[label] }))
  add(
    'weigh-large-tool-output-within-factor-two',
    'apps/desktop/src/app/session/session-state-cache.test.ts:154-194',
    { limitsTested: 'serializedBytes / 2 evicts (1), serializedBytes * 2 keeps (0)', cases: weightInputs },
    () => weightCases.map(({ label, make }) => {
      const messages = [
        {
          id: 'tool-assistant',
          role: 'assistant',
          parts: [
            {
              type: 'tool-call',
              toolCallId: 'call-1',
              toolName: 'terminal',
              args: {},
              argsText: '{}',
              result: { output: make() },
            },
          ],
        },
      ]
      const serializedBytes = JSON.stringify(messages).length * 2
      const evictionsAt = maxBytes => {
        let evictions = 0
        const cache = new SessionStateCache(
          { isReferenced: () => false, onEvict: () => (evictions += 1) },
          { maxBytes, maxCount: 10 },
        )
        cache.set('tool-heavy', { ...settled('tool-heavy'), messages })
        cache.prune()
        return evictions
      }
      return {
        label,
        serializedBytes,
        evictionsAtHalf: evictionsAt(serializedBytes / 2),
        evictionsAtDouble: evictionsAt(serializedBytes * 2),
      }
    }),
  )

  // session-state-cache.test.ts:196-216，引用/忙碌/等待/需输入状态永不淘汰。
  const protectedCases = [
    { label: 'referenced (active/tiled)', decorate: state => state, referenced: true },
    { label: 'busy', decorate: state => ({ ...state, busy: true }), referenced: false },
    { label: 'awaiting', decorate: state => ({ ...state, awaitingResponse: true }), referenced: false },
    { label: 'needs input', decorate: state => ({ ...state, needsInput: true }), referenced: false },
  ]
  add(
    'protected-referenced-busy-awaiting-needs-input',
    'apps/desktop/src/app/session/session-state-cache.test.ts:196-216',
    {
      limits: { maxBytes: 0, maxCount: 0 },
      cases: protectedCases.map(({ label, referenced, decorate }) => {
        const state = decorate(settled('protected'))
        return {
          label,
          referenced,
          storedSessionId: state.storedSessionId,
          flags: {
            busy: Boolean(state.busy),
            awaitingResponse: Boolean(state.awaitingResponse),
            needsInput: Boolean(state.needsInput),
          },
        }
      }),
    },
    () => protectedCases.map(({ label, decorate, referenced }) => {
      const protectedState = decorate(settled('protected'))
      const cache = new SessionStateCache(
        {
          isReferenced: runtimeId => referenced && runtimeId === 'protected',
          onEvict: () => undefined,
        },
        { maxBytes: 0, maxCount: 0 },
      )
      cache.set('protected', protectedState)
      cache.prune()
      return { label, retained: cache.get('protected') === protectedState, keys: sortedKeys(cache) }
    }),
  )

  // session-state-cache.test.ts:218-234，未保存草稿（无 storedSessionId）与 pending 消息不入淘汰池。
  const draftState = {
    storedSessionId: null,
    messages: transcript('draft'),
    busy: false,
    awaitingResponse: false,
    needsInput: false,
  }
  const pendingState = settled('pending')
  pendingState.messages = [{ id: 'pending-assistant', role: 'assistant', parts: [], pending: true }]
  add(
    'drafts-and-pending-messages-stay-put',
    'apps/desktop/src/app/session/session-state-cache.test.ts:218-234',
    {
      limits: { maxBytes: 0, maxCount: 0 },
      entries: [
        { runtimeId: 'draft', storedSessionId: null, messages: draftState.messages },
        { runtimeId: 'pending', storedSessionId: 'pending', messages: pendingState.messages },
      ],
    },
    () => {
      const cache = new SessionStateCache(
        { isReferenced: () => false, onEvict: () => undefined },
        { maxBytes: 0, maxCount: 0 },
      )
      cache.set('draft', draftState)
      cache.set('pending', pendingState)
      cache.prune()
      return { keys: sortedKeys(cache), hasDraft: cache.has('draft'), hasPending: cache.has('pending') }
    },
  )

  // session-state-cache.test.ts:246-286，#95189 断线重连：权威记录结算后孤儿快照可淘汰。
  const authorityCases = [
    { label: 'busy', decorate: state => ({ ...state, busy: true }) },
    { label: 'awaiting', decorate: state => ({ ...state, awaitingResponse: true }) },
  ]
  add(
    'authority-probe-evicts-orphaned-after-settle',
    'apps/desktop/src/app/session/session-state-cache.test.ts:246-286',
    {
      limits: { maxBytes: 0, maxCount: 0 },
      cases: authorityCases.map(({ label, decorate }) => {
        const orphaned = decorate(settled('orphaned'))
        return {
          label,
          runtimeId: 'orphaned',
          storedSessionId: 'orphaned',
          initialState: {
            busy: Boolean(orphaned.busy),
            awaitingResponse: Boolean(orphaned.awaitingResponse),
          },
          authoritativeSnapshots: [
            { busy: Boolean(orphaned.busy), awaitingResponse: Boolean(orphaned.awaitingResponse) },
            { busy: false, awaitingResponse: false },
          ],
        }
      }),
    },
    () => authorityCases.map(({ label, decorate }) => {
      const evicted = []
      const authority = new Map()
      const cache = new SessionStateCache(
        {
          isReferenced: () => false,
          onEvict: runtimeId => evicted.push(runtimeId),
          isAuthoritativelyActive: runtimeId => {
            const live = authority.get(runtimeId)
            return Boolean(live && (live.busy || live.awaitingResponse))
          },
        },
        { maxBytes: 0, maxCount: 0 },
      )
      const orphaned = decorate(settled('orphaned'))
      authority.set('orphaned', orphaned)
      cache.set('orphaned', orphaned)
      cache.prune()
      const midTurnRetained = cache.get('orphaned') === orphaned

      authority.set('orphaned', { ...orphaned, busy: false, awaitingResponse: false })
      cache.prune()
      return {
        label,
        midTurnRetained,
        afterSettleRetained: cache.has('orphaned'),
        evicted: [...evicted],
        keys: sortedKeys(cache),
      }
    }),
  )

  // session-state-cache.test.ts:288-305，权威记录整体消失（软网关切换清理）后淘汰在途快照。
  add(
    'authority-probe-evicts-dropped-record',
    'apps/desktop/src/app/session/session-state-cache.test.ts:288-305',
    {
      limits: { maxBytes: 0, maxCount: 0 },
      runtimeId: 'working',
      storedSessionId: 'working',
      busy: true,
      authoritativeSequence: ['working busy', 'record dropped'],
    },
    () => {
      const evicted = []
      const authority = new Map()
      const cache = new SessionStateCache(
        {
          isReferenced: () => false,
          onEvict: runtimeId => evicted.push(runtimeId),
          isAuthoritativelyActive: runtimeId => {
            const live = authority.get(runtimeId)
            return Boolean(live && (live.busy || live.awaitingResponse))
          },
        },
        { maxBytes: 0, maxCount: 0 },
      )
      const working = { ...settled('working'), busy: true }
      authority.set('working', working)
      cache.set('working', working)
      cache.prune()
      const beforeDropRetained = cache.has('working')

      authority.clear()
      cache.prune()
      return {
        beforeDropRetained,
        afterDropRetained: cache.has('working'),
        evicted: [...evicted],
        keys: sortedKeys(cache),
      }
    },
  )

  // session-state-cache.test.ts:307-325，未接权威探针时忙碌/等待快照保持旧保护。
  add(
    'legacy-no-probe-keeps-busy-awaiting',
    'apps/desktop/src/app/session/session-state-cache.test.ts:307-325',
    {
      limits: { maxBytes: 0, maxCount: 0 },
      isAuthoritativelyActive: 'not wired',
      authoritativeSettled: { busy: false, awaitingResponse: false },
      cases: authorityCases.map(({ label, decorate }) => {
        const working = decorate(settled('working'))
        return {
          label,
          storedSessionId: 'working',
          busy: Boolean(working.busy),
          awaitingResponse: Boolean(working.awaitingResponse),
        }
      }),
    },
    () => authorityCases.map(({ label, decorate }) => {
      const working = decorate(settled('working'))
      const cache = new SessionStateCache(
        { isReferenced: () => false, onEvict: () => undefined },
        { maxBytes: 0, maxCount: 0 },
      )
      cache.set('working', working)
      cache.prune()
      return { label, retained: cache.get('working') === working, keys: sortedKeys(cache) }
    }),
  )

  return {
    constants: {
      input: { source: 'exported defaults of session-state-cache.ts' },
      output: {
        defaultWarmSessionTranscriptCount: DEFAULT_WARM_SESSION_TRANSCRIPT_COUNT,
        defaultWarmSessionTranscriptBytes: DEFAULT_WARM_SESSION_TRANSCRIPT_BYTES,
      },
    },
    cases,
  }
}

function captureWarnings(run) {
  const warnings = []
  const original = console.warn
  console.warn = (...parts) => warnings.push(parts.map(String).join(' '))
  try {
    const result = run()
    return { result, warnings }
  } finally {
    console.warn = original
  }
}

function normalizeJournalNames(dir) {
  return fs.readdirSync(dir)
    .map(name => name.replace(/\.corrupt-\d+$/, '.corrupt-<timestamp>'))
    .sort()
}

function withTempDir(run) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hgo-recovery-'))
  try {
    return run(dir)
  } finally {
    fs.rmSync(dir, { recursive: true, force: true })
  }
}

function recordPreparedSubmissions(preparedJournal) {
  const cases = []

  // prepared-submissions.test.ts:9-25，确认写入跨重开保留精确载荷，origin 隔离，删除生效。
  const origin = 'http://localhost:5174'
  const otherOrigin = 'http://other:5174'
  const compositeKey = JSON.stringify(['remote', 'profile-a', 'stored-a'])
  const officialEntry = {
    id: 'id-a',
    text: 'Ω 👩🏽‍💻 e\u0301\n  []',
    attachments: [{ id: 'asset', path: '/tmp/Ω' }],
    params: { session_id: 'live-a' },
  }
  cases.push({
    id: 'acknowledged-reopen-delete-origin-isolation',
    source: 'apps/desktop/electron/prepared-submissions.test.ts:9-25',
    input: {
      origin,
      otherOrigin,
      initialUpdates: [
        { key: compositeKey, entry: officialEntry },
        { key: 'other-profile', entry: { id: 'id-b' } },
      ],
      delete: { key: compositeKey, entry: null },
    },
    output: withTempDir(dir => {
      preparedJournal(dir, origin).update(compositeKey, officialEntry)
      preparedJournal(dir, origin).update('other-profile', { id: 'id-b' })
      const journalNamesAfterUpdate = normalizeJournalNames(dir)
      const reopened = preparedJournal(dir, origin)
      const reopenedRead = reopened.read()
      const otherOriginRead = preparedJournal(dir, otherOrigin).read()
      reopened.update(compositeKey, null)
      const afterDeleteRead = preparedJournal(dir, origin).read()
      const reopenedAgainRead = preparedJournal(dir, origin).read()
      return {
        journalNamesAfterUpdate,
        reopenedRead,
        otherOriginRead,
        afterDeleteRead,
        reopenedAgainRead,
        journalNamesAfterDelete: normalizeJournalNames(dir),
      }
    }),
  })

  // prepared-submissions.ts:56-67 的 compareAndSet 契约（官方测试未单列 CAS），
  // 用真实文件和多个 preparedJournal 实例覆盖：create-if-absent、比较失败、
  // 替换、跨重开/旧实例读盘、compare-and-delete、缺失键比较。
  const casKey = compositeKey
  const entryA = { id: 'id-a', text: 'first', attachments: [], params: { session_id: 'live-a' } }
  const entryB = { id: 'id-b', text: 'second', attachments: [{ id: 'asset' }], params: { session_id: 'live-b' } }
  const entryC = { id: 'id-c', text: 'third' }
  const casOperations = [
    { journal: 'first', op: 'read' },
    { journal: 'first', op: 'compareAndSet', key: casKey, expected: null, entry: entryA },
    { journal: 'first', op: 'read' },
    { journal: 'reopened', op: 'read' },
    { journal: 'reopened', op: 'compareAndSet', key: casKey, expected: null, entry: entryC },
    { journal: 'reopened', op: 'read' },
    { journal: 'reopened', op: 'compareAndSet', key: casKey, expected: entryA, entry: entryB },
    { journal: 'first', op: 'read' },
    { journal: 'first', op: 'compareAndSet', key: casKey, expected: entryA, entry: null },
    { journal: 'reopenedAgain', op: 'compareAndSet', key: casKey, expected: entryB, entry: null },
    { journal: 'reopenedAgain', op: 'read' },
    { journal: 'reopenedAgain', op: 'compareAndSet', key: 'missing', expected: { id: 'absent' }, entry: entryC },
    { journal: 'reopenedAgain', op: 'read' },
  ]
  cases.push({
    id: 'compare-and-set-across-reopen',
    source: 'apps/desktop/electron/prepared-submissions.ts:56-67 compareAndSet contract',
    input: { origin, operations: casOperations },
    output: withTempDir(dir => {
      const journals = {}
      const journal = name => journals[name] ?? (journals[name] = preparedJournal(dir, origin))
      const results = casOperations.map(operation => {
        const current = journal(operation.journal)
        if (operation.op === 'read') return current.read()
        return current.compareAndSet(operation.key, operation.expected, operation.entry)
      })
      return { results, journalNames: normalizeJournalNames(dir) }
    }),
  })

  // prepared-submissions.test.ts:27-44，损坏日志原字节隔离且可继续发送；
  // 另补录同一 read 分支对数组/空值/标量 JSON 的隔离。
  const corruptVariants = [
    { label: 'torn JSON', raw: '{"kept":{"id":"id-' },
    { label: 'JSON array', raw: '[]' },
    { label: 'JSON null', raw: 'null' },
    { label: 'JSON string', raw: '"not-an-object"' },
  ]
  cases.push({
    id: 'corrupt-journal-quarantine',
    source: 'apps/desktop/electron/prepared-submissions.test.ts:27-44 + non-object JSON read branch',
    input: {
      origin,
      initialUpdate: { key: 'kept', entry: { id: 'id-a' } },
      corruptRawVariants: corruptVariants,
      recoveryUpdate: { key: 'next', entry: { id: 'id-b' } },
    },
    output: corruptVariants.map(({ label, raw }) => withTempDir(dir => {
      preparedJournal(dir, origin).update('kept', { id: 'id-a' })
      const [file] = fs.readdirSync(dir).map(name => path.join(dir, name))
      fs.writeFileSync(file, raw)
      const { result: readResult, warnings } = captureWarnings(() => preparedJournal(dir, origin).read())
      const recoveryJournal = preparedJournal(dir, origin)
      recoveryJournal.update('next', { id: 'id-b' })
      const afterRecoveryRead = preparedJournal(dir, origin).read()
      const journalFileNames = normalizeJournalNames(dir)
      const quarantined = fs.readdirSync(dir)
        .filter(name => name.includes('.corrupt-'))
        .map(name => ({
          name: name.replace(/\.corrupt-\d+$/, '.corrupt-<timestamp>'),
          content: fs.readFileSync(path.join(dir, name), 'utf8'),
        }))
        .sort((a, b) => a.name.localeCompare(b.name))
      return {
        label,
        readResult,
        warnings,
        afterRecoveryRead,
        journalFileNames,
        quarantined,
      }
    })),
  })

  return { cases }
}

const golden = {
  source: {
    repository: 'NousResearch/hermes-agent',
    commit: UPSTREAM_COMMIT,
    license: 'MIT',
    modules: [
      'apps/desktop/src/app/session/session-state-cache.ts',
      'apps/desktop/electron/prepared-submissions.ts',
      'apps/desktop/electron/hardening.ts',
    ],
    officialTests: [
      'apps/desktop/src/app/session/session-state-cache.test.ts',
      'apps/desktop/electron/prepared-submissions.test.ts',
    ],
  },
  sessionStateCache: recordSessionStateCache(),
  preparedSubmissions: recordPreparedSubmissions(preparedModule.preparedJournal),
}

const output = JSON.stringify(golden, null, 2) + '\n'
const goldenFile = fileURLToPath(new URL('../test/recovery-golden.json', import.meta.url))

if (write) {
  fs.writeFileSync(goldenFile, output)
} else if (fs.readFileSync(goldenFile, 'utf8') !== output) {
  throw new Error('官方恢复录制结果与锁定数据不符；确认差异后使用 --write 更新基线')
}

console.log(
  `会话缓存样本 ${golden.sessionStateCache.cases.length}，` +
  `已准备提交样本 ${golden.preparedSubmissions.cases.length} → ${path.relative(process.cwd(), goldenFile)}`,
)
