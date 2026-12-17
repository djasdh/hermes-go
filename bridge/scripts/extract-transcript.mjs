// 以官方导出的入口为根，按符号摇掉视图层，不维护第二份消息转换代码。
import { build } from 'esbuild'
import { createHash } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(process.argv[2], 'src')
const target = fileURLToPath(new URL('../../third_party/hermes-desktop/', import.meta.url))
const lock = join(target, 'transcript-sources.json')
const inputs = new Map()
// 已随流式模块提取的函数沿用同一份源文件和模块级状态（尤其是临时工具 ID）。
const modules = new Set(['lib/chat-messages/parts', 'lib/chat-messages/text-coerce', 'lib/chat-messages/hydration',
  'lib/chat-messages/tool-parts', 'lib/chat-messages/coverage', 'lib/chat-messages/attachment-turn',
  'lib/chat-messages/reconciliation', 'lib/chat-messages/stored-ids', 'lib/chat-messages/plugin-card',
  'lib/error-surface', 'lib/generated-images', 'lib/text', 'lib/todos', 'lib/stream-work-clock',
  'app/session/hooks/use-session-actions/pending-turn-identity'])
const entry = `
  export { reconcileAuthoritativeMessages } from './app/session/hooks/use-session-actions/resume-reconcile'
  export { prefetchServesResume, recoveredTurnFields } from './app/session/hooks/use-session-actions/resume-barrier-reread'
  export { mergeOlderTranscriptPage, unhideOpeningUserRows } from './app/chat/transcript-backfill'
  export { overlayConcurrentMessageChanges } from './app/session/hooks/use-session-actions/utils'
  export { toChatMessages, textPart } from './lib/chat-messages'
  export { seedSubmitTurn, settleSubmit } from './app/session/hooks/use-prompt-actions/submit'
  export { recoverInFlightTurnJournal, persistInFlightTurnState, ownerPendingTurns, runningAdmission,
    readInFlightTurnJournal, flushJournals } from './lib/inflight-turn-journal'
  export { projectQueue, pendingSnapshotFence, applyPending, trackPendingSubmission, readPendingSubmission } from './store/pending-submissions'
`

const result = await build({
  absWorkingDir: root, stdin: { contents: entry, resolveDir: root, loader: 'ts' },
  write: false, bundle: true, metafile: true, format: 'esm', target: 'node24', platform: 'node',
  loader: { '.css': 'empty' }, logLevel: 'silent',
  plugins: [{ name: 'headless-transcript', setup(builder) {
    builder.onResolve({ filter: /.*/ }, args => {
      const base = args.path.startsWith('@/') ? join(root, args.path.slice(2))
        : args.path.startsWith('.') ? resolve(args.resolveDir, args.path) : null
      if (base) {
        const module = relative(root, base).split(sep).join('/')
        if (modules.has(module)) return { path: `./src/${module}.ts`, external: true, sideEffects: false }
        for (const ext of ['.ts', '.tsx', '/index.ts', '/index.tsx', '']) {
          if (existsSync(base + ext)) return { path: base + ext, sideEffects: false }
        }
      }
      return { path: args.path, external: true, sideEffects: false }
    })
    builder.onLoad({ filter: /\.[jt]sx?$/ }, args => {
      let contents = readFileSync(args.path, 'utf8')
      const name = relative(root, args.path).split(sep).join('/')
      inputs.set(name, createHash('sha256').update(contents).digest('hex'))
      if (name === 'app/session/hooks/use-prompt-actions/submit.ts') {
        // 原封保留官方回执闭包，给它提供一次同步状态更新的环境。外层已按两个独立身份核对。
        const start = contents.indexOf('const applySubmitReceipt = ')
        const end = contents.indexOf('if (!applySubmitReceipt(', start)
        if (start < 0 || end <= start) throw new Error('官方提交回执入口已变化')
        contents += `\nexport { seedSubmitTurn }
          export function settleSubmit(state, input, receipt, displayText) {
            const sessionId = input.session_id, text = input.text, options = { displayText }
            const legacyAccepted = false, targetStoredSessionId = state.storedSessionId, liveSessionId = sessionId
            const submissionId = input.submission_id ?? input.input_id, optimisticId = 'user-' + submissionId
            const updateSessionState = (_, update) => state = update(state)
            const releaseBusy = () => {}
            const dropOptimistic = () => {
              if (!input.queued) state = { ...state, messages: state.messages.filter(m => m.id !== optimisticId),
                ...(!state.turnLive && !state.streamId && {busy: false, awaitingResponse: false, turnStartedAt: null}) }
            }
            const abortForSessionSwitch = dropOptimistic
            let tracked
            const trackPendingSubmission = (_, row) => { tracked = row }
            ${contents.slice(start, end)}
            applySubmitReceipt(receipt, sessionId)
            return {state, tracked}
          }`
      }
      if (name === 'store/pending-submissions.ts') {
        // 只替换存储、队列视图与已由宿主解析的会话地址。排序、退休与水位均走官方函数。
        const queue = readFileSync(join(root, 'store/composer-queue.ts'), 'utf8')
        inputs.set('store/composer-queue.ts', createHash('sha256').update(queue).digest('hex'))
        contents = contents.replace(/import \{\s+getQueuedPrompts,[^}]+\} from '.\/composer-queue'/, '')
          .replace(/^const journalKey = .*$/m, 'const journalKey = id => id')
          .replaceAll('window.localStorage', 'storagePort')
          + '\n' + queue.slice(queue.indexOf('export const queuedSubmissionId ='), queue.indexOf('export interface EnqueueQueuedPromptPayload'))
        contents += `\nexport { projectQueue, readPendingSubmission }
          let view
          const getQueuedPrompts = () => view.queue
          const writeSessionQueue = (_, rows) => view.queue = rows
          const reconcileOwnerQueueHold = (_, held) => view.queueHeld = held
          export function applyPending(key, rows, fence, held, current) {
            view = { queue: current?.queue ?? [], queueHeld: current?.queueHeld ?? false }
            try { reconcilePendingSubmissions(key, rows, fence, held); return view }
            finally { view = undefined }
          }`
      }
      if (name === 'lib/inflight-turn-journal.ts') {
        // 仅注入宿主存储；Node 正常退出时也要交付官方节流器内尚未落盘的最后一帧。
        contents = contents.replace("typeof window === 'undefined' ? null : window.localStorage", 'storagePort')
        contents += `\nexport function flushJournals() {
          for (const [id, state] of persistLatest) writeSnapshot(id, state)
          for (const timer of persistTimers.values()) timer.cancel()
          persistLatest.clear()
          persistTimers.clear()
        }`
      }
      return { contents, loader: args.path.endsWith('x') ? 'tsx' : 'ts' }
    })
  } }],
})
const used = Object.entries(Object.values(result.metafile.outputs)[0].inputs)
  .filter(([path, item]) => path !== '<stdin>' && item.bytesInOutput).map(([path]) => path).sort()
for (const path of used) if (!inputs.has(path)) throw new Error(`未校验的输入：${path}`)
const hashes = JSON.stringify(Object.fromEntries([...new Set([...used, 'store/composer-queue.ts'])].sort().map(path => [path, inputs.get(path)])), null, 2) + '\n'
if (process.argv.includes('--update-lock')) writeFileSync(lock, hashes)
else if (readFileSync(lock, 'utf8') !== hashes) throw new Error('上游消息模块发生变化，请先核对基线')

const shared = { randomUuid: 'session-http-mutations', skillInvocationText: 'skill-scaffold', externalUrlTarget: 'external-url' }
const imports = []
const body = result.outputFiles[0].text.replace(/^import \{[^}]+\} from "\.\/src\/[^"\n]+";$/gm, statement => {
  imports.push(statement)
  return ''
}).replace(/^import \{ (\w+) \} from "@hermes\/shared";$/gm, (_, symbol) => {
  if (!Object.hasOwn(shared, symbol)) throw new Error(`未知 shared 导入：${symbol}`)
  imports.push(`import { ${symbol} } from '../hermes-shared/src/${shared[symbol]}.ts'`)
  return ''
}).replace(/export \{\n([^}]+)\};\s*$/, (_, names) => `return {\n${names.replace(/(\w+) as (\w+)/g, '$2: $1')}}\n`)
const unsupported = body.match(/^(?:import |export ).*|\bimport\(.*|window\.localStorage.*/gm)
if (unsupported) throw new Error(`存在未适配的外部依赖：${unsupported.slice(0, 10)}`)
writeFileSync(join(target, 'transcript.ts'), `// @ts-nocheck\n// MIT · NousResearch/hermes-agent · extract-transcript.mjs 自动生成，勿手改。\n${imports.join('\n')}\nexport function createTranscript(storagePort: Storage | null) {\n${body}}\n`)
