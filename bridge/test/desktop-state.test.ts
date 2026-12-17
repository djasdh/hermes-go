import assert from 'node:assert/strict'
import { test } from 'node:test'

import { DesktopState, type DesktopStateOptions } from '../src/desktop-state.ts'

const sleep = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms))

function message(id: string, text = id) {
  return { id, role: 'assistant', parts: [{ type: 'text', text }] }
}

function createState(stored: string | null, extra: Record<string, any> = {}) {
  return {
    storedSessionId: stored,
    messages: [] as Array<Record<string, any>>,
    busy: false,
    awaitingResponse: false,
    streamId: null as string | null,
    streamTurnId: null as string | null,
    turnLive: false,
    turnStartedAt: null as number | null,
    needsInput: false,
    interimBoundaryPending: false,
    ...extra,
  }
}

function setup(overrides: {
  create?: DesktopStateOptions['create']
  apply?: DesktopStateOptions['apply']
  referenced?: DesktopStateOptions['referenced']
} = {}) {
  const changes: Array<Record<string, unknown>> = []
  const applied: Array<{ state: Record<string, any>; event: Record<string, any> }> = []
  const options: DesktopStateOptions = {
    create: overrides.create ?? (stored => createState(stored)),
    apply: overrides.apply ?? ((state, event) => {
      applied.push({ state, event })
      const payload = event.payload ?? {}
      if (event.type === 'noop') return state
      if (event.type === 'message.delta') {
        const messages = state.messages as Array<Record<string, any>>
        const id = String(payload.id ?? 'assistant')
        const delta = String(payload.text ?? '')
        const last = messages.at(-1)
        if (last && last.id === id) {
          const text = String(last.parts?.[0]?.text ?? '') + delta
          const nextLast = { ...last, parts: [{ type: 'text', text }] }
          return { ...state, busy: true, messages: [...messages.slice(0, -1), nextLast] }
        }
        return {
          ...state,
          busy: true,
          messages: [...messages, message(id, delta)],
        }
      }
      if (event.type === 'message.complete') {
        return { ...state, busy: false, awaitingResponse: false, turnLive: false, streamId: null }
      }
      if (event.type === 'busy-event') {
        return { ...state, busy: true, turnLive: true, turnStartedAt: payload.turnStartedAt }
      }
      if (event.type === 'needs-input') {
        return { ...state, needsInput: true }
      }
      if (payload.patch && typeof payload.patch === 'object') {
        return { ...state, ...payload.patch }
      }
      return { ...state }
    }),
    publish: change => changes.push(change),
    referenced: overrides.referenced ?? (() => false),
  }
  const state = new DesktopState(options)
  return { state, changes, applied, options }
}

function patch(change: Record<string, unknown>) {
  return change.patch as Record<string, unknown>
}

test('snapshot 首次发布 baseVersion=0，消息使用 messageStart/messageTail 且与 patch 同层', () => {
  const { state, changes } = setup()
  const m1 = message('m1', 'hello')
  state.snapshot('alpha', {
    session_id: 'runtime-1',
    stored_session_id: 'stored-1',
    running: false,
    info: { cwd: '/workspace', model: 'model-x', provider: 'provider-y', revision: 3 },
    chatMessages: [m1],
  })

  assert.equal(changes.length, 1)
  const change = changes[0]
  assert.equal(change.profile, 'alpha')
  assert.equal(change.session_id, 'runtime-1')
  assert.equal(change.stored_session_id, 'stored-1')
  assert.equal(change.version, 1)
  assert.equal(change.baseVersion, 0)
  assert.equal(change.messageStart, 0)
  assert.deepEqual(change.messageTail, [m1])
  assert.equal('messages' in patch(change), false)
  assert.equal(patch(change).cwd, '/workspace')
  assert.equal(patch(change).model, 'model-x')
  assert.equal(patch(change).provider, 'provider-y')
  assert.equal(patch(change).busy, false)

  const read = state.read('alpha', 'runtime-1')
  assert.ok(read)
  assert.equal(read.profile, 'alpha')
  assert.equal(read.session_id, 'runtime-1')
  assert.equal(read.stored_session_id, 'stored-1')
  assert.equal(read.version, 1)
  assert.deepEqual(read.state.messages, [m1])
  assert.equal(read.state.busy, false)

  const byStored = state.read('alpha', 'stored-1')
  assert.ok(byStored)
  assert.equal(byStored.session_id, 'runtime-1')
  assert.equal(byStored.stored_session_id, 'stored-1')
  assert.equal(byStored.version, 1)
})

test('snapshot 无 chatMessages 保留旧消息；有 chatMessages 包括空数组时替换', () => {
  const { state, changes } = setup()
  const oldMessages = [message('old', 'old')]
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: oldMessages,
  })
  assert.equal(changes.length, 1)

  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    info: { cwd: '/next' },
  })
  assert.equal(changes.length, 2)
  assert.equal(changes[1].messageStart, undefined)
  assert.equal(changes[1].messageTail, undefined)
  assert.equal(patch(changes[1]).cwd, '/next')
  assert.deepEqual(state.read('p', 's')?.state.messages, oldMessages)

  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [],
  })
  assert.equal(changes.length, 3)
  assert.equal(changes[2].messageStart, 0)
  assert.deepEqual(changes[2].messageTail, [])
  assert.deepEqual(state.read('p', 's')?.state.messages, [])
})

test('snapshot 使用官方恢复忙闲判定：旧 busy 可被 running=false 清除，恢复期间新回合 busy 保留', () => {
  const { state, changes } = setup()

  state.snapshot('p', {
    session_id: 'stale',
    stored_session_id: 'stored-stale',
    running: true,
    turn_started_at: 10,
    chatMessages: [message('a')],
  })
  assert.equal(state.read('p', 'stale')?.state.busy, true)

  // 无事件介入：快照里的旧 busy 与基线一致，running=false 应清除陈旧 busy。
  state.snapshot('p', {
    session_id: 'stale',
    stored_session_id: 'stored-stale',
    running: false,
  })
  assert.equal(state.read('p', 'stale')?.state.busy, false)
  const staleVersion = state.read('p', 'stale')?.version

  // 新建一个空闲基线，再在恢复期间收到新回合事件。
  state.snapshot('p', {
    session_id: 'live',
    stored_session_id: 'stored-live',
    running: false,
    chatMessages: [message('b')],
  })
  state.event('p', {
    type: 'busy-event',
    session_id: 'live',
    payload: { turnStartedAt: 20_000 },
  })
  state.snapshot('p', {
    session_id: 'live',
    stored_session_id: 'stored-live',
    running: false,
  })
  assert.equal(state.read('p', 'live')?.state.busy, true, '恢复期间新到的回合不得被旧 running=false 回退')
  assert.equal(state.read('p', 'live')?.state.turnStartedAt, 20_000)

  // running=true 始终采用快照忙态。
  state.snapshot('p', {
    session_id: 'fresh',
    stored_session_id: 'stored-fresh',
    running: true,
    turn_started_at: 5,
  })
  assert.equal(state.read('p', 'fresh')?.state.busy, true)
  assert.equal(state.read('p', 'fresh')?.state.turnStartedAt, 5_000)

  assert.ok((staleVersion ?? 0) >= 2)
  assert.ok(changes.length >= 5)
})

test('event 调 apply，顶层 patch 只发变化；apply 返回同一引用不发布', () => {
  const { state, changes, applied } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [message('u', 'q')],
  })
  const baselineChanges = changes.length

  const event = { type: 'noop', session_id: 's', payload: {} }
  state.event('p', event)
  assert.equal(applied.length, 1)
  assert.equal(changes.length, baselineChanges)

  state.event('p', {
    type: 'custom',
    session_id: 's',
    payload: { patch: { cwd: '/changed' } },
  })
  assert.equal(changes.length, baselineChanges + 1)
  const change = changes.at(-1)!
  assert.equal(change.version, 2)
  assert.equal(change.baseVersion, 1)
  assert.deepEqual(patch(change), { cwd: '/changed' })
  assert.equal('messageStart' in change, false)
  assert.equal(state.read('p', 's')?.state.cwd, '/changed')
})

test('update 合并顶层 patch，立即发布，并处理 stored ID 轮换', () => {
  const { state, changes } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st-1',
    running: false,
    chatMessages: [message('m')],
  })
  const start = changes.length
  state.update('p', 's', { needsInput: true, cwd: '/new' })
  assert.equal(changes.length, start + 1)
  const change = changes.at(-1)!
  assert.equal(change.version, 2)
  assert.equal(change.baseVersion, 1)
  assert.deepEqual(patch(change), { needsInput: true, cwd: '/new' })
  assert.equal(state.read('p', 's')?.version, 2)
  assert.equal(state.read('p', 's')?.state.needsInput, true)

  // 同值更新不产生新版本。
  state.update('p', 's', { needsInput: true })
  assert.equal(changes.length, start + 1)
  assert.equal(state.read('p', 's')?.version, 2)

  state.update('p', 'st-1', { storedSessionId: 'st-2' })
  assert.equal(state.read('p', 'st-1'), null)
  const rotated = state.read('p', 'st-2')
  assert.ok(rotated)
  assert.equal(rotated.session_id, 's')
  assert.equal(rotated.stored_session_id, 'st-2')
  const rotationChange = changes.at(-1)!
  assert.equal(rotationChange.stored_session_id, 'st-2')
  assert.equal(patch(rotationChange).storedSessionId, 'st-2')
})

test('profile/runtime 隔离，相同 runtime 与 stored ID 互不串台', () => {
  const { state, changes } = setup()
  state.snapshot('alpha', {
    session_id: 'same',
    stored_session_id: 'stored',
    running: false,
    chatMessages: [message('alpha')],
  })
  state.snapshot('beta', {
    session_id: 'same',
    stored_session_id: 'stored',
    running: false,
    chatMessages: [message('beta')],
  })
  assert.deepEqual(state.read('alpha', 'stored')?.state.messages.map((m: any) => m.id), ['alpha'])
  assert.deepEqual(state.read('beta', 'stored')?.state.messages.map((m: any) => m.id), ['beta'])
  assert.equal(changes[0].profile, 'alpha')
  assert.equal(changes[1].profile, 'beta')
  assert.equal(changes[0].version, 1)
  assert.equal(changes[1].version, 1)

  state.update('alpha', 'same', { cwd: '/alpha' })
  assert.equal(state.read('alpha', 'same')?.state.cwd, '/alpha')
  assert.equal(state.read('beta', 'same')?.state.cwd, undefined)
  assert.equal(state.read('beta', 'same')?.version, 1)
})

test('messages 增量按公共前缀生成 messageStart/messageTail，支持替换与截断', () => {
  const { state, changes } = setup()
  const m1 = message('1', 'one')
  const m2 = message('2', 'two')
  const m3 = message('3', 'three')
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [m1, m2, m3],
  })

  const m3b = message('3', 'three-b')
  state.update('p', 's', { messages: [m1, m2, m3b] })
  const replaced = changes.at(-1)!
  assert.equal(replaced.messageStart, 2)
  assert.deepEqual(replaced.messageTail, [m3b])
  assert.equal('messages' in patch(replaced), false)
  assert.deepEqual(patch(replaced), {})

  state.update('p', 's', { messages: [m1] })
  const truncated = changes.at(-1)!
  assert.equal(truncated.messageStart, 1)
  assert.deepEqual(truncated.messageTail, [])
  assert.deepEqual(state.read('p', 's')?.state.messages, [m1])
})

test('流式事件 30ms 合并，终态与交互立即发送', async () => {
  const { state, changes } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [message('u', 'q')],
  })
  const initial = changes.length

  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'a' } })
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'b' } })
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'c' } })
  assert.equal(changes.length, initial, '30ms 窗口内不立即发布')
  await sleep(65)
  assert.equal(changes.length, initial + 1, '多次流式更新合并为一次发布')
  const streamed = changes.at(-1)!
  assert.equal(streamed.version, 2)
  assert.equal(streamed.baseVersion, 1)
  assert.equal(streamed.messageStart, 1)
  assert.deepEqual(streamed.messageTail, [message('a', 'abc')])
  assert.equal(state.read('p', 's')?.version, 2)
  assert.deepEqual(state.read('p', 's')?.state.messages.at(-1), message('a', 'abc'))

  // 终态立即发送，且包含此前尚未发布的流式变化。
  const beforeTerminal = changes.length
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'x', text: 'x' } })
  state.event('p', { type: 'message.complete', session_id: 's', payload: {} })
  assert.equal(changes.length, beforeTerminal + 1)
  const terminal = changes.at(-1)!
  assert.equal(terminal.version, 3)
  assert.equal(terminal.baseVersion, 2)
  assert.equal(patch(terminal).busy, false)
  await sleep(50)
  assert.equal(changes.length, beforeTerminal + 1, '终态后旧定时器不得再发布')

  // 交互态即便以流式事件到达也立即发送。
  const beforeInteraction = changes.length
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'x', text: 'y' } })
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'x', text: 'z' } })
  state.event('p', { type: 'needs-input', session_id: 's', payload: {} })
  assert.equal(changes.length, beforeInteraction + 1)
  assert.equal(patch(changes.at(-1)!).needsInput, true)
})

test('read 返回最新状态并与已发布 patch 水位一致', async () => {
  const { state, changes } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [message('u', 'q')],
  })
  const initial = changes.length
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'hello' } })
  assert.equal(changes.length, initial, '流式变化尚未到 30ms')

  const read = state.read('p', 's')
  assert.ok(read)
  assert.equal(changes.length, initial + 1, 'read 同步水位前先发布待合并变化')
  assert.equal(read.version, changes.at(-1)!.version)
  assert.equal(read.state.messages.at(-1)?.parts[0].text, 'hello')
  await sleep(50)
  assert.equal(changes.length, initial + 1, 'read 后无旧定时器重复发布')
})

test('close 取消全部旧定时器并销毁状态，后续调用不再发布', async () => {
  const { state, changes } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [message('u', 'q')],
  })
  const before = changes.length
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'late' } })
  state.close()
  assert.equal(state.read('p', 's'), null)
  await sleep(60)
  assert.equal(changes.length, before)

  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'after' } })
  state.snapshot('p', { session_id: 's2', stored_session_id: 'st2', running: true, chatMessages: [message('x')] })
  state.update('p', 's2', { cwd: '/closed' })
  await sleep(40)
  assert.equal(changes.length, before)
  assert.equal(state.read('p', 's2'), null)
})

test('使用官方缓存默认上限（24 条），淘汰时清理 stored 反向索引并尊重 referenced', () => {
  let protectedId: string | null = null
  const { state, changes } = setup({
    referenced: (_profile, id) => id === protectedId || id === 'stored-0',
  })
  const total = 26
  for (let index = 0; index < total; index += 1) {
    const runtimeId = `runtime-${index}`
    if (index === 0) protectedId = runtimeId
    state.snapshot('default', {
      session_id: runtimeId,
      stored_session_id: `stored-${index}`,
      running: false,
      chatMessages: [message(`m-${index}`)],
    })
  }
  assert.ok(changes.length >= total)

  // 官方法：超 24 条时淘汰最旧且未被引用的 settled 会话；被 referenced 保护的保留。
  const protectedRead = state.read('default', 'runtime-0')
  assert.ok(protectedRead, '被引用的条目不得淘汰')
  assert.equal(state.read('default', 'stored-0')?.session_id, 'runtime-0')
  assert.ok(state.read('default', 'runtime-25'), '最新条目保留')
  assert.ok(state.read('default', 'stored-25'), 'stored ID 查询保留')
  assert.equal(state.read('default', 'runtime-1'), null)
  assert.equal(state.read('default', 'stored-1'), null, '淘汰后旧的 stored 映射必须清理')
  assert.ok(state.read('default', 'runtime-2'), '受保护条目不计入官方淘汰候选，24 条上限只剩一次淘汰')
  assert.ok(state.read('default', 'stored-2'))
  assert.ok(changes.length >= total)
})

test('同一连接淘汰后完整重建，快照与事件两条路径均延续各自 Profile 的发布水位', () => {
  const { state, changes } = setup()
  const snapshot = (id: string) => ({ session_id: id, stored_session_id: `stored-${id}`,
    running: false, chatMessages: [message(id)] })
  state.snapshot('work', snapshot('s'))
  state.update('work', 's', { title: '旧标题' })
  const evict = () => {
    for (let i = 0; i < 26; i++) state.snapshot('work', snapshot(`other-${i}`))
    assert.equal(state.read('work', 's'), null)
  }
  evict()
  state.snapshot('other', snapshot('s'))
  assert.equal(state.read('other', 's')?.version, 1)
  state.snapshot('work', snapshot('s'))
  const rebuilt = changes.at(-1)!
  assert.equal(rebuilt.baseVersion, 0)
  assert.equal(rebuilt.version, 3)
  assert.equal(rebuilt.messageStart, 0)
  assert.deepEqual(rebuilt.messageTail, [message('s')])
  assert.equal(state.read('work', 'stored-s')?.version, 3)
  assert.equal(state.read('work', 's')?.state.title, undefined)
  state.update('work', 's', { title: '新标题' })
  assert.equal(changes.at(-1)?.baseVersion, 3)
  assert.equal(changes.at(-1)?.version, 4)
  evict()
  state.event('work', { session_id: 's', type: 'message.delta', payload: { text: '新回合' } })
  assert.equal(state.read('work', 's')?.version, 5)
  assert.equal(changes.at(-1)?.baseVersion, 0)
  state.close()
  const fresh = setup().state
  fresh.snapshot('work', snapshot('s'))
  assert.equal(fresh.read('work', 's')?.version, 1)
  fresh.close()
})

test('snapshot 立即发送并清除旧流式定时器；不修改输入对象', async () => {
  const { state, changes } = setup()
  state.snapshot('p', {
    session_id: 's',
    stored_session_id: 'st',
    running: false,
    chatMessages: [message('u', 'q')],
  })
  const before = changes.length
  state.event('p', { type: 'message.delta', session_id: 's', payload: { id: 'a', text: 'pending' } })

  const snapshotInput = {
    session_id: 's',
    stored_session_id: 'st',
    running: true,
    info: { cwd: '/snap' },
    chatMessages: [message('fresh')],
  }
  const frozen = structuredClone(snapshotInput)
  state.snapshot('p', snapshotInput)
  assert.deepEqual(snapshotInput, frozen)
  assert.equal(changes.length, before + 1)
  assert.equal(patch(changes.at(-1)!).cwd, '/snap')
  assert.equal(patch(changes.at(-1)!).busy, true)
  assert.deepEqual(changes.at(-1)!.messageTail, [message('fresh')])
  assert.equal(changes.at(-1)!.messageStart, 0)
  await sleep(50)
  assert.equal(changes.length, before + 1)
})
