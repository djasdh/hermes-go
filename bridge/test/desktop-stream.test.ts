import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import {
  acceptExecutionEvent,
  executionAdmission,
} from '../../third_party/hermes-desktop/execution-authority.ts'
import { DesktopStream } from '../src/desktop-stream.ts'

interface GoldenSegment {
  type: string
  payload: Record<string, unknown>
  output: Record<string, unknown> | null
}

interface GoldenAuthority {
  input: Record<string, unknown>
  accepted: boolean
  admission: string | null
}

interface GoldenSnapshot {
  profile: string
  value: Record<string, unknown>
}

const golden = JSON.parse(
  readFileSync(new URL('./desktop-golden.json', import.meta.url), 'utf8')
) as {
  authority: GoldenAuthority[]
  segments: GoldenSegment[][]
  snapshots: GoldenSnapshot[]
}

function deepFreeze<T>(value: T): T {
  if (value && typeof value === 'object' && !Array.isArray(value)) {
    for (const item of Object.values(value as Record<string, unknown>)) {
      deepFreeze(item)
    }
  } else if (Array.isArray(value)) {
    for (const item of value) {
      deepFreeze(item)
    }
  }

  return Object.freeze(value)
}

test('无 session_id 的普通事件原样深拷贝通过，不修改原始事件或载荷', () => {
  const stream = new DesktopStream()
  const event = deepFreeze({
    type: 'status.update',
    payload: { nested: { value: 1 }, list: [{ ok: true }] },
  })

  const accepted = stream.accept(event, 'default')

  assert.notEqual(accepted, null)
  assert.deepEqual(accepted, event)
  assert.notEqual(accepted, event)
  assert.notEqual(accepted!.payload, event.payload)
  assert.notEqual(
    (accepted!.payload as Record<string, unknown>).nested,
    event.payload.nested
  )
  assert.equal(event.payload.nested.value, 1)
})

test('segments golden 输出逐项对齐；UTF-16 裁剪时 offset 同步到新文本起点', () => {
  const offsetsBySequence: number[][] = []

  golden.segments.forEach((frames, sequenceIndex) => {
    const stream = new DesktopStream()
    const sessionId = `segments-${sequenceIndex}`
    const offsets: number[] = []

    frames.forEach((frame, frameIndex) => {
      const event = deepFreeze({
        type: frame.type,
        session_id: sessionId,
        payload: structuredClone(frame.payload),
      })
      const accepted = stream.accept(event, 'default')

      if (frame.output === null) {
        assert.equal(accepted, null, `sequence ${sequenceIndex} frame ${frameIndex}`)
        return
      }

      assert.ok(accepted, `sequence ${sequenceIndex} frame ${frameIndex}`)
      assert.notEqual(accepted, event)
      assert.equal(accepted!.type, frame.type)

      const actualPayload = accepted!.payload as Record<string, unknown>
      const { offset: actualOffset, ...actualRest } = actualPayload
      const { offset: goldenOffset, ...goldenRest } = frame.output

      // golden 的 output 保留“原始 offset + 官方返回的 text”，先对齐文本与其余字段，
      // 再单独断言同步调整后的 UTF-16 坐标。
      assert.deepEqual(actualRest, goldenRest)

      if ('offset' in frame.output) {
        const originalOffset = frame.payload.offset as number
        const originalText = frame.payload.text as string
        const admittedText = frame.output.text as string
        const expectedOffset = originalOffset + (originalText.length - admittedText.length)

        assert.equal(actualOffset, expectedOffset, `sequence ${sequenceIndex} frame ${frameIndex}`)
        assert.equal(goldenOffset, originalOffset)
        offsets.push(actualOffset as number)
      } else {
        assert.equal(actualOffset, undefined)
      }

      // 原始事件及载荷保持冻结前的输入值。
      assert.equal(event.payload.text, frame.payload.text)
      assert.equal(event.payload.offset, frame.payload.offset)
    })

    offsetsBySequence.push(offsets)
  })

  // 第三组：'🍃早' 覆盖 UTF-16 [0,3)，offset=2 的 '早安' 与已应用内容重叠，只剩 '安'，起点应为 3。
  assert.deepEqual(offsetsBySequence[2], [0, 3])
})

test('authority golden 与纯官方 acceptExecutionEvent 一致；序列去重作为额外层独立验证', () => {
  // 纯官方录制基线：不经过 DesktopStream 的序列层。
  const authorities = new Map()
  golden.authority.forEach((step, index) => {
    const accepted = acceptExecutionEvent(
      authorities,
      String(step.input.session_id),
      String(step.input.type),
      step.input
    )
    assert.equal(accepted, step.accepted, `golden authority step ${index}`)
    assert.equal(executionAdmission(step.input), step.admission, `golden admission step ${index}`)
  })

  // DesktopStream 同时启用 authority 与序列层，对 golden 帧的放行结果仍应一致。
  const stream = new DesktopStream()
  golden.authority.forEach((step, index) => {
    const input = deepFreeze(structuredClone(step.input))
    const accepted = stream.accept(input, 'default')
    assert.equal(accepted !== null, step.accepted, `stream authority step ${index}`)
    if (accepted) {
      assert.notEqual(accepted, input)
      assert.deepEqual(input, step.input)
    }
  })

  // 独立层断言：同一 replay_epoch 的 seq 去重、新 epoch 重置计数、旧 epoch 不得回滚。
  const sequenced = new DesktopStream()
  const event = (seq: number, epoch = 'epoch-1', profileText = 'x') => ({
    type: 'message.delta',
    session_id: 'seq-session',
    replay_epoch: epoch,
    seq,
    payload: { text: profileText },
  })

  assert.ok(sequenced.accept(event(1), 'alpha'))
  assert.equal(sequenced.accept(event(1), 'alpha'), null, '重复 seq 丢弃')
  assert.ok(sequenced.accept(event(2), 'alpha'))
  assert.equal(sequenced.accept(event(1), 'alpha'), null, '已回退的旧 seq 丢弃')
  assert.ok(sequenced.accept(event(1, 'epoch-2'), 'alpha'), '新 epoch 从 seq=1 重新计数')
  assert.equal(sequenced.accept(event(1, 'epoch-2'), 'alpha'), null)
  assert.equal(sequenced.accept(event(3, 'epoch-1'), 'alpha'), null, '旧 epoch 迟到帧不回滚')
  assert.ok(sequenced.accept(event(1, 'epoch-1'), 'beta'), '跨 profile 序号状态隔离')
})

test('被 authority 拒绝的新 epoch 迟到帧不会退役当前序列 epoch', () => {
  const stream = new DesktopStream()
  const base = {
    session_id: 'fence-seq',
    authority_epoch: 2,
    execution_generation: 2,
  }

  assert.ok(
    stream.accept(
      {
        ...base,
        type: 'message.start',
        replay_epoch: 'epoch-2',
        seq: 1,
        payload: { turn_id: 'turn-1' },
      },
      'p'
    )
  )

  // 未建立的 epoch 上的 late finalizer 被官方 authority 拒绝，序列层不能因此退役 epoch-2。
  assert.equal(
    stream.accept(
      {
        ...base,
        type: 'message.complete',
        authority_epoch: 3,
        replay_epoch: 'epoch-3',
        seq: 1,
        payload: {},
      },
      'p'
    ),
    null
  )

  assert.ok(
    stream.accept(
      {
        ...base,
        type: 'message.delta',
        replay_epoch: 'epoch-2',
        seq: 2,
        payload: { text: 'still-live', segment: 0, offset: 0, turn_id: 'turn-1' },
      },
      'p'
    )
  )
})

test('生命周期按官方围栏过滤，同 turn 重发 start 不重置分片光标', () => {
  const stream = new DesktopStream()
  const send = (event: Record<string, unknown>) =>
    stream.accept({ session_id: 'life', ...event }, 'p')

  assert.ok(send({ type: 'message.start', authority_epoch: 1, execution_generation: 9 }))
  assert.equal(
    send({
      type: 'session.info',
      authority_epoch: 1,
      execution_generation: 8,
      payload: { running: false },
    }),
    null
  )
  assert.equal(send({ type: 'message.complete', payload: {} }), null)
  assert.ok(
    send({
      type: 'session.info',
      authority_epoch: 2,
      execution_generation: 1,
      payload: { running: true },
    })
  )
  assert.equal(
    send({ type: 'message.complete', authority_epoch: 1, execution_generation: 10 }),
    null
  )
  assert.ok(
    send({
      type: 'session.info',
      authority_epoch: 2,
      execution_generation: 1,
      payload: { running: false },
    })
  )
  assert.equal(
    send({
      type: 'session.info',
      authority_epoch: 2,
      execution_generation: 1,
      payload: { running: true },
    }),
    null
  )

  const segment = new DesktopStream()
  const streamEvent = (event: Record<string, unknown>) =>
    segment.accept({ session_id: 'turns', replay_epoch: 'e', ...event }, 'p')
  const delta = (seq: number, text: string, offset: number, turnId = 'turn-a', seg = 0) =>
    streamEvent({
      type: 'message.delta',
      seq,
      payload: { text, segment: seg, offset, turn_id: turnId },
    })

  assert.ok(
    streamEvent({ type: 'message.start', seq: 1, payload: { turn_id: 'turn-a' } })
  )
  assert.ok(delta(2, 'abc', 0))
  // 同一 turn 重发 start 不能把已经应用的 segment/end 清零。
  assert.equal(streamEvent({ type: 'message.start', seq: 3, payload: { turn_id: 'turn-a' } }), null)
  assert.equal(delta(4, 'abc', 0), null)
  assert.equal(delta(5, 'bc', 1), null)
  const next = delta(6, 'next', 0, 'turn-a', 1)
  assert.ok(next)
  assert.equal((next!.payload as Record<string, unknown>).text, 'next')

  // 新 turn 由 turn_id 自然建立新光标。
  assert.ok(
    streamEvent({ type: 'message.start', seq: 7, payload: { turn_id: 'turn-b' } })
  )
  assert.ok(delta(8, 'abc', 0, 'turn-b'))
})

test('restore 使用 last_sequence 水位并恢复活跃 generation；迟到或旧 epoch 快照返回 false', () => {
  const stream = new DesktopStream()
  const snapshot = {
    session_id: 'restore-chat',
    stored_session_id: 'restore-chat',
    messages: [],
    message_count: 0,
    running: true,
    authority_epoch: 2,
    replay_epoch: 'epoch-1',
    last_sequence: 10,
    subscription_id: 'sub-1',
    revision: 5,
    execution_generation: 7,
    pending: [],
    prompts: [],
    info: {
      desktop_protocol: 'hermes-gateway-v1',
      replay_epoch: 'epoch-1',
      last_sequence: 10,
      execution_generation: 7,
      running: true,
      revision: 5,
    },
  }

  assert.equal(stream.restore(snapshot, 'p'), true)

  const delta = (seq: number, extra: Record<string, unknown> = {}) => ({
    type: 'message.delta',
    session_id: 'restore-chat',
    authority_epoch: 2,
    execution_generation: 7,
    replay_epoch: 'epoch-1',
    seq,
    payload: { text: 'streamed', segment: 0, offset: 10, turn_id: 'turn-live' },
    ...extra,
  })

  // 快照已经包含 last_sequence 及之前的状态。
  assert.equal(stream.accept(delta(10), 'p'), null)
  assert.equal(stream.accept(delta(9), 'p'), null)

  // 活跃流（最新 generation、running=true）在恢复后可以继续收到同 generation 的输出。
  const live = stream.accept(delta(11), 'p')
  assert.ok(live)
  assert.deepEqual(live!.payload, {
    text: 'streamed',
    segment: 0,
    offset: 10,
    turn_id: 'turn-live',
  })
  assert.equal(stream.accept(delta(11), 'p'), null)

  // 迟到的旧 revision / generation / last_sequence 快照不得回退状态。
  assert.equal(
    stream.restore(
      { ...snapshot, revision: 4, execution_generation: 6, authority_epoch: 1, last_sequence: 8 },
      'p'
    ),
    false
  )
  assert.equal(stream.restore({ ...snapshot, last_sequence: 9 }, 'p'), false)

  // 新的后端 epoch / generation 快照可以推进，并退役旧 epoch。
  assert.equal(
    stream.restore(
      {
        ...snapshot,
        revision: 6,
        execution_generation: 8,
        authority_epoch: 3,
        replay_epoch: 'epoch-2',
        last_sequence: 2,
      },
      'p'
    ),
    true
  )
  assert.equal(stream.accept(delta(12), 'p'), null, '旧 epoch 事件被挡在序列层')
  assert.equal(
    stream.accept(
      delta(2, {
        authority_epoch: 3,
        execution_generation: 8,
        replay_epoch: 'epoch-2',
      }),
      'p'
    ),
    null
  )
  const resumed = stream.accept(
    {
      type: 'message.delta',
      session_id: 'restore-chat',
      authority_epoch: 3,
      execution_generation: 8,
      replay_epoch: 'epoch-2',
      seq: 3,
      payload: { text: 'fresh', segment: 0, offset: 0, turn_id: 'turn-restored' },
    },
    'p'
  )
  assert.ok(resumed)
  assert.equal((resumed!.payload as Record<string, unknown>).text, 'fresh')
  assert.equal(
    stream.restore(
      { ...snapshot, revision: 5, execution_generation: 7, authority_epoch: 2, last_sequence: 10 },
      'p'
    ),
    false
  )
})

test('旧快照无 replay_epoch 时不阻挡新 epoch 的快照与增量', () => {
  const stream = new DesktopStream()
  // 旧后端快照带 last_sequence 但没有 replay_epoch，是 restore 显式支持的形态。
  assert.equal(
    stream.restore({ session_id: 'legacy', revision: 5, execution_generation: 1, last_sequence: 10 }, 'p'),
    true,
  )
  // 新 replay_epoch 的 seq 从 0 重新计数：较新的快照不能被旧水位误判为过期。
  assert.equal(
    stream.restore(
      { session_id: 'legacy', replay_epoch: 'epoch-new', revision: 6, execution_generation: 2, last_sequence: 0 },
      'p',
    ),
    true,
  )

  const events = new DesktopStream()
  events.restore({ session_id: 'legacy', revision: 5, execution_generation: 1, last_sequence: 10 }, 'p')
  const delta = (seq: number, text: string) => ({
    session_id: 'legacy', replay_epoch: 'epoch-new', seq, type: 'message.delta',
    payload: { text, segment: 0, offset: 0, turn_id: 'turn-new' },
  })
  assert.ok(events.accept(delta(1, 'first'), 'p'), '新 epoch 的首帧不能被旧水位丢弃')
  assert.equal(events.accept(delta(1, 'first'), 'p'), null, '重复帧仍需去重')
  assert.ok(events.accept(delta(2, 'second'), 'p'))
})

test('restore 兼容缺可选字段的快照，并恢复最新 generation 的活跃流', () => {
  const compatible = new DesktopStream()
  assert.equal(
    compatible.restore(
      { session_id: 'compat', revision: 1, execution_generation: 2, prompts: [], pending: [] },
      'p'
    ),
    true
  )
  assert.equal(
    compatible.restore(
      { session_id: 'compat', revision: 1, execution_generation: 2, prompts: [], pending: [] },
      'p'
    ),
    true
  )
  assert.equal(compatible.restore({ revision: 2 }, 'p'), false)

  const wrapped = new DesktopStream()
  assert.equal(
    wrapped.restore(
      {
        type: 'session.info',
        session_id: 'wrapped',
        payload: {
          replay_epoch: 'wrapped-epoch',
          last_sequence: 3,
          revision: 1,
          execution_generation: 1,
          authority_epoch: 1,
          running: true,
        },
      },
      'p'
    ),
    true
  )
  assert.equal(
    wrapped.accept(
      {
        type: 'message.complete',
        session_id: 'wrapped',
        authority_epoch: 1,
        execution_generation: 1,
        replay_epoch: 'wrapped-epoch',
        seq: 3,
        payload: {},
      },
      'p'
    ),
    null
  )

  const inherited = new DesktopStream()
  const inheritedBase = {
    session_id: 'inherited-chat',
    authority_epoch: 1,
    replay_epoch: 'old-epoch',
  }
  assert.ok(
    inherited.accept(
      {
        ...inheritedBase,
        type: 'message.start',
        execution_generation: 2,
        seq: 1,
        payload: { turn_id: 'old-turn' },
      },
      'p'
    )
  )
  assert.ok(
    inherited.accept(
      {
        ...inheritedBase,
        type: 'message.complete',
        execution_generation: 2,
        seq: 2,
        payload: { text: 'old' },
      },
      'p'
    )
  )
  // 缺 authority_epoch 的兼容快照仍要把最新 generation 的活跃流从 terminal 恢复。
  assert.equal(
    inherited.restore(
      {
        session_id: 'inherited-chat',
        execution_generation: 3,
        replay_epoch: 'new-epoch',
        last_sequence: 0,
        revision: 2,
        running: true,
      },
      'p'
    ),
    true
  )
  assert.ok(
    inherited.accept(
      {
        session_id: 'inherited-chat',
        authority_epoch: 1,
        execution_generation: 3,
        replay_epoch: 'new-epoch',
        seq: 1,
        type: 'message.delta',
        payload: { text: 'resumed', segment: 0, offset: 0, turn_id: 'new-turn' },
      },
      'p'
    )
  )

  const active = new DesktopStream()
  const base = {
    session_id: 'active-chat',
    authority_epoch: 1,
    replay_epoch: 'active-epoch',
  }
  assert.equal(
    active.restore(
      {
        session_id: 'active-chat',
        authority_epoch: 1,
        execution_generation: 3,
        replay_epoch: 'active-epoch',
        last_sequence: 4,
        revision: 2,
        running: true,
      },
      'p'
    ),
    true
  )
  assert.ok(
    active.accept(
      { ...base, type: 'message.start', execution_generation: 3, seq: 5, payload: { turn_id: 't' } },
      'p'
    )
  )
  assert.ok(
    active.accept(
      {
        ...base,
        type: 'message.complete',
        execution_generation: 3,
        seq: 6,
        payload: { text: 'done' },
      },
      'p'
    )
  )
  // 新 generation 的活跃快照恢复后，同 generation 的流事件继续放行。
  assert.equal(
    active.restore(
      {
        session_id: 'active-chat',
        authority_epoch: 1,
        execution_generation: 4,
        replay_epoch: 'active-epoch',
        last_sequence: 6,
        revision: 3,
        running: true,
      },
      'p'
    ),
    true
  )
  const resumed = active.accept(
    {
      ...base,
      type: 'message.delta',
      execution_generation: 4,
      seq: 7,
      payload: { text: 'ok', segment: 0, offset: 0, turn_id: 't2' },
    },
    'p'
  )
  assert.ok(resumed)
  assert.equal(
    active.restore(
      {
        session_id: 'active-chat',
        authority_epoch: 1,
        execution_generation: 3,
        replay_epoch: 'active-epoch',
        last_sequence: 5,
        revision: 2,
        running: false,
      },
      'p'
    ),
    false
  )
  assert.ok(
    active.accept(
      {
        ...base,
        type: 'message.delta',
        execution_generation: 4,
        seq: 8,
        payload: { text: 'more', segment: 0, offset: 2, turn_id: 't2' },
      },
      'p'
    )
  )
})

test('按 profile+session 隔离状态；重建 DesktopStream 实例相互隔离', () => {
  const stream = new DesktopStream()
  const sameEvent = (extra: Record<string, unknown> = {}) => ({
    type: 'message.delta',
    session_id: 'same',
    payload: { text: 'hello', segment: 0, offset: 0, turn_id: 'turn-a' },
    ...extra,
  })

  const alpha = stream.accept(sameEvent({ replay_epoch: 'e', seq: 5 }), 'alpha')
  const beta = stream.accept(sameEvent({ replay_epoch: 'e', seq: 5 }), 'beta')
  assert.ok(alpha)
  assert.ok(beta)
  assert.equal(stream.accept(sameEvent({ replay_epoch: 'e', seq: 5 }), 'alpha'), null)
  assert.equal(stream.accept(sameEvent({ replay_epoch: 'e', seq: 5 }), 'beta'), null)

  // 分片游标也不跨 profile 共享。
  const cursorStream = new DesktopStream()
  const segment = {
    type: 'message.delta',
    session_id: 'same',
    payload: { text: 'hello', segment: 0, offset: 0, turn_id: 'turn-a' },
  }
  assert.ok(cursorStream.accept(segment, 'alpha'))
  assert.ok(cursorStream.accept(segment, 'beta'))
  assert.equal(cursorStream.accept(segment, 'alpha'), null)
  assert.equal(cursorStream.accept(segment, 'beta'), null)

  // authority 也不跨 profile：alpha 已 terminal，beta 同 epoch/generation 的 start 仍应放行。
  const authorityStream = new DesktopStream()
  const stamped = (type: string) => ({
    type,
    session_id: 'same',
    authority_epoch: 1,
    execution_generation: 2,
    payload: {},
  })
  assert.ok(authorityStream.accept(stamped('message.start'), 'alpha'))
  assert.ok(authorityStream.accept(stamped('message.complete'), 'alpha'))
  assert.ok(authorityStream.accept(stamped('message.start'), 'beta'))

  // golden 快照：同名 session 的 alpha rev4/gen2 与 beta rev20/gen9 各自独立判定新鲜度。
  const snapshotStream = new DesktopStream()
  const [alphaSnapshot, betaSnapshot] = golden.snapshots
  assert.equal(snapshotStream.restore(alphaSnapshot.value, alphaSnapshot.profile), true)
  assert.equal(snapshotStream.restore(betaSnapshot.value, betaSnapshot.profile), true)
  assert.equal(snapshotStream.restore(alphaSnapshot.value, alphaSnapshot.profile), true)
  assert.equal(
    snapshotStream.restore({ ...alphaSnapshot.value, revision: 3, execution_generation: 1 }, 'alpha'),
    false
  )
  assert.equal(
    snapshotStream.restore({ ...betaSnapshot.value, revision: 21, execution_generation: 10 }, 'beta'),
    true
  )

  // 重建实例后不继承旧实例的游标、authority 或序号水位。
  const rebuilt = new DesktopStream()
  assert.ok(rebuilt.accept(sameEvent({ replay_epoch: 'e', seq: 5 }), 'alpha'))
})

test('会话缓存有界：最久未用的 session 状态会被淘汰', () => {
  const stream = new DesktopStream()
  const event = (sessionId: string) => ({
    type: 'tool.start',
    session_id: sessionId,
    replay_epoch: 'bounded-epoch',
    seq: 1,
    payload: {},
  })

  assert.ok(stream.accept(event('s0'), 'p'))
  assert.equal(stream.accept(event('s0'), 'p'), null)

  for (let index = 1; index <= 300; index += 1) {
    assert.ok(stream.accept(event(`s${index}`), 'p'))
  }

  // s0 已从有界缓存淘汰，重建状态后会再次接受同一序号。
  assert.ok(stream.accept(event('s0'), 'p'))
})
