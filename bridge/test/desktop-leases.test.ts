import assert from 'node:assert/strict'
import { test } from 'node:test'

import { DesktopLeases } from '../src/desktop-leases.ts'
import { BridgeError } from '../src/protocol.ts'

type Fields = Record<string, unknown>

interface RecordedCall {
  method: string
  params: Fields
}

interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T | PromiseLike<T>) => void
  reject: (reason?: unknown) => void
}

function deferred<T>(): Deferred<T> {
  let resolve!: Deferred<T>['resolve']
  let reject!: Deferred<T>['reject']
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function makeSnapshot(overrides: Fields = {}): Fields {
  return {
    session_id: 'rt-1',
    stored_session_id: 'stored-1',
    subscription_id: 'sub-1',
    revision: 1,
    execution_generation: 1,
    replay_epoch: 'epoch-1',
    last_sequence: 0,
    messages: [],
    prompts: [],
    info: {},
    ...overrides,
  }
}

function makeRequest(
  onCall: (method: string, params: Fields, index: number) => unknown | Promise<unknown>,
): { calls: RecordedCall[]; request: (method: string, params: Fields) => Promise<unknown> } {
  const calls: RecordedCall[] = []
  return {
    calls,
    async request(method, params) {
      const index = calls.length
      calls.push({ method, params: structuredClone(params) })
      return await onCall(method, params, index)
    },
  }
}

function defaultReply(method: string, params: Fields): unknown {
  if (method === 'session.resume') {
    return makeSnapshot({ session_id: 'rt-1', stored_session_id: String(params.session_id ?? 'stored-1') })
  }
  if (method === 'session.detach') {
    return {
      session_id: params.session_id,
      subscription_id: params.subscription_id,
      detached: true,
    }
  }
  return {}
}

test('多消费者共享同一 viewer：幂等注册、缓存快照、最后一个释放才 detach', async () => {
  const { calls, request } = makeRequest((method, params) => defaultReply(method, params))
  const leases = new DesktopLeases(request)

  const first = await leases.acquire('chat', { session_id: 'stored-1', profile: 'work' })
  assert.deepEqual(first, makeSnapshot())
  assert.deepEqual(calls, [{ method: 'session.resume', params: { session_id: 'stored-1', profile: 'work' } }])
  assert.equal(leases.has('work', 'stored-1'), true)
  assert.equal(leases.has('work', 'rt-1'), true)
  assert.equal(leases.has('default', 'stored-1'), false)

  // 另一个消费者用 runtime id 加入，复用同一个 viewer 和快照。
  const second = await leases.acquire('notify', { session_id: 'rt-1', profile: 'work' })
  assert.equal(second, first)
  // 同一消费者重复注册幂等。
  const duplicate = await leases.acquire('chat', { session_id: 'stored-1', profile: 'work' })
  assert.equal(duplicate, first)
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 1)

  assert.equal(await leases.release('chat', { session_id: 'stored-1', profile: 'work' }), undefined)
  assert.equal(leases.has('work', 'stored-1'), true)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)

  const detached = await leases.release('notify', { session_id: 'rt-1', profile: 'work' })
  assert.deepEqual(detached, { session_id: 'rt-1', subscription_id: 'sub-1', detached: true })
  assert.deepEqual(calls.at(-1), {
    method: 'session.detach',
    params: { session_id: 'rt-1', subscription_id: 'sub-1', end_reason: 'tui_close' },
  })
  assert.equal(leases.has('work', 'stored-1'), false)
  assert.equal(leases.has('work', 'rt-1'), false)

  // 重复 release 幂等，不再发送 detach。
  assert.equal(await leases.release('notify', { session_id: 'stored-1', profile: 'work' }), undefined)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 1)
})

test('Profile 与 DesktopLeases 实例隔离同 sid 的不同后端', async () => {
  const alpha = makeRequest((method, params) => {
    if (method === 'session.resume') {
      return makeSnapshot({
        session_id: `rt-${String(params.profile)}`,
        stored_session_id: String(params.session_id),
        subscription_id: `sub-${String(params.profile)}`,
      })
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(alpha.request)
  const otherBackend = makeRequest((method, params) => {
    if (method === 'session.resume') {
      return makeSnapshot({
        session_id: 'rt-other',
        stored_session_id: String(params.session_id),
        subscription_id: 'sub-other',
      })
    }
    return defaultReply(method, params)
  })
  const secondInstance = new DesktopLeases(otherBackend.request)

  await leases.acquire('chat', { session_id: 'same', profile: 'alpha' })
  await leases.acquire('chat', { session_id: 'same', profile: 'beta' })
  await secondInstance.acquire('chat', { session_id: 'same', profile: 'alpha' })
  assert.equal(alpha.calls.filter((call) => call.method === 'session.resume').length, 2)
  assert.equal(otherBackend.calls.length, 1)

  await leases.release('chat', { session_id: 'same', profile: 'alpha' })
  assert.equal(leases.has('alpha', 'same'), false)
  assert.equal(leases.has('beta', 'same'), true)
  assert.equal(secondInstance.has('alpha', 'same'), true)
  assert.deepEqual(alpha.calls.filter((call) => call.method === 'session.detach'), [{
    method: 'session.detach',
    params: { session_id: 'rt-alpha', subscription_id: 'sub-alpha', end_reason: 'tui_close' },
  }])

  await secondInstance.release('chat', { session_id: 'same', profile: 'alpha' })
  assert.equal(otherBackend.calls.at(-1)?.params.session_id, 'rt-other')
})

test('adopt 接管外部 create/resume 快照：重复注册幂等并映射 stored/runtime ID', async () => {
  const { calls, request } = makeRequest((method, params) => defaultReply(method, params))
  const leases = new DesktopLeases(request)
  const created = makeSnapshot({
    session_id: 'rt-created',
    stored_session_id: 'stored-created',
    subscription_id: 'sub-created',
  })

  leases.adopt('chat', { profile: 'work', cwd: '/workspace' }, created)
  leases.adopt('chat', { profile: 'work', cwd: '/workspace' }, created)
  assert.equal(calls.length, 0)
  assert.equal(leases.has('work', 'stored-created'), true)
  assert.equal(leases.has('work', 'rt-created'), true)

  const acquired = await leases.acquire('note', { session_id: 'stored-created', profile: 'work' })
  assert.equal(acquired, created)
  assert.equal(calls.length, 0)

  await leases.release('note', { session_id: 'stored-created', profile: 'work' })
  assert.equal(calls.length, 0)
  // 重复 adopt 不增加计数：chat 一释放就应 detach。
  await leases.release('chat', { session_id: 'rt-created', profile: 'work' })
  assert.equal(calls.length, 1)
  assert.deepEqual(calls[0], {
    method: 'session.detach',
    params: { session_id: 'rt-created', subscription_id: 'sub-created', end_reason: 'tui_close' },
  })
  assert.equal(leases.has('work', 'stored-created'), false)
})

test('acquire 失败不留下租约，后续可以重试；并发消费者共享失败结果', async () => {
  let attempt = 0
  const gate = deferred<Fields>()
  const { calls, request } = makeRequest((method, params) => {
    if (method !== 'session.resume') return defaultReply(method, params)
    attempt += 1
    if (attempt === 1) throw new Error('resume failed')
    if (attempt === 2) return gate.promise
    return makeSnapshot({ session_id: 'rt-ok', stored_session_id: String(params.session_id) })
  })
  const leases = new DesktopLeases(request)

  await assert.rejects(leases.acquire('a', { session_id: 's1', profile: 'p' }), /resume failed/)
  assert.equal(leases.has('p', 's1'), false)

  const first = leases.acquire('a', { session_id: 's2', profile: 'p' })
  const duplicate = leases.acquire('a', { session_id: 's2', profile: 'p' })
  const second = leases.acquire('b', { session_id: 's2', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 2)
  gate.reject(new Error('shared failure'))
  await assert.rejects(first, /shared failure/)
  await assert.rejects(duplicate, /shared failure/)
  await assert.rejects(second, /shared failure/)
  assert.equal(leases.has('p', 's2'), false)

  // 失败后的 session.resume 不会复用失败快照；第 3 次成功建立租约。
  const ok = await leases.acquire('a', { session_id: 's2', profile: 'p' })
  assert.equal((ok as Fields).session_id, 'rt-ok')
  assert.equal(leases.has('p', 's2'), true)
  await leases.release('a', { session_id: 's2', profile: 'p' })
})

test('suspend 保留意图清除失效订阅，reconnect 用 stored ID 恢复并更新 runtime 映射', async () => {
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      return resumeIndex === 1
        ? makeSnapshot({ session_id: 'rt-1', stored_session_id: 'stored-1', subscription_id: 'sub-1' })
        : makeSnapshot({ session_id: 'rt-2', stored_session_id: 'stored-1', subscription_id: 'sub-2', revision: 2 })
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)

  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  leases.suspend()
  assert.equal(leases.has('p', 'stored-1'), true)
  assert.equal(leases.has('p', 'rt-1'), true)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)

  // 并发 reconnect 只发出一次恢复请求。
  await Promise.all([leases.reconnect(), leases.reconnect()])
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 2)
  assert.deepEqual(calls.at(-1), {
    method: 'session.resume',
    params: { session_id: 'stored-1', profile: 'p' },
  })
  const snapshot = await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  assert.equal((snapshot as Fields).session_id, 'rt-2')
  assert.equal(leases.has('p', 'rt-2'), true)
  assert.equal(leases.has('p', 'rt-1'), false)

  await leases.release('chat', { session_id: 'stored-1', profile: 'p' })
  assert.deepEqual(calls.at(-1), {
    method: 'session.detach',
    params: { session_id: 'rt-2', subscription_id: 'sub-2', end_reason: 'tui_close' },
  })
})

test('reconnect 失败保留消费者意图，重试成功后恢复；其他会话不被一个失败阻塞', async () => {
  let failNextA = false
  let serves = 0
  const { request } = makeRequest((method, params) => {
    if (method !== 'session.resume') return defaultReply(method, params)
    serves += 1
    if (params.session_id === 'stored-a' && failNextA) {
      failNextA = false
      throw new Error('a failed')
    }
    return makeSnapshot({
      session_id: `rt-${String(params.session_id)}`,
      stored_session_id: String(params.session_id),
      subscription_id: `sub-${String(params.session_id)}`,
    })
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('a', { session_id: 'stored-a', profile: 'p' })
  await leases.acquire('b', { session_id: 'stored-b', profile: 'p' })
  leases.suspend()
  failNextA = true

  await assert.rejects(leases.reconnect(), /a failed/)
  assert.equal(leases.has('p', 'stored-a'), true)
  assert.equal(leases.has('p', 'stored-b'), true)
  const resumed = await leases.acquire('b', { session_id: 'stored-b', profile: 'p' })
  assert.equal((resumed as Fields).session_id, 'rt-stored-b')

  const before = serves
  await leases.reconnect()
  assert.equal(serves, before + 1, '只重试仍未恢复的 stored-a')
  await leases.release('a', { session_id: 'stored-a', profile: 'p' })
  await leases.release('b', { session_id: 'stored-b', profile: 'p' })
})

test('release 与重连竞态：等待重连快照后 detach 新订阅，不泄漏 viewer', async () => {
  const reconnectGate = deferred<Fields>()
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      if (resumeIndex === 1) {
        return makeSnapshot({ session_id: 'rt-1', stored_session_id: 'stored-1', subscription_id: 'sub-1' })
      }
      return reconnectGate.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)

  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  leases.suspend()
  const reconnecting = leases.reconnect()
  const releasing = leases.release('chat', {
    session_id: 'stored-1',
    profile: 'p',
    end_reason: 'mobile_close',
  })
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)

  reconnectGate.resolve(makeSnapshot({
    session_id: 'rt-2',
    stored_session_id: 'stored-1',
    subscription_id: 'sub-2',
    revision: 2,
  }))
  await reconnecting
  const detached = await releasing
  assert.deepEqual(detached, { session_id: 'rt-2', subscription_id: 'sub-2', detached: true })
  assert.deepEqual(calls.at(-1), {
    method: 'session.detach',
    params: { session_id: 'rt-2', subscription_id: 'sub-2', end_reason: 'mobile_close' },
  })
  assert.equal(leases.has('p', 'stored-1'), false)
  assert.equal(leases.has('p', 'rt-2'), false)
})

test('新消费者加入进行中的 reconnect 时共享恢复结果，之后仍由最后一个释放 detach', async () => {
  const gate = deferred<Fields>()
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      if (resumeIndex === 1) return makeSnapshot()
      return gate.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)

  await leases.acquire('a', { session_id: 'stored-1', profile: 'p' })
  leases.suspend()
  const reconnecting = leases.reconnect()
  const late = leases.acquire('b', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 2)
  gate.resolve(makeSnapshot({ session_id: 'rt-2', stored_session_id: 'stored-1', subscription_id: 'sub-2' }))
  await reconnecting
  assert.equal((await late as Fields).session_id, 'rt-2')
  await leases.release('a', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)
  await leases.release('b', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 1)
})

test('release 与初始 acquire 竞态：恢复完成后立即 detach，不留下无主 viewer', async () => {
  const gate = deferred<Fields>()
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') return gate.promise
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)

  const acquiring = leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  const releasing = leases.release('chat', { session_id: 'stored-1', profile: 'p', end_reason: null })
  gate.resolve(makeSnapshot())
  assert.deepEqual(await acquiring, makeSnapshot())
  const detached = await releasing
  assert.deepEqual(detached, { session_id: 'rt-1', subscription_id: 'sub-1', detached: true })
  assert.deepEqual(calls.at(-1), {
    method: 'session.detach',
    params: { session_id: 'rt-1', subscription_id: 'sub-1' },
  })
  assert.equal(leases.has('p', 'stored-1'), false)
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 1)
})

test('同一订阅 ID 被 gap/reconnect 复用时只刷新快照，不误 detach；并发 gap 合并', async () => {
  const gate = deferred<Fields>()
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      if (resumeIndex === 1) {
        return makeSnapshot({ revision: 1, subscription_id: 'sub-reused' })
      }
      return gate.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })

  const gapA = leases.gap('p', 'rt-1')
  const gapB = leases.gap('p', 'stored-1')
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 2)
  gate.resolve(makeSnapshot({ revision: 2, subscription_id: 'sub-reused' }))
  await Promise.all([gapA, gapB])
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)

  const refreshed = await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  assert.equal((refreshed as Fields).revision, 2)

  await leases.release('chat', { session_id: 'stored-1', profile: 'p' })
  assert.deepEqual(calls.filter((call) => call.method === 'session.detach'), [{
    method: 'session.detach',
    params: { session_id: 'rt-1', subscription_id: 'sub-reused', end_reason: 'tui_close' },
  }])
})

test('旧 detach 未完成时新 acquire 等待其结束再 resume，复用的订阅 ID 不会误删新租约', async () => {
  const firstDetach = deferred<Fields>()
  const secondDetach = deferred<Fields>()
  let detachIndex = 0
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      return makeSnapshot({
        session_id: 'rt-1',
        stored_session_id: 'stored-1',
        subscription_id: 'sub-same',
        revision: resumeIndex,
      })
    }
    if (method === 'session.detach') {
      detachIndex += 1
      return detachIndex === 1 ? firstDetach.promise : secondDetach.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('a', { session_id: 'stored-1', profile: 'p' })

  const releasing = leases.release('a', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 1)

  const acquiring = leases.acquire('b', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 1, '旧 detach 完成前不得先发 resume')

  firstDetach.resolve({ session_id: 'rt-1', subscription_id: 'sub-same', detached: true })
  await releasing
  const snapshot = await acquiring
  assert.equal((snapshot as Fields).revision, 2)
  assert.equal(calls.filter((call) => call.method === 'session.resume').length, 2)
  assert.equal(leases.has('p', 'stored-1'), true)

  const second = leases.release('b', { session_id: 'stored-1', profile: 'p' })
  secondDetach.resolve({ session_id: 'rt-1', subscription_id: 'sub-same', detached: true })
  await second
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 2)
})

test('迟到或被暂停的 resume 即使复用订阅 ID 也不得覆盖/清除新连接状态', async () => {
  const oldGap = deferred<Fields>()
  const freshReconnect = deferred<Fields>()
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      if (resumeIndex === 1) {
        return makeSnapshot({ session_id: 'rt-1', stored_session_id: 'stored-1', subscription_id: 'sub-reused' })
      }
      if (resumeIndex === 2) return oldGap.promise
      return freshReconnect.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })

  const gap = leases.gap('p', 'rt-1')
  leases.suspend()
  const reconnect = leases.reconnect()
  freshReconnect.resolve(makeSnapshot({
    session_id: 'rt-new',
    stored_session_id: 'stored-1',
    subscription_id: 'sub-reused',
    revision: 9,
  }))
  await reconnect
  await gap
  assert.equal((await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' }) as Fields).session_id, 'rt-new')

  oldGap.resolve(makeSnapshot({
    session_id: 'rt-old',
    stored_session_id: 'stored-1',
    subscription_id: 'sub-reused',
    revision: 1,
  }))
  await new Promise<void>((resolve) => setImmediate(resolve))
  const current = await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  assert.equal((current as Fields).session_id, 'rt-new')
  assert.equal((current as Fields).revision, 9)
  assert.equal(leases.has('p', 'rt-old'), false)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)
  await leases.release('chat', { session_id: 'stored-1', profile: 'p' })
})

test('旧 detach 的迟到结果不能清除 adopt 的新租约', async () => {
  const detachGate = deferred<Fields>()
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.detach') return detachGate.promise
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('a', { session_id: 'stored-1', profile: 'p' })
  const releasing = leases.release('a', { session_id: 'stored-1', profile: 'p' })

  const adopted = makeSnapshot({
    session_id: 'rt-1',
    stored_session_id: 'stored-1',
    subscription_id: 'sub-reused',
    revision: 5,
  })
  leases.adopt('b', { session_id: 'stored-1', profile: 'p' }, adopted)
  assert.equal(leases.has('p', 'stored-1'), true)

  detachGate.resolve({ session_id: 'rt-1', subscription_id: 'sub-reused', detached: true })
  await releasing
  assert.equal(leases.has('p', 'stored-1'), true)
  assert.equal(await leases.acquire('b', { session_id: 'stored-1', profile: 'p' }), adopted)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 1)
})

test('释放 end_reason：默认 tui_close、可覆盖、显式 null 省略', async () => {
  const { calls, request } = makeRequest((method, params) => defaultReply(method, params))
  const leases = new DesktopLeases(request)

  await leases.acquire('a', { session_id: 's1', profile: 'p' })
  await leases.release('a', { session_id: 's1', profile: 'p', end_reason: 'mobile_close' })
  assert.equal(calls.at(-1)?.params.end_reason, 'mobile_close')

  await leases.acquire('a', { session_id: 's2', profile: 'p' })
  await leases.release('a', { session_id: 's2', profile: 'p', end_reason: null })
  assert.equal(Object.prototype.hasOwnProperty.call(calls.at(-1)?.params, 'end_reason'), false)
})

test('gap 对未知会话无操作，失败抛出但保留现有租约', async () => {
  let failGap = false
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      if (failGap) throw new Error('gap resume failed')
      return makeSnapshot()
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)

  await leases.gap('p', 'missing')
  assert.equal(calls.length, 0)

  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  failGap = true
  await assert.rejects(leases.gap('p', 'rt-1'), /gap resume failed/)
  assert.equal(leases.has('p', 'stored-1'), true)
  assert.equal(await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' }) !== undefined, true)
  await leases.release('chat', { session_id: 'stored-1', profile: 'p' })
})

test('detach 失败仍清理本地租约，后续 acquire 可以重新建立 viewer', async () => {
  let failDetach = true
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      return makeSnapshot({ revision: resumeIndex })
    }
    if (method === 'session.detach' && failDetach) throw new Error('detach failed')
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  await assert.rejects(leases.release('chat', { session_id: 'stored-1', profile: 'p' }), /detach failed/)
  assert.equal(leases.has('p', 'stored-1'), false)

  failDetach = false
  const fresh = await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  assert.equal((fresh as Fields).revision, 2)
  await leases.release('chat', { session_id: 'stored-1', profile: 'p' })
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 2)
})

test('suspend 后直接 release 清除意图，不向断线前已失效的订阅发送 detach', async () => {
  const { calls, request } = makeRequest((method, params) => defaultReply(method, params))
  const leases = new DesktopLeases(request)
  await leases.acquire('chat', { session_id: 'stored-1', profile: 'p' })
  leases.suspend()
  assert.equal(leases.has('p', 'stored-1'), true)
  assert.equal(await leases.release('chat', { session_id: 'stored-1', profile: 'p' }), undefined)
  assert.equal(leases.has('p', 'stored-1'), false)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)
})

test('close 清理全部状态、拒绝未完成 acquire，且不发 detach', async () => {
  const gate = deferred<Fields>()
  let resumeIndex = 0
  const { calls, request } = makeRequest((method, params) => {
    if (method === 'session.resume') {
      resumeIndex += 1
      if (resumeIndex === 1) return makeSnapshot()
      return gate.promise
    }
    return defaultReply(method, params)
  })
  const leases = new DesktopLeases(request)
  await leases.acquire('a', { session_id: 'stored-1', profile: 'p' })

  const pending = leases.acquire('b', { session_id: 'stored-2', profile: 'p' })
  const rejected = assert.rejects(
    pending,
    (error: unknown) => error instanceof BridgeError && error.code === 'LEASE_CLOSED',
  )
  leases.close()
  await rejected
  assert.equal(leases.has('p', 'stored-1'), false)
  assert.equal(leases.has('p', 'stored-2'), false)
  assert.equal(calls.filter((call) => call.method === 'session.detach').length, 0)
  assert.equal(await leases.release('a', { session_id: 'stored-1', profile: 'p' }), undefined)
  await leases.reconnect()
  await leases.gap('p', 'stored-1')
  await assert.rejects(
    leases.acquire('a', { session_id: 'stored-1', profile: 'p' }),
    (error: unknown) => error instanceof BridgeError && error.code === 'LEASE_CLOSED',
  )
  gate.resolve(makeSnapshot({ session_id: 'rt-late', stored_session_id: 'stored-2' }))
  await new Promise<void>((resolve) => setImmediate(resolve))
  leases.close()
})
