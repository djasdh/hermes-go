#!/usr/bin/env node
// 官方流式/工具/文本合并样本录制（黑盒）：
//   node scripts/record-stream.mjs <上游 apps/desktop/src 绝对路径> [--write]
// 默认只校验 bridge/test/stream-golden.json；--write 重建基线。
//
// 只读取锁定版 Hermes Desktop 446e305fe5508432c6980f06e43d92dab74d0ba0 的官方源码，
// 用现有 esbuild 直接打包并执行其中的真实函数；不加载 bridge/src，不手写模拟业务。
// 上游源码里的浏览器/界面依赖在打包时标记为无副作用并被 tree-shake（不提供假实现）。
//
// 样本来源（均为同版官方合成测试场景）：
// - receipt-user-rows.ts：
//   app/chat/transcript-receipt-turns.test.ts、transcript-receipt-turns.local-rows.test.ts、
//   app/session/hooks/switch-back-receipt-race.test.tsx、
//   app/session/hooks/use-message-stream/completion-boundaries.test.tsx。
// - pending-turn-identity.ts：
//   app/session/hooks/use-session-actions/utils.test.ts、
//   app/chat/transcript-fold-identity.test.ts、transcript-backfill.long-turn-settle.test.ts。
// - turn-end-report.ts：app/session/hooks/use-message-stream/late-turn-end-report.test.tsx。
// - 工具合并（lib/chat-messages/tool-parts.ts）：
//   lib/chat-messages.test.ts、lib/chat-messages/tool-result-preservation.test.ts、
//   lib/chat-messages/competing-contracts.test.ts、lib/chat-messages/d1-consumers.test.ts、
//   app/session/hooks/use-message-stream/redelivered-tool-events.test.tsx、
//   late-tool-events.test.tsx、app/chat/transcript-backfill.truncated-turn.test.ts。
// - 文本/回执折叠（lib/chat-messages/parts.ts、response-parts.ts、collapse-duplicate-final.ts）：
//   lib/chat-messages.test.ts、lib/chat-messages.interim-preservation.test.ts、
//   lib/chat-messages/parts.test.ts、app/session/hooks/use-prompt-actions/rewind.test.ts、
//   app/session/hooks/use-message-stream/interim-redelivery-duplicate.test.tsx、
//   duplicate-completion.test.tsx、response-occurrences.test.tsx。
import { existsSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { build } from 'esbuild'

const here = path.dirname(fileURLToPath(import.meta.url))
const args = process.argv.slice(2)
const flags = args.filter(arg => arg.startsWith('--'))
const positional = args.filter(arg => !arg.startsWith('--'))
const write = process.argv.includes('--write')

if (positional.length !== 1 || flags.some(flag => flag !== '--write')) {
  throw new Error('用法：node scripts/record-stream.mjs <绝对路径 apps/desktop/src> [--write]')
}
if (!path.isAbsolute(positional[0])) {
  throw new Error('上游 apps/desktop/src 路径必须是绝对路径')
}
const srcRoot = path.resolve(positional[0])
if (!existsSync(srcRoot) || !statSync(srcRoot).isDirectory()) {
  throw new Error(`上游源码目录不存在：${srcRoot}`)
}

function resolveSource(base) {
  for (const suffix of ['', '.ts', '.tsx', '.js', '.mjs', '.json', '/index.ts', '/index.tsx']) {
    const candidate = base + suffix
    if (existsSync(candidate) && statSync(candidate).isFile()) return candidate
  }
  return undefined
}

// 只做模块解析：@/ 指向官方源码，@hermes/shared 指向仓库同版只读副本；
// 其余未安装的浏览器依赖标记为无副作用外部模块，随后由 esbuild 摇掉。
const upstreamPlugin = {
  name: 'hermes-stream-upstream',
  setup(pluginBuild) {
    const sharedRoot = path.resolve(here, '../../third_party/hermes-shared/src')

    pluginBuild.onResolve({ filter: /^@\// }, resolveArgs => {
      const resolved = resolveSource(path.join(srcRoot, resolveArgs.path.slice(2)))
      return resolved
        ? { path: resolved, sideEffects: false }
        : { errors: [{ text: `无法解析上游模块：${resolveArgs.path}` }] }
    })

    pluginBuild.onResolve({ filter: /^\.\.?\// }, resolveArgs => {
      const resolved = resolveSource(path.resolve(resolveArgs.resolveDir, resolveArgs.path))
      return resolved ? { path: resolved, sideEffects: false } : undefined
    })

    pluginBuild.onResolve({ filter: /^@hermes\/shared$/ }, () => ({
      path: path.join(sharedRoot, 'index.ts'),
      sideEffects: false,
    }))

    pluginBuild.onResolve({ filter: /^@hermes\/shared\/.+/ }, resolveArgs => ({
      path: path.join(sharedRoot, `${resolveArgs.path.slice('@hermes/shared/'.length)}.ts`),
      sideEffects: false,
    }))

    pluginBuild.onResolve({ filter: /^[^./]/ }, resolveArgs => {
      if (resolveArgs.path.startsWith('@/') || resolveArgs.path.startsWith('@hermes/shared')) return undefined
      return { path: resolveArgs.path, external: true, sideEffects: false }
    })
  },
}

const entry = `
export * as receipt from './app/session/hooks/use-message-stream/receipt-user-rows'
export * as identity from './app/session/hooks/use-session-actions/pending-turn-identity'
export * as turnEnd from './app/session/hooks/use-message-stream/gateway-event/turn-end-report'
export * as parts from './lib/chat-messages/parts'
export * as tools from './lib/chat-messages/tool-parts'
export * as response from './app/session/hooks/use-message-stream/response-parts'
export * as collapse from './app/session/hooks/use-message-stream/collapse-duplicate-final'
`

const tempDir = mkdtempSync(path.join(os.tmpdir(), 'hermes-stream-'))
const outfile = path.join(tempDir, 'upstream-stream.mjs')
let upstream
try {
  await build({
    stdin: { contents: entry, resolveDir: srcRoot, sourcefile: 'record-stream-entry.ts', loader: 'ts' },
    outfile,
    bundle: true,
    platform: 'node',
    format: 'esm',
    target: 'node24',
    sourcemap: false,
    legalComments: 'none',
    logLevel: 'silent',
    plugins: [upstreamPlugin],
  })
  upstream = await import(pathToFileURL(outfile).href)
} finally {
  rmSync(tempDir, { recursive: true, force: true })
}

const { receipt: r, identity: id, turnEnd: te, parts: p, tools: tool, response: resp, collapse: col } = upstream

const at = n => 1_000 + n
const msg = (messageId, role, text, extra = {}) => ({
  id: messageId,
  role,
  parts: [{ type: 'text', text }],
  ...extra,
})
const toolCallPart = toolCallId => ({
  type: 'tool-call',
  toolCallId,
  toolName: 'read_file',
  args: {},
  argsText: '{}',
})
const withNow = (now, fn) => {
  const realNow = Date.now
  Date.now = () => now
  try {
    return fn()
  } finally {
    Date.now = realNow
  }
}

// ── receipt-user-rows.ts ────────────────────────────────────────────────────
// 多条用户行（prompt + steer）、锚定/非锚定配对、重复幂等、冲突回滚。
const steeredReceipt = {
  row_ids: [71, 72, 73, 74],
  user_row_id: 71,
  user_row_ids: [71, 73],
  final_assistant_row_id: 74,
  complete: false,
  submission_id: 'sub-1',
}
const localRowsReceipt = {
  row_ids: [13, 14, 15, 16, 17],
  complete: false,
  user_row_ids: [13, 16],
  submission_id: 'sub-steer',
}
const switchBackReceipt = {
  row_ids: [3, 4],
  complete: true,
  user_row_id: 3,
  user_row_ids: [3],
  final_assistant_row_id: 4,
  submission_id: 'sub-b',
}
const olderTurnPair = [
  msg('older-user', 'user', 'Older prompt.', { rowId: 10 }),
  msg('older-assistant', 'assistant', 'Older answer.', { rowId: 11 }),
]
const receiptSamples = {
  isRowId: (() => {
    const values = [1, '1', 0, -1, 1.5, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, null]
    return {
      values,
      results: values.map(value => r.isRowId(value)),
      undefinedResult: r.isRowId(undefined),
    }
  })(),
  receiptUserRowIds: [
    {
      label: 'steered incomplete receipt lists prompt + steer rows (transcript-receipt-turns.test.ts)',
      input: steeredReceipt,
      output: r.receiptUserRowIds(steeredReceipt),
    },
    {
      label: 'local-rows steered receipt (transcript-receipt-turns.local-rows.test.ts)',
      input: localRowsReceipt,
      output: r.receiptUserRowIds(localRowsReceipt),
    },
    {
      label: 'single complete receipt with user_row_id (switch-back-receipt-race.test.tsx)',
      input: switchBackReceipt,
      output: r.receiptUserRowIds(switchBackReceipt),
    },
    {
      label: 'no listed rows falls back only when complete vouches for the prompt',
      input: { row_ids: [71, 72], complete: true, user_row_id: 71 },
      output: r.receiptUserRowIds({ row_ids: [71, 72], complete: true, user_row_id: 71 }),
    },
    {
      label: 'no listed rows and incomplete receipt names no user row',
      input: { row_ids: [71, 72], complete: false, user_row_id: 71 },
      output: r.receiptUserRowIds({ row_ids: [71, 72], complete: false, user_row_id: 71 }),
    },
    {
      label: 'mixed invalid listed ids fall back to complete user_row_id',
      input: { row_ids: [71, 72], complete: true, user_row_id: 71, user_row_ids: [71, 0] },
      output: r.receiptUserRowIds({ row_ids: [71, 72], complete: true, user_row_id: 71, user_row_ids: [71, 0] }),
    },
    {
      label: 'empty receipt has no user rows',
      input: { row_ids: [] },
      output: r.receiptUserRowIds({ row_ids: [] }),
    },
  ],
  isTurnUserBubble: [
    { input: msg('user-1', 'user', 'prompt'), output: r.isTurnUserBubble(msg('user-1', 'user', 'prompt')) },
    { input: msg('user-queued-1', 'user', 'next'), output: r.isTurnUserBubble(msg('user-queued-1', 'user', 'next')) },
    { input: msg('hidden-user', 'user', 'hidden', { hidden: true }), output: r.isTurnUserBubble(msg('hidden-user', 'user', 'hidden', { hidden: true })) },
    { input: msg('assistant-1', 'assistant', 'reply'), output: r.isTurnUserBubble(msg('assistant-1', 'assistant', 'reply')) },
  ],
  bindReceiptUserRows: [
    {
      label: 'anchored prompt + steer of incomplete multi-row receipt (completion-boundaries.test.tsx)',
      receipt: steeredReceipt,
      messages: [
        msg('user-sub-1', 'user', 'Give the answer.'),
        msg('assistant-stream-1', 'assistant', 'Partial'),
        msg('user-steer', 'user', 'change course'),
        msg('assistant-stream-2', 'assistant', 'Revised.'),
      ],
    },
    {
      label: 'unanchored viewer binds only when it shows exactly the receipt rows (completion-boundaries.test.tsx)',
      receipt: {
        row_ids: [71, 72],
        user_row_id: 71,
        user_row_ids: [71],
        final_assistant_row_id: 72,
        complete: true,
        submission_id: 'sent-from-another-window',
      },
      messages: [
        msg('earlier-user', 'user', 'Earlier.', { rowId: 60 }),
        msg('earlier-assistant', 'assistant', 'Before.', { rowId: 61 }),
        msg('user-peer', 'user', 'Give the answer.'),
      ],
    },
    {
      label: 'unanchored two-message steer receipt pairs positionally (transcript-receipt-turns.local-rows.test.ts)',
      receipt: localRowsReceipt,
      messages: [
        ...olderTurnPair,
        msg('user-someone', 'user', 'steered prompt'),
        msg('assistant-stream-1', 'assistant', 'live look'),
        msg('user-steer-2', 'user', 'change course'),
        msg('assistant-stream-2', 'assistant', 'steered answer', { rowId: 17, persistedTurn: localRowsReceipt }),
      ],
    },
    {
      label: 'unanchored count mismatch leaves every bubble untouched',
      receipt: localRowsReceipt,
      messages: [
        ...olderTurnPair,
        msg('user-someone', 'user', 'steered prompt'),
        msg('assistant-stream-1', 'assistant', 'live look'),
        msg('assistant-stream-2', 'assistant', 'steered answer', { rowId: 17, persistedTurn: localRowsReceipt }),
      ],
    },
    {
      label: 'anchored prompt still binds when a later steer bubble is absent',
      receipt: steeredReceipt,
      messages: [msg('user-sub-1', 'user', 'Give the answer.'), msg('assistant-stream-1', 'assistant', 'Partial')],
    },
    {
      label: 'queued and hidden user bubbles do not take receipt rows',
      receipt: steeredReceipt,
      messages: [
        msg('user-sub-1', 'user', 'Give the answer.'),
        msg('user-queued-followup', 'user', 'next'),
        msg('hidden-user', 'user', 'hidden', { hidden: true }),
        msg('user-steer-2', 'user', 'change course'),
      ],
    },
    {
      label: 'conflicting existing steer rowId aborts the whole pairing without partial writes',
      receipt: steeredReceipt,
      messages: [
        msg('user-sub-1', 'user', 'Give the answer.'),
        msg('user-steer-2', 'user', 'change course', { rowId: 88 }),
      ],
    },
    {
      label: 'already bound receipt is idempotent and returns the same array',
      receipt: steeredReceipt,
      messages: [
        msg('user-sub-1', 'user', 'Give the answer.', { rowId: 71 }),
        msg('user-steer-2', 'user', 'change course', { rowId: 73 }),
      ],
    },
    {
      label: 'null receipt returns the same array',
      receipt: null,
      messages: [msg('user-1', 'user', 'prompt')],
    },
  ].map(item => {
    const bound = r.bindReceiptUserRows(item.messages, item.receipt)
    return {
      label: item.label,
      receipt: item.receipt,
      messages: item.messages,
      output: bound,
      sameReference: bound === item.messages,
      rowIds: bound.map(message => message.rowId ?? null),
    }
  }),
}

// ── pending-turn-identity.ts ────────────────────────────────────────────────
const identitySamples = {
  transcriptRowIds: [
    {
      label: 'folded occurrence keeps rowId then sourceRowId (transcript-fold-identity.test.ts / utils.test.ts)',
      input: {
        id: 'stored-answer',
        role: 'assistant',
        rowId: 20,
        parts: [{ type: 'text', text: 'Completed.', sourceRowId: 30 }],
      },
    },
    {
      label: 'multiple source rows without rowId (transcript-fold-identity.test.ts)',
      input: {
        id: 'local',
        role: 'assistant',
        parts: [
          { type: 'text', text: 'Same words', sourceRowId: 4 },
          { type: 'text', text: 'Another reply', sourceRowId: 6 },
        ],
      },
    },
    {
      label: 'rowId only',
      input: { id: 'stored-user', role: 'user', rowId: 4, parts: [{ type: 'text', text: 'q' }] },
    },
  ].map(item => ({ ...item, output: id.transcriptRowIds(item.input) })),
  conflictingTranscriptIdentity: [
    {
      label: 'disjoint known identities conflict',
      local: { id: 'local', role: 'assistant', rowId: 20, parts: [] },
      authoritative: { id: 'stored', role: 'assistant', rowId: 30, parts: [] },
    },
    {
      label: 'same durable identity does not conflict',
      local: { id: 'local', role: 'assistant', rowId: 4, parts: [] },
      authoritative: { id: 'stored', role: 'assistant', rowId: 4, parts: [] },
    },
    {
      label: 'unknown local identity is eligible for legacy projection',
      local: { id: 'local', role: 'assistant', parts: [] },
      authoritative: { id: 'stored', role: 'assistant', rowId: 4, parts: [] },
    },
    {
      label: 'overlapping folded source rows do not conflict',
      local: { id: 'local', role: 'assistant', rowId: 4, parts: [{ type: 'text', text: 'x', sourceRowId: 6 }] },
      authoritative: { id: 'stored', role: 'assistant', rowId: 4, parts: [] },
    },
  ].map(item => ({ ...item, output: id.conflictingTranscriptIdentity(item.local, item.authoritative) })),
  persistedTurnsEquivalent: (() => {
    const a = {
      row_ids: [71, 72],
      complete: true,
      user_row_id: 71,
      user_row_ids: [71],
      final_assistant_row_id: 72,
      submission_id: 'sub-a',
    }
    const cases = [
      { label: 'same object reference', a, b: a },
      { label: 'both absent', a: undefined, b: undefined },
      { label: 'one absent', a, b: undefined },
      {
        label: 'equal receipt fields and ordered rows',
        a,
        b: { ...a },
      },
      {
        label: 'rows order matters',
        a,
        b: { ...a, row_ids: [72, 71] },
      },
      {
        label: 'complete flag matters',
        a,
        b: { ...a, complete: false },
      },
      {
        label: 'user_row_id matters',
        a,
        b: { ...a, user_row_id: 70 },
      },
      {
        label: 'final_assistant_row_id matters',
        a,
        b: { ...a, final_assistant_row_id: 73 },
      },
      {
        label: 'submission_id and user_row_ids are not compared',
        a,
        b: { ...a, submission_id: 'sub-b', user_row_ids: [71, 73] },
      },
    ]
    return cases.map(item => ({ ...item, output: id.persistedTurnsEquivalent(item.a, item.b) }))
  })(),
  acknowledgedTranscriptBoundary: (() => {
    const previousShifted = [
      msg('user-first', 'user', 'Original request', { timestamp: 1 }),
      msg('assistant-stream-first', 'assistant', 'Working.', { pending: false, timestamp: 2 }),
      msg('user-followup', 'user', 'Follow-up request', { timestamp: 3 }),
      msg('assistant-stream-final', 'assistant', 'Completed.', {
        pending: false,
        rowId: 30,
        durableComplete: true,
        timestamp: 4,
      }),
    ]
    const answer = msg('stored-answer', 'assistant', 'Completed.', { rowId: 30, timestamp: 5 })
    const folded = {
      ...answer,
      rowId: 20,
      parts: [{ ...p.textPart('Completed.'), sourceRowId: 30 }],
    }
    const cases = [
      {
        label: 'finds acknowledged boundary by durable row after page shift (utils.test.ts)',
        next: [answer],
        previous: previousShifted,
      },
      {
        label: 'folds via sourceRowId occurrence as well (utils.test.ts)',
        next: [folded],
        previous: previousShifted,
      },
      {
        label: 'skips pending live assistant and finds earlier committed prompt',
        next: [
          msg('stored-user', 'user', 'q', { rowId: 1 }),
          msg('stored-assistant', 'assistant', 'partial', { rowId: 2 }),
        ],
        previous: [
          msg('1-user', 'user', 'q', { rowId: 1 }),
          msg('2-assistant', 'assistant', 'partial', { rowId: 2, pending: true }),
        ],
      },
      {
        label: 'equal prose without identity is not an acknowledged boundary (transcript-fold-identity.test.ts)',
        next: [msg('stored', 'assistant', 'Same words')],
        previous: [msg('local', 'assistant', 'Same words')],
      },
      {
        label: 'conflicting row identities skip (transcript-fold-identity.test.ts)',
        next: [msg('stored', 'assistant', 'Done.', { rowId: 30 })],
        previous: [
          msg('local', 'assistant', 'Done.', {
            parts: [{ type: 'text', text: 'Done.', sourceRowId: 50 }],
            persistedTurn: { row_ids: [30], complete: false, final_assistant_row_id: 30 },
          }),
        ],
      },
    ]
    return cases.map(item => ({
      ...item,
      output: id.acknowledgedTranscriptBoundary(item.next, item.previous),
    }))
  })(),
}

// ── turn-end-report.ts ──────────────────────────────────────────────────────
// 终态乱序：message.start 后的迟到 running=false、两次欠账、报告先于 completion、
// 30 秒失效，以及普通心跳/无活动回合。
const baseEndState = extra => ({
  turnLive: false,
  interrupted: false,
  turnEndReportsOwed: [],
  ...extra,
})
const runEdge = (knownState, payload, runningChanged, now, sessionId = 'runtime-1') =>
  withNow(now, () => {
    const updates = []
    const result = te.runningEdge(
      {
        deps: {
          updateSessionState: (sid, updater, scope) => {
            updates.push({ sessionId: sid ?? null, scope: scope ?? null, state: updater(knownState) })
          },
        },
        payload,
        sessionId,
      },
      knownState,
      runningChanged
    )
    return { result, updates }
  })
const turnEndSamples = (() => {
  const oweCases = [
    { label: 'live turn completion owes one report', state: baseEndState({ turnLive: true, sessionId: 'chat-1' }), now: 1_000 },
    { label: 'stopped but interrupted turn completion still owes (late-turn-end-report.test.tsx)', state: baseEndState({ interrupted: true }), now: 1_200 },
    { label: 'settled turn owes nothing', state: baseEndState(), now: 1_300 },
    { label: 'two short completions each owe a report', state: baseEndState({ turnLive: true, turnEndReportsOwed: [100, 200] }), now: 1_000 },
    { label: 'old mark lapses at 30 seconds (late-turn-end-report.test.tsx)', state: baseEndState({ turnLive: true, turnEndReportsOwed: [0] }), now: 30_000 },
    { label: 'mark just inside 30 seconds is kept', state: baseEndState({ turnLive: true, turnEndReportsOwed: [0] }), now: 29_999 },
  ].map(item => {
    const output = te.oweTurnEndReport(item.state, item.now)
    return { ...item, output, sameReference: output === item.state }
  })

  const payCases = [
    { label: 'busy session leaves owed marks untouched', state: baseEndState({ turnEndReportsOwed: [100, 200] }), busy: true, now: 1_010 },
    { label: 'not busy pays exactly one owed report', state: baseEndState({ turnEndReportsOwed: [100, 200] }), busy: false, now: 1_010 },
    { label: 'nothing owed is a no-op returning same state', state: baseEndState({ turnEndReportsOwed: [] }), busy: false, now: 1_010 },
    { label: 'lapsed marks are discarded and none paid', state: baseEndState({ turnEndReportsOwed: [0, 100] }), busy: false, now: 60_000 },
    { label: 'expired prefix discarded while one fresh report is paid', state: baseEndState({ turnEndReportsOwed: [0, 59_990] }), busy: false, now: 60_000 },
  ].map(item => {
    const output = withNow(item.now, () => te.payTurnEndReport(item.state, item.busy))
    return { ...item, output, sameReference: output === item.state }
  })

  const edgeCases = [
    {
      label: 'late report from completed first turn does not settle next live turn (late-turn-end-report.test.tsx)',
      knownState: baseEndState({ turnLive: true, turnEndReportsOwed: [1_000] }),
      payload: { running: false, stored_session_id: 'stored-chat' },
      runningChanged: true,
      now: 1_500,
    },
    {
      label: 'running=true heartbeat never pays an owed report',
      knownState: baseEndState({ turnLive: true, turnEndReportsOwed: [1_000] }),
      payload: { running: true, stored_session_id: 'stored-chat' },
      runningChanged: true,
      now: 2_000,
    },
    {
      label: 'report after reconnect with no live turn is a normal running edge',
      knownState: baseEndState(),
      payload: { running: false, stored_session_id: 'stored-chat' },
      runningChanged: true,
      now: 2_100,
    },
    {
      label: 'expired owed report does not block own report settling next turn (late-turn-end-report.test.tsx)',
      knownState: baseEndState({ turnLive: true, turnEndReportsOwed: [0] }),
      payload: { running: false, stored_session_id: 'stored-chat' },
      runningChanged: true,
      now: 60_000,
    },
    {
      label: 'ended turn report without session id still suppresses the edge but pays nothing',
      knownState: baseEndState({ turnLive: true, turnEndReportsOwed: [1_000] }),
      payload: { running: false },
      runningChanged: true,
      now: 1_500,
      sessionId: undefined,
    },
  ].map(item => {
    const output = runEdge(item.knownState, item.payload, item.runningChanged, item.now, item.sessionId)
    return {
      ...item,
      sessionId: item.sessionId ?? null,
      result: output.result,
      updates: output.updates,
    }
  })

  // 两轮先后完成、第三轮已开始：前两条迟到报告逐条各付一笔，第三条才按本轮结算。
  let owedState = baseEndState({ turnLive: true, turnEndReportsOwed: [1_000, 2_000] })
  const twoOwedReports = []
  for (const now of [2_500, 2_600, 3_000]) {
    const knownState = owedState
    const step = runEdge(knownState, { running: false, stored_session_id: 'stored-chat' }, true, now)
    twoOwedReports.push({ now, knownState, result: step.result, updates: step.updates })
    if (step.updates[0]) owedState = step.updates[0].state
  }

  // 报告先于 message.complete（#119569）：结算后 completion 不再欠账。
  const aheadState = baseEndState({ turnLive: true })
  const reportAhead = runEdge(aheadState, { running: false, stored_session_id: 'stored-chat' }, true, 1_000)
  const afterReportState = baseEndState()
  const completionAfterReport = te.oweTurnEndReport(afterReportState, 1_100)

  return {
    TURN_END_REPORT_WAIT_MS: te.TURN_END_REPORT_WAIT_MS,
    oweTurnEndReport: oweCases,
    payTurnEndReport: payCases,
    runningEdge: edgeCases,
    twoOwedReports,
    reportAheadOfCompletion: {
      report: { now: 1_000, knownState: aheadState, result: reportAhead.result, updates: reportAhead.updates },
      completion: {
        state: afterReportState,
        now: 1_100,
        output: completionAfterReport,
        sameReference: completionAfterReport === afterReportState,
      },
    },
  }
})()

// ── 工具合并：tool-parts.ts ────────────────────────────────────────────────
const toolSamples = (() => {
  const callTimeSteps = []
  let callTimeParts = []
  for (const step of [
    { payload: { name: 'read_file', tool_id: 'call-1' }, phase: 'running', at: 100.125 },
    { payload: { name: 'read_file', preview: 'still reading', tool_id: 'call-1' }, phase: 'running', at: 101.5 },
    { payload: { name: 'read_file', result: { content: 'done' }, tool_id: 'call-1' }, phase: 'complete', at: 102.875 },
  ]) {
    callTimeParts = tool.upsertToolPart(callTimeParts, step.payload, step.phase, step.at)
    callTimeSteps.push({ ...step, parts: callTimeParts })
  }

  const commentaryThenRunning = tool.upsertToolPart(
    p.appendAssistantTextPart([], 'Checking first.', 20),
    { name: 'read_file', tool_id: 'call-2' },
    'running',
    21
  )
  const commentaryThenComplete = tool.upsertToolPart(
    p.appendAssistantTextPart([], 'Checking first.', 20),
    { name: 'read_file', tool_id: 'call-2' },
    'complete',
    21
  )

  let parallelParts = []
  parallelParts = tool.upsertToolPart(parallelParts, { name: 'terminal', tool_id: 'a', args: { command: 'echo a' } }, 'running', 1)
  parallelParts = tool.upsertToolPart(parallelParts, { name: 'terminal', tool_id: 'b', args: { command: 'echo b' } }, 'running', 1)
  parallelParts = tool.upsertToolPart(parallelParts, { name: 'terminal', tool_id: 'b', result: '' }, 'complete', 2)
  parallelParts = tool.upsertToolPart(parallelParts, { name: 'terminal', tool_id: 'a', summary: 'done' }, 'complete', 3)
  const parallelSummary = parallelParts.map(part => ({
    toolCallId: part.toolCallId,
    timestamp: part.timestamp,
    completedAt: part.completedAt,
    result: part.result,
    hasOwnResult: Object.hasOwn(part, 'result'),
    resultMetadata: part.toolResultMetadata,
  }))

  // redelivered-tool-events.test.tsx：同一 delegate_task 的 start/complete 重发。
  const CALL = 'toolu_delegate'
  const goals = [1, 2, 3, 4, 5].map(index => `review packet ${index}`)
  const delegateArgs = { tasks: goals.map(goal => ({ goal })) }
  const delegateResult = JSON.stringify({ count: 5, goals, mode: 'background', status: 'dispatched' })
  const delegateStart = { args: delegateArgs, context: goals[0], name: 'delegate_task', tool_id: CALL }
  const delegateComplete = { name: 'delegate_task', result: delegateResult, tool_id: CALL }
  let delegateParts = tool.upsertToolPart([], delegateStart, 'running', 103)
  delegateParts = tool.upsertToolPart(delegateParts, delegateComplete, 'complete', 104.5)
  const delegateMessages = [{ id: 'assistant-stream-1', role: 'assistant', parts: delegateParts }]
  const queuedMessages = [...delegateMessages, msg('user-queued-session', 'user', 'next', { timestamp: 106 })]
  const afterQueuedStart = tool.markQueuedPromptStarted(queuedMessages)
  const redelivery = {
    startAndComplete: { payloads: { start: delegateStart, complete: delegateComplete }, parts: delegateParts },
    duplicateStart: tool.isRedeliveredToolEvent(delegateMessages, delegateStart, 'running'),
    duplicateComplete: tool.isRedeliveredToolEvent(delegateMessages, delegateComplete, 'complete'),
    differentArgsStart: tool.isRedeliveredToolEvent(
      delegateMessages,
      { ...delegateStart, args: { tasks: [{ goal: 'different' }] } },
      'running'
    ),
    laterTurnSameCall: tool.isRedeliveredToolEvent(
      [...delegateMessages, msg('user-2', 'user', 'again', { timestamp: 111 })],
      delegateStart,
      'running'
    ),
    queuedPromptAwaitsNextTurn: tool.queuedPromptAwaitsNextTurn(queuedMessages),
    queuedPromptDefaultNotSkipped: tool.isRedeliveredToolEvent(queuedMessages, delegateStart, 'running'),
    queuedPromptSkippedWhenNextTurn: tool.isRedeliveredToolEvent(queuedMessages, delegateStart, 'running', {
      queuedIsNextTurn: true,
    }),
    queuedPromptAfterMarkStarted: {
      messages: afterQueuedStart,
      awaitsNextTurn: tool.queuedPromptAwaitsNextTurn(afterQueuedStart),
    },
  }

  // late-tool-events.test.tsx / transcript-backfill.truncated-turn.test.ts：
  // 旧回合丢失 completion 后封存，不得被新回合复用同一 tool id 覆盖。
  const oldParts = tool.sealOpenToolParts([
    {
      id: 'first-turn',
      role: 'assistant',
      parts: tool.upsertToolPart(
        [],
        { name: 'terminal', tool_id: 'call_lost', args: { command: 'echo A' } },
        'running',
        601
      ),
    },
  ])
  const currentParts = tool.upsertToolPart(
    [],
    { name: 'terminal', tool_id: 'call_lost', args: { command: 'echo B' } },
    'running',
    701
  )
  const currentMessage = { id: 'second-turn', role: 'assistant', pending: true, parts: currentParts }
  const beforeCurrentCompletion = [...oldParts, currentMessage]
  const currentComplete = { name: 'terminal', tool_id: 'call_lost', result: 'B out' }
  const currentCompleted = tool.upsertToolPart(currentParts, currentComplete, 'complete', 702)
  const afterCurrentCompletion = [...oldParts, { ...currentMessage, parts: currentCompleted }]
  const ownerRouting = {
    sealedPriorMessages: oldParts,
    currentRunningParts: currentParts,
    completePayload: currentComplete,
    completeOwner: tool.toolCallOwnerMessageId(beforeCurrentCompletion, currentComplete, 'complete'),
    eventOwnerTurnLive: tool.toolEventOwnerMessageId(beforeCurrentCompletion, currentComplete, 'complete', true),
    duplicateCompleteBeforeUpsert: tool.isRedeliveredToolEvent(beforeCurrentCompletion, currentComplete, 'complete'),
    duplicateCompleteAfterUpsert: tool.isRedeliveredToolEvent(afterCurrentCompletion, currentComplete, 'complete'),
    runningOwnerOnSealedPriorTurn: tool.toolCallOwnerMessageId(
      oldParts,
      { name: 'terminal', tool_id: 'call_lost', args: { command: 'echo B' } },
      'running'
    ),
    eventOwnerRunningOnSealedPriorTurn: tool.toolEventOwnerMessageId(
      oldParts,
      { name: 'terminal', tool_id: 'call_lost', args: { command: 'echo B' } },
      'running',
      false
    ),
    completedParts: currentCompleted,
  }

  // d1-consumers.test.ts / chat-messages.test.ts：sealOpenToolParts 幂等与边界。
  const d1Messages = [
    {
      id: 'd1',
      role: 'assistant',
      parts: tool.upsertToolPart([], { name: 'terminal', tool_id: 'missing' }, 'running', 1),
    },
  ]
  const d1Sealed = tool.sealOpenToolParts(d1Messages)
  const d1SealedAgain = tool.sealOpenToolParts(d1Sealed)
  const pendingMessage = {
    id: 'pending',
    role: 'assistant',
    pending: true,
    parts: tool.upsertToolPart([], { name: 'terminal', tool_id: 'p1' }, 'running', 5),
  }
  const pendingSealed = tool.sealOpenToolParts([pendingMessage])
  const completedMessage = {
    id: 'done',
    role: 'assistant',
    parts: tool.upsertToolPart([], { name: 'terminal', tool_id: 'done-1', result: { code: 0 } }, 'complete', 6),
  }
  const completedSealed = tool.sealOpenToolParts([completedMessage])
  const sealOpenToolParts = {
    d1Input: d1Messages,
    d1Output: d1Sealed,
    d1IdempotentSameReference: d1SealedAgain === d1Sealed,
    pendingInput: [pendingMessage],
    pendingOutput: pendingSealed,
    pendingSameReference: pendingSealed[0] === pendingMessage,
    completedInput: [completedMessage],
    completedOutput: completedSealed,
    completedSameReference: completedSealed[0] === completedMessage,
  }

  // chat-messages.test.ts：同一消息内重复 toolCallId 改名 / 无重复保持引用。
  const duplicateToolMessage = {
    id: 'm1',
    role: 'assistant',
    parts: [toolCallPart('call_x'), toolCallPart('call_x')],
  }
  const uniqueToolMessage = {
    id: 'm1',
    role: 'assistant',
    parts: [toolCallPart('call_a'), toolCallPart('call_b')],
  }
  const dedupedDuplicate = tool.withUniqueToolCallIdsWithinMessage(duplicateToolMessage)
  const dedupedUnique = tool.withUniqueToolCallIdsWithinMessage(uniqueToolMessage)

  return {
    callTimeThroughProgress: callTimeSteps,
    closesCommentaryOnTool: {
      running: commentaryThenRunning,
      complete: commentaryThenComplete,
    },
    parallelMissingVsEmptyResult: {
      parts: parallelParts,
      summary: parallelSummary,
    },
    redelivery,
    ownerRouting,
    sealOpenToolParts,
    withUniqueToolCallIdsWithinMessage: {
      duplicateInput: duplicateToolMessage,
      duplicateOutput: dedupedDuplicate,
      duplicateIds: dedupedDuplicate.parts.map(part => part.toolCallId),
      duplicateSameReference: dedupedDuplicate === duplicateToolMessage,
      uniqueInput: uniqueToolMessage,
      uniqueOutput: dedupedUnique,
      uniqueSameReference: dedupedUnique === uniqueToolMessage,
    },
  }
})()

// ── 文本/回合并：parts.ts、response-parts.ts、collapse-duplicate-final.ts ──
const textSamples = (() => {
  const interleave = (() => {
    let a = p.appendAssistantTextPart([], 'Let me ', 1)
    a = p.appendReasoningPart(a, 'checking the file...', 2)
    a = p.appendAssistantTextPart(a, 'verify the full file is correct:', 3)

    let b = p.appendReasoningPart([], 'first thought ', 1)
    b = p.appendAssistantTextPart(b, 'Working on it.', 2)
    b = p.appendReasoningPart(b, 'second thought', 3)

    let c = p.appendAssistantTextPart([], 'Let me check.', 10.125)
    c = tool.upsertToolPart(c, { name: 'read_file', tool_id: 'tc-1' }, 'running', 11.25)
    c = p.appendAssistantTextPart(c, 'Now editing.', 12.5)

    let d = p.appendReasoningPart([], 'before tool')
    d = withNow(1234.5, () => tool.upsertToolPart(d, { name: 'read_file', tool_id: 'tc-1' }, 'running'))
    d = p.appendReasoningPart(d, 'after tool')
    return { textReasoningText: a, reasoningTextReasoning: b, toolBoundary: c, reasoningAcrossTool: d }
  })()

  const mediaSplit = (() => {
    const chunks = ['ready\nMEDIA:/tmp/AI', ' Brain/re', 'port.pdf', '\nall done']
    let mediaParts = p.appendAssistantTextPart([], chunks[0])
    const steps = [mediaParts]
    for (const chunk of chunks.slice(1)) {
      mediaParts = p.appendAssistantTextPart(mediaParts, chunk)
      steps.push(mediaParts)
    }
    const voiceParts = p.appendAssistantTextPart(p.appendAssistantTextPart([], 'ok\nMEDIA:'), '/tmp/voice.mp3')
    return {
      chunks,
      parts: mediaParts,
      steps,
      text: p.chatMessageText({ id: 'a', role: 'assistant', parts: mediaParts }),
      voiceParts,
      voiceText: p.chatMessageText({ id: 'a', role: 'assistant', parts: voiceParts }),
    }
  })()

  const mergeFinal = (() => {
    let boundaryParts = p.appendAssistantTextPart([], 'First. ', 1)
    boundaryParts = p.appendReasoningPart(boundaryParts, 'Think.', 2)
    boundaryParts = p.appendAssistantTextPart(boundaryParts, 'Last.', 3)
    const boundaryResult = p.mergeFinalAssistantText(boundaryParts, 'First. Last.', 4)

    const completionOnly = p.mergeFinalAssistantText([], 'final answer', 12.5)

    const preToolParts = [
      { type: 'text', text: 'streamed delta 1' },
      { type: 'text', text: 'streamed delta 2' },
      { type: 'tool-call', toolCallId: 'tc1', toolName: 'terminal', args: {}, argsText: '{}' },
    ]
    const preToolResult = p.mergeFinalAssistantText(preToolParts, 'final answer')

    const coveredReasoningParts = [
      p.reasoningPart('Let me check the files.'),
      { type: 'text', text: 'streamed' },
    ]
    const coveredReasoning = p.mergeFinalAssistantText(coveredReasoningParts, 'Let me check the files. Everything looks good.')

    const longerReasoningParts = [
      p.reasoningPart(
        'Done. The root cause was a bare catch block swallowing Stripe errors. The fix adds proper error logging.'
      ),
      { type: 'text', text: 'streamed' },
    ]
    const longerReasoning = p.mergeFinalAssistantText(longerReasoningParts, 'Done.')

    const nonRestatingParts = [
      p.reasoningPart('I analyzed the issue and found a race condition in the event loop.'),
      { type: 'text', text: 'streamed' },
    ]
    const nonRestating = p.mergeFinalAssistantText(nonRestatingParts, 'Fixed the race condition.')

    const streamedParts = [{ type: 'text', text: 'streamed' }, p.reasoningPart('some reasoning')]
    const emptyFinal = p.mergeFinalAssistantText(streamedParts, '')
    const whitespaceFinal = p.mergeFinalAssistantText(streamedParts, '   \n\t')

    const withTool = (parts, toolId = 'call-1', timestamp = 2) =>
      tool.upsertToolPart(
        parts,
        { tool_id: toolId, name: 'terminal', args: { command: 'pwd' }, result: 'ok' },
        'complete',
        timestamp
      )
    const earlier = withTool([p.assistantTextPart('Checking the repository.', 1)])
    const partsBefore = [...earlier, p.assistantTextPart('Partial final', 3)]
    const beforeSnapshot = JSON.stringify(partsBefore)
    const preToolCommentaryResult = p.mergeFinalAssistantText(partsBefore, 'Final answer.', 4)

    const first = withTool([p.assistantTextPart('First update.', 1)])
    const second = withTool([...first, p.assistantTextPart('Second update.', 3)], 'call-2', 4)
    const allEarlierResult = p.mergeFinalAssistantText([...second, p.assistantTextPart('Draft', 5)], 'Done.', 6)

    const cumulativeParts = [
      ...withTool([p.assistantTextPart('Earlier update.', 1)]),
      p.assistantTextPart('Partial', 3),
    ]
    const cumulativeResult = p.mergeFinalAssistantText(cumulativeParts, 'Earlier update.Final answer.', 4)

    return {
      confirmedBoundaries: {
        parts: boundaryParts,
        output: boundaryResult,
        sameReference: boundaryResult === boundaryParts,
      },
      completionOnly,
      preservesPreToolText: { input: preToolParts, output: preToolResult },
      dropsCoveredReasoning: { input: coveredReasoningParts, output: coveredReasoning },
      keepsLongerReasoning: { input: longerReasoningParts, output: longerReasoning },
      keepsNonRestatingReasoning: { input: nonRestatingParts, output: nonRestating },
      emptyFinal: { input: streamedParts, output: emptyFinal, sameReference: emptyFinal === streamedParts },
      whitespaceFinal: { input: streamedParts, output: whitespaceFinal, sameReference: whitespaceFinal === streamedParts },
      toolDelimitedCommentary: {
        input: partsBefore,
        output: preToolCommentaryResult,
        inputUnchanged: JSON.stringify(partsBefore) === beforeSnapshot,
        textParts: preToolCommentaryResult.filter(part => part.type === 'text').map(part => part.text),
      },
      allEarlierUpdates: {
        input: [...second, p.assistantTextPart('Draft', 5)],
        output: allEarlierResult,
        textParts: allEarlierResult.filter(part => part.type === 'text').map(part => part.text),
        toolCount: allEarlierResult.filter(part => part.type === 'tool-call').length,
      },
      cumulativePrefix: {
        input: cumulativeParts,
        output: cumulativeResult,
        textParts: cumulativeResult.filter(part => part.type === 'text').map(part => part.text),
      },
    }
  })()

  const dedupe = (() => {
    const toolPart = tool.upsertToolPart([], { name: 'read_file', tool_id: 'tc-1' }, 'complete', 1)[0]
    const secondToolPart = tool.upsertToolPart([], { name: 'read_file', tool_id: 'tc-2' }, 'complete', 2)[0]
    const sameRowInput = [
      { type: 'text', text: 'Same paragraph.', sourceRowId: 5 },
      toolPart,
      { type: 'text', text: 'Same  paragraph.', sourceRowId: 5 },
    ]
    const acrossToolInput = [{ type: 'text', text: 'Checking.' }, toolPart, { type: 'text', text: 'Checking.' }]
    const earlierRoundsInput = [
      { type: 'text', text: 'Checking.' },
      toolPart,
      { type: 'text', text: 'Checking.' },
      secondToolPart,
      { type: 'text', text: 'Checking.' },
    ]
    const whitespaceInput = [
      { type: 'text', text: 'Checking  the path' },
      toolPart,
      { type: 'text', text: ' Checking the path ' },
    ]
    const uniqueInput = [{ type: 'text', text: 'Unique.' }, toolPart, { type: 'text', text: 'Other.' }]
    const dedupeOnce = p.dedupeRepeatedTextInParts(uniqueInput)
    return {
      sameRow: { input: sameRowInput, output: p.dedupeRepeatedTextInParts(sameRowInput) },
      acrossTool: { input: acrossToolInput, output: p.dedupeRepeatedTextInParts(acrossToolInput) },
      earlierRounds: { input: earlierRoundsInput, output: p.dedupeRepeatedTextInParts(earlierRoundsInput) },
      whitespaceNormalized: { input: whitespaceInput, output: p.dedupeRepeatedTextInParts(whitespaceInput) },
      noDuplicates: { input: uniqueInput, output: dedupeOnce, sameReference: dedupeOnce === uniqueInput },
    }
  })()

  const finalized = (() => {
    const stoppedPartial = p.finalizeInterruptedMessages(
      [
        {
          id: 'assistant-live',
          role: 'assistant',
          parts: [{ type: 'text', text: 'partial answer', timestamp: 10 }],
          pending: true,
          timestamp: 10,
        },
      ],
      'assistant-live',
      11.25
    )
    const stoppedToolOnly = p.finalizeInterruptedMessages(
      [
        {
          id: 'assistant-tool',
          role: 'assistant',
          parts: [
            {
              args: {},
              argsText: '{}',
              timestamp: 10,
              toolCallId: 'call-1',
              toolName: 'terminal',
              type: 'tool-call',
            },
          ],
          pending: true,
          timestamp: 10,
        },
      ],
      'assistant-tool',
      11.25
    )
    const withEmptyPlaceholder = p.finalizeInterruptedMessages(
      [
        { id: 'empty-live', role: 'assistant', parts: [], pending: true, timestamp: 1 },
        msg('settled-user', 'user', 'prompt', { timestamp: 2 }),
      ],
      'empty-live',
      5
    )
    return {
      stoppedPartial,
      stoppedToolOnly,
      withEmptyPlaceholder,
      stoppedPartialText: p.chatMessageText(stoppedPartial[0]),
    }
  })()

  const responseParts = (() => {
    const baseParts = [
      p.assistantTextPart('Earlier update.', 1),
      ...tool.upsertToolPart([], { name: 'read_file', tool_id: 'tc-1', args: { path: 'a.ts' } }, 'running', 2),
      p.assistantTextPart('Draft', 3),
    ]
    return {
      currentResponseParts: { input: baseParts, output: resp.currentResponseParts(baseParts) },
      mergeCurrentResponseText: {
        input: baseParts,
        text: 'Final answer.',
        timestamp: 4,
        output: resp.mergeCurrentResponseText(baseParts, 'Final answer.', 4),
      },
      noToolBoundary: {
        input: [p.assistantTextPart('Draft', 1)],
        output: resp.currentResponseParts([p.assistantTextPart('Draft', 1)]),
      },
    }
  })()

  const collapse = (() => {
    const REPLY =
      'The Chinese posts all point at one third-party directory: it claims 1081 Meta Muse use cases across 28 pages, and the invite-code replies are the bulk of the chatter.'
    const sealed = {
      id: 'assistant-stream-1',
      role: 'assistant',
      parts: [p.assistantTextPart(REPLY, 1)],
      interim: true,
      pending: false,
    }
    const live = {
      id: 'assistant-stream-2',
      role: 'assistant',
      parts: [p.assistantTextPart(REPLY, 2)],
      pending: true,
    }
    const messages = [sealed, live]
    const sealedWithTool = {
      ...sealed,
      parts: [
        ...sealed.parts,
        ...tool.upsertToolPart([], { name: 'terminal', tool_id: 'call-x', result: 'ok' }, 'complete', 3),
      ],
    }
    const collapsedOntoInterim = col.collapseDuplicateFinalOntoIdenticalInterim(messages, 1, 0, {
      completeMessage: message => message,
      finalText: REPLY,
    })

    const priorParts = tool.upsertToolPart(
      p.appendAssistantTextPart([], 'same reply', 1),
      { name: 'terminal', tool_id: 'call', args: { command: 'pwd' }, result: 'first result' },
      'complete',
      2
    )
    const prior = {
      id: 'assistant-stream-1',
      role: 'assistant',
      parts: priorParts,
      interim: true,
      pending: false,
    }
    const liveParts = tool.upsertToolPart(
      [],
      { name: 'terminal', tool_id: 'call', args: { command: 'date' }, result: 'second result' },
      'complete',
      3
    )
    const liveToolBubble = { id: 'assistant-stream-2', role: 'assistant', parts: liveParts, pending: true }
    const duplicateCompletionInput = [prior, liveToolBubble]
    const collapsedAfterToolInterim = col.collapseDuplicateFinalAfterToolInterim(duplicateCompletionInput, 1, {
      completeMessage: message => message,
      finalText: 'same reply',
      hasFailure: false,
      interimBoundaryPending: true,
    })

    return {
      identicalInterimSiblingIndex: {
        reply: REPLY,
        found: col.identicalInterimSiblingIndex(messages, -1, REPLY, {
          interimBoundaryPending: true,
          excludeIndex: 1,
        }),
        afterMessageStartBoundary: col.identicalInterimSiblingIndex(messages, -1, REPLY, {
          interimBoundaryPending: false,
          excludeIndex: 1,
        }),
        toolCallInterimDisqualified: col.identicalInterimSiblingIndex([sealedWithTool, live], -1, REPLY, {
          interimBoundaryPending: true,
          excludeIndex: 1,
        }),
      },
      collapseDuplicateFinalOntoIdenticalInterim: {
        input: messages,
        finalText: REPLY,
        output: collapsedOntoInterim,
      },
      collapseDuplicateFinalAfterToolInterim: {
        input: duplicateCompletionInput,
        finalText: 'same reply',
        output: collapsedAfterToolInterim,
        toolIds: collapsedAfterToolInterim?.messages.flatMap(message =>
          message.parts.filter(part => part.type === 'tool-call').map(part => part.toolCallId)
        ),
        toolResults: collapsedAfterToolInterim?.messages.flatMap(message =>
          message.parts.filter(part => part.type === 'tool-call').map(part => part.result)
        ),
      },
    }
  })()

  return {
    interleave,
    mediaSplit,
    mergeFinal,
    dedupe,
    finalized,
    responseParts,
    collapse,
  }
})()

const output =
  JSON.stringify(
    {
      source: {
        repository: 'NousResearch/hermes-agent',
        commit: '446e305fe5508432c6980f06e43d92dab74d0ba0',
        root: 'apps/desktop/src',
      },
      receiptUserRows: receiptSamples,
      pendingTurnIdentity: identitySamples,
      turnEndReport: turnEndSamples,
      toolMerge: toolSamples,
      textMerge: textSamples,
    },
    null,
    2
  ) + '\n'

const goldenFile = path.resolve(here, '../test/stream-golden.json')
if (write) {
  writeFileSync(goldenFile, output)
  console.log(`已写入 ${path.relative(path.resolve(here, '..'), goldenFile)}（${output.length} 字节）`)
} else {
  if (!existsSync(goldenFile)) throw new Error(`缺少基线文件：${goldenFile}；请先加 --write 录制`)
  const expected = readFileSync(goldenFile, 'utf8')
  if (expected !== output) {
    throw new Error('官方录制结果与锁定基线不符；请先审查上游变化，再用 --write 重建基线')
  }
  console.log(`校验通过：${path.relative(path.resolve(here, '..'), goldenFile)}（${output.length} 字节）`)
}
