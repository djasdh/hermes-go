// 黑盒录制只调用锁定版 Desktop 的公开接口，不加载 Bridge 或手机端实现。
import { readFileSync, writeFileSync } from 'node:fs'
import { acceptExecutionEvent, executionAdmission } from '../../third_party/hermes-desktop/execution-authority.ts'
import { admitSegmentDelta, admitSegmentSeal, segmentStamp, type SegmentCursor } from '../../third_party/hermes-desktop/segment-identity.ts'
import { CanonicalDesktopProtocol } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { singleFlightSessionResume } from '../../third_party/hermes-desktop/single-flight-resume.ts'

const frames = JSON.parse(readFileSync(new URL('../../third_party/hermes-desktop/execution-authority.frames.json', import.meta.url), 'utf8'))
const { epoch1: first, epoch2: second } = frames
const authorities = new Map()
const authority = [...first.frames, ...second.frames, ...second.idle_mutation_frames,
  ...second.paused_cancel_frames, ...first.frames.slice(1)].map(({ params }) => ({
  input: params,
  accepted: acceptExecutionEvent(authorities, params.session_id, params.type, params),
  admission: executionAdmission(params),
}))

// segment-identity-replay.test.tsx 的分片、重发与跨段重复；追加 UTF-16 重叠样本。
const commentary = 'Commentary before the tool, streamed once.'
const final = 'A different final answer.'
const delta = (text: string, segment: number, offset: number) => ({ text, segment, offset, turn_id: 'turn-a' })
const seal = (segment: number) => ({ text: commentary, segment, already_streamed: true, turn_id: 'turn-a' })
const excerpt = [delta(commentary.slice(0, 10), 0, 0), delta(commentary.slice(10), 0, 10), seal(0)]
const segments = [
  [...excerpt, ...excerpt, delta(final, 1, 0)],
  [delta(commentary, 0, 0), seal(0), delta(commentary, 1, 0), seal(1), delta(final, 2, 0)],
  [delta('🍃早', 0, 0), delta('早安', 0, 2), delta('🍃早安', 0, 0)],
].map(inputs => {
  let cursor: SegmentCursor | undefined
  return inputs.map(payload => {
    const stamp = segmentStamp(payload)!
    if ('already_streamed' in payload) {
      const result = admitSegmentSeal(cursor, stamp)
      cursor = result.cursor
      return { type: 'message.interim', payload, output: result.fresh ? payload : null }
    }
    const result = admitSegmentDelta(cursor, stamp, payload.text)
    cursor = result.cursor
    return { type: 'message.delta', payload, output: result.text ? { ...payload, text: result.text } : null }
  })
})

// canonical-prompt-owner.test.ts：同名会话、不同 Profile、同一审批 ID。
const protocol = new CanonicalDesktopProtocol()
const snapshots = [['alpha', 4, 2], ['beta', 20, 9]].map(([profile, revision, execution_generation]) => ({
  profile, value: { session_id: 'same', revision, execution_generation,
    prompts: [{ kind: 'approval', prompt_id: 'same-prompt-id', execution_generation }],
    pending: [{ admission_id: 'same-admission-id', status: 'unknown', execution_generation: Number(execution_generation) - 1 }] },
}))
for (const { profile, value } of snapshots) {
  protocol.result('session.resume', { session_id: 'same', profile }, structuredClone(value))
}
const requests = []
const ids = new Map<unknown, number>()
for (const profile of ['alpha', 'beta', 'alpha']) {
  for (const [method, extra] of [
    ['session.title', { title: 'next' }], ['session.interrupt', {}],
    ['approval.respond', { prompt_id: 'same-prompt-id', choice: 'once' }],
    ['prompt.resolve_unknown', { admission_id: 'same-admission-id' }],
  ] as const) {
    const params = { session_id: 'same', profile, ...extra }
    const prepared = { ...protocol.prepare(method, params) }
    if (prepared.request_id) {
      if (!ids.has(prepared.request_id)) ids.set(prepared.request_id, ids.size)
      prepared.request_id = `request-${ids.get(prepared.request_id)}`
    }
    requests.push({ method, params, wire: protocol.wire(method, prepared), prepared })
  }
}

// single-flight-resume.test.ts：一轮并发中，相同后端的同一会话合并，其他独立。
const inputs = [['backend-a', 'stored-shared'], ['backend-a', 'stored-shared'],
  ['backend-b', 'stored-shared'], ['backend-a', 'stored-b']]
let count = 0
const results = await Promise.all(inputs.map(([connectionId, id]) => singleFlightSessionResume(id,
  async () => ({ session_id: `rt-${++count}` }), { scope: { connectionId, profile: 'default' } })))
const output = JSON.stringify({ authority, segments, snapshots, requests, flights: { inputs, results, count } }, null, 2) + '\n'
const file = new URL('../test/desktop-golden.json', import.meta.url)
if (process.argv.includes('--write')) writeFileSync(file, output)
else if (readFileSync(file, 'utf8') !== output) throw new Error('官方录制结果与锁定数据不符')
console.log(`执行帧 ${authority.length}，分片序列 ${segments.length}，请求 ${requests.length}，并发恢复 ${results.length} → ${count}`)
