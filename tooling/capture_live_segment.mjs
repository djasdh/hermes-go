// 直接运行原版 segment-identity.ts 与原版 hook，保存 stamped delta 重叠/重发及 seal
// 的可重放证据。只替换 React 宿主、时钟与媒体边界；不修改既有 desktop/gateway 证据。
import { readFileSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { stripTypeScriptTypes } from 'node:module'
import { runInNewContext } from 'node:vm'

const root = process.argv[2] ?? '/opt/hermes-agent'
const stamp = JSON.parse(readFileSync(`${root}/install-stamp.json`)).commit
if (stamp !== 'caafe5389ae585ef77387a962aee05b1bcf17029') throw Error(`版本不符: ${stamp}`)

const sources = {}
function load(file, names, mocks = {}) {
  const src = readFileSync(`${root}/apps/desktop/src/${file}.ts`, 'utf8')
  sources[file] = createHash('sha256').update(src).digest('hex')
  const js = stripTypeScriptTypes(src).replace(/^import .*$/gm, '').replace(/^export /gm, '')
  return runInNewContext(`${js}\n;({${names}})`, mocks, {filename: file})
}
const { admitSegmentDelta, admitSegmentSeal } = load(
  'app/session/hooks/use-message-stream/segment-identity',
  'admitSegmentDelta,admitSegmentSeal',
)
const { sanitizeTextForSpeech } = load('lib/speech-text', 'sanitizeTextForSpeech')
const { isVoiceStopCommand } = load('lib/voice-stop-word', 'isVoiceStopCommand', {
  $voiceStopPhraseConfig: { get: () => ({ mode: 'default' }) },
})
const { VoiceLiveSession, chunkForCommentary } = load('lib/voice-live',
  'VoiceLiveSession,chunkForCommentary', { Audio: class { pause() {} }, window: { setTimeout, clearTimeout } })

// 用原版 hook 驱动回复回灌，时钟显式触发，避免断言真实定时精度。
async function capture(snapshots) {
  const outputs = [], slots = [], effects = []
  let index, session, tick, pending, busy = false
  class Channel extends VoiceLiveSession {
    async start() {
      session = this
      this.events = { readyState: 'open', close() {}, send: raw => outputs.push(JSON.parse(raw)) }
    }
  }
  const { useVoiceLiveConversation } = load('app/chat/composer/hooks/use-voice-live-conversation',
    'useVoiceLiveConversation', {
      VoiceLiveSession: Channel, sanitizeTextForSpeech, isVoiceStopCommand,
      useI18n: () => ({ t: { notifications: { voice: {} } } }), useComposerScope: () => ({}),
      useRef: current => slots[index++] ??= { current }, useCallback: fn => fn,
      useState(value) {
        const i = index++
        if (!(i in slots)) slots[i] = value
        return [slots[i], v => { slots[i] = typeof v === 'function' ? v(slots[i]) : v }]
      },
      useEffect: (fn, deps) => { if (deps.length) effects.push(fn) },
      window: { setInterval: fn => { tick = fn }, setTimeout: () => 1, clearTimeout() {} },
    })
  function render() {
    index = 0
    const hook = useVoiceLiveConversation({
      enabled: true, busy, seedHistory: () => [],
      pendingResponse: () => pending, consumePendingResponse: () => { pending = null },
      activeToolLabel: () => null, onSubmit: () => {},
    })
    for (const fn of effects.splice(0)) fn()
    return hook
  }
  await render().start()
  session.handleEvent('{"type":"session.delegation.created","delegation":{"id":"seg"}}')
  render(); tick?.()
  // 每个增量都在 busy 中到达；最后再模拟 message.complete 让轮次落地。
  for (const text of snapshots) {
    busy = true
    pending = { id: 'r', pending: true, text }
    render()
    tick?.()
  }
  busy = false
  pending = { id: 'r', pending: false, text: snapshots.at(-1) ?? '' }
  render()
  tick?.()
  session.handleEvent('{"type":"session.closed","reason":"close_requested"}')
  return outputs.filter(event => event.type === 'session.commentary.append').map(event => event.content)
}

const cases = [
  {
    name: '重叠增量只取未应用尾部',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'Hello. ' },
      { kind: 'delta', turn_id: 't', segment: 0, offset: 4, text: 'lo World. ' },
    ],
  },
  {
    name: '重发增量被去重',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'One. Two. ' },
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'One. Two. ' },
    ],
  },
  {
    name: '间隔增量整段应用',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'Alpha. ' },
      { kind: 'delta', turn_id: 't', segment: 0, offset: 20, text: 'Beta. ' },
    ],
  },
  {
    name: '新 segment 开启新气泡',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'First. ' },
      { kind: 'delta', turn_id: 't', segment: 1, offset: 0, text: 'Second. ' },
    ],
  },
  {
    name: 'seal 先进后重放被丢弃',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'First. ' },
      { kind: 'interim', turn_id: 't', segment: 0, text: 'Interim. ', already_streamed: false },
      { kind: 'interim', turn_id: 't', segment: 0, text: 'Interim. ', already_streamed: false },
    ],
  },
  {
    name: '无戳增量直接透传',
    ops: [
      { kind: 'delta', text: 'Plain. ' },
      { kind: 'delta', text: 'Again. ' },
    ],
  },
  {
    name: '同段连续增量不插入气泡换行',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'Hello ' },
      { kind: 'delta', turn_id: 't', segment: 0, offset: 6, text: 'world. ' },
    ],
  },
  {
    name: '词中切段跨越气泡',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'Interrup' },
      { kind: 'delta', turn_id: 't', segment: 1, offset: 8, text: 'ted. ' },
    ],
  },
  {
    name: 'UTF-16 重叠包含代理对',
    ops: [
      { kind: 'delta', turn_id: 't', segment: 0, offset: 0, text: 'Go 🚀 now. ' },
      { kind: 'delta', turn_id: 't', segment: 0, offset: 3, text: '🚀 now. Fast. ' },
    ],
  },
]

const evidence = { commit: stamp, sources, cases: [] }
for (const item of cases) {
  let cursor
  const admitted = [], seals = [], parts = [], snapshots = []
  for (const op of item.ops) {
    if (op.kind === 'delta') {
      const hasStamp = typeof op.turn_id === 'string' && Number.isInteger(op.segment)
      if (!hasStamp) {
        admitted.push(op.text)
        if (parts.length === 0) parts.push(op.text)
        else parts[parts.length - 1] += op.text
      } else {
        const s = { turnId: op.turn_id, segment: op.segment,
          ...(Number.isInteger(op.offset) ? { offset: op.offset } : {}) }
        const prev = cursor
        const result = admitSegmentDelta(cursor, s, op.text)
        cursor = result.cursor
        admitted.push(result.text)
        if (result.text) {
          // 同一 segment 的连续增量属于同一气泡，直接拼接；
          // 只有新 turn / 新 segment 才跨气泡换行。
          const newBubble = !prev || prev.turnId !== s.turnId || s.segment > prev.segment
          if (newBubble || parts.length === 0) parts.push(result.text)
          else parts[parts.length - 1] += result.text
        }
      }
    } else {
      const result = admitSegmentSeal(cursor, { turnId: op.turn_id, segment: op.segment })
      cursor = result.cursor
      seals.push(result.fresh)
      if (result.fresh && !op.already_streamed) {
        admitted.push(op.text)
        parts.push(op.text) // seal 关闭旧气泡，interim 正文另起一个气泡
      }
    }
    snapshots.push(parts.join('\n\n'))
  }
  evidence.cases.push({
    name: item.name,
    ops: item.ops,
    admitted,
    seals,
    pendingTexts: snapshots,
    finalText: snapshots.at(-1) ?? '',
    commentary: await capture(snapshots),
  })
}

writeFileSync(
  new URL('../app/test/live/segment_identity.json', import.meta.url),
  JSON.stringify(evidence, null, 2) + '\n',
)
console.log(`cases=${evidence.cases.length}`)
