import assert from 'node:assert/strict'
import { test, type TestContext } from 'node:test'

import { DesktopCore } from '../src/desktop-core.ts'
import type { GatewayClient } from '../src/official.ts'
import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'

async function setup(t: TestContext) {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  await harness.call('connect', { mode: 'direct', url: gateway.url })
  const request = (method: string, params: Record<string, unknown>) =>
    harness.call('desktop.request', { method, params })
  const flush = () => harness.call('gateway.request', { method: 'test.echo' })
  return { gateway, harness, request, flush }
}

test('新建会话（请求时无 sid）后的无 profile 事件归属到创建 Profile', async t => {
  const { gateway, request, flush } = await setup(t)
  const sid = 'created-work'
  gateway.reply = ({ method, params }) => {
    if (method === 'session.create') return {
      session_id: sid, stored_session_id: sid, revision: 0, execution_generation: 1,
      running: false, replay_epoch: 'create-epoch', last_sequence: 0, prompts: [], messages: [], info: {},
    }
    if (method === 'test.echo') return params
    if (method === 'approval.respond') return { prompt_id: params.prompt_id, status: 'resolved' }
  }
  await request('session.create', { profile: 'work', cwd: '/w' })
  gateway.emitEvent({ session_id: sid, authority_epoch: 1, execution_generation: 1,
    replay_epoch: 'create-epoch', seq: 1, type: 'approval.request',
    payload: { prompt_id: 'pc', choices: ['once'] } })
  await flush()
  await request('approval.respond', { session_id: sid, profile: 'work', prompt_id: 'pc', choice: 'once' })
  assert.equal(gateway.requests.at(-1)?.method, 'approval.respond')
})

test('同 sid 双 Profile 先后恢复后按已知 replay_epoch 精确路由，不按最近请求猜测', async t => {
  const { gateway, request, flush } = await setup(t)
  const sid = 'shared-two'
  gateway.reply = ({ method, params }) => {
    if (method !== 'session.resume') {
      if (method === 'approval.respond') return { prompt_id: params.prompt_id, status: 'resolved' }
      return
    }
    const profile = String(params.profile)
    return { session_id: sid, stored_session_id: sid, revision: 4, execution_generation: 2,
      running: false, replay_epoch: `epoch-${profile}`, last_sequence: 0, prompts: [], messages: [], info: {} }
  }
  await request('session.resume', { session_id: sid, profile: 'alpha' })
  await request('session.resume', { session_id: sid, profile: 'beta' })
  gateway.emitEvent({ session_id: sid, authority_epoch: 1, execution_generation: 2,
    replay_epoch: 'epoch-alpha', seq: 1, type: 'approval.request',
    payload: { prompt_id: 'p-alpha', choices: ['once'] } })
  await flush()
  await request('approval.respond', { session_id: sid, profile: 'alpha', prompt_id: 'p-alpha', choice: 'once' })
  assert.equal(gateway.requests.at(-1)?.params.prompt_id, 'p-alpha')
  assert.equal(gateway.requests.at(-1)?.params.execution_generation, 2)
})

test('失败或被拒请求不建立持久归属，后续事件不被污染', async t => {
  const { gateway, request, flush } = await setup(t)
  const sid = 'failed-sid'
  // session.resume 无 reply → FakeGateway 回 -32601 错误
  await assert.rejects(request('session.resume', { session_id: sid, profile: 'ghost' }))
  gateway.reply = ({ method, params }) =>
    method === 'approval.respond' ? { prompt_id: params.prompt_id, status: 'resolved' } : undefined
  gateway.emitEvent({ session_id: sid, authority_epoch: 1, execution_generation: 1,
    replay_epoch: 'after-fail', seq: 1, type: 'approval.request',
    payload: { prompt_id: 'p-fail', choices: ['once'] } })
  await flush()
  await assert.rejects(
    request('approval.respond', { session_id: sid, profile: 'ghost', prompt_id: 'p-fail', choice: 'once' }),
  )
})

test('同 sid 多 Profile 来源不唯一时不猜测归属，legacy 事件仍原样发布', async t => {
  const { gateway, harness, request, flush } = await setup(t)
  const sid = 's'
  gateway.reply = ({ method, params }) => {
    if (method !== 'session.resume') {
      if (method === 'approval.respond') return { prompt_id: params.prompt_id, status: 'resolved' }
      return
    }
    const replay_epoch = params.profile === 'alpha' ? 'epoch-alpha' : 'epoch-beta'
    return { session_id: sid, stored_session_id: sid, running: true, authority_epoch: 1,
      execution_generation: 2, revision: 1, last_sequence: 0, replay_epoch,
      prompts: [], messages: [], pending: [] }
  }
  await request('session.resume', { session_id: sid, profile: 'alpha' })
  await request('session.resume', { session_id: sid, profile: 'beta' })

  const mark = harness.mark()
  gateway.emitEvent({ session_id: sid, replay_epoch: 'unknown', seq: 1, type: 'approval.request',
    payload: { prompt_id: 'p', execution_generation: 2, choices: ['once'] } })
  await flush()

  const published = harness.messages.slice(mark).some(message => message.type === 'event'
    && message.event === 'gateway.event' && (message.data as { type?: string })?.type === 'approval.request')
  assert.equal(published, true, '未知来源的 legacy gateway.event 仍须原样发布')

  // 两个候选均无法唯一确定：不得拿最后一项 beta，也不得用 default 猜测分发。
  await assert.rejects(
    request('approval.respond', { session_id: sid, profile: 'beta', prompt_id: 'p', choice: 'once' }),
  )
  await assert.rejects(
    request('approval.respond', { session_id: sid, profile: 'alpha', prompt_id: 'p', choice: 'once' }),
  )
})

test('缓冲帧按缓存时归属释放，不受释放时全局映射变化影响', async t => {
  const resolvers: Array<(v: unknown) => void> = []
  const client = {
    request: () => new Promise<unknown>(resolve => { resolvers.push(resolve) }),
  } as unknown as GatewayClient
  const core = new DesktopCore(client, () => {})
  const sessions = (core as unknown as { sessions: { event: (e: unknown, p: string) => void } }).sessions
  const seenProfiles: string[] = []
  const originalEvent = sessions.event.bind(sessions)
  sessions.event = (ev, profile) => {
    seenProfiles.push(profile)
    originalEvent(ev, profile)
  }
  const tick = () => new Promise<void>(resolve => setImmediate(resolve))
  const snap = (epoch: string, last: number, revision: number) => ({
    session_id: 's', stored_session_id: 's', replay_epoch: epoch, last_sequence: last,
    revision, execution_generation: 1, prompts: [], messages: [], info: {}, running: false,
  })

  const afterAlpha: Array<() => void> = []
  const alpha = core.request('session.resume', { session_id: 's', profile: 'alpha' }, undefined, true, afterAlpha)
  await tick()
  assert.equal(resolvers.length, 1)

  // 恢复期事件到达：此时只有 alpha 候选，归属固定为 alpha。
  core.event({ type: 'approval.request', session_id: 's', replay_epoch: 'r-alpha', seq: 2,
    payload: { prompt_id: 'p', choices: ['once'] } })

  const afterBeta: Array<() => void> = []
  const beta = core.request('session.resume', { session_id: 's', profile: 'beta' }, undefined, true, afterBeta)
  await tick()
  assert.equal(resolvers.length, 2)

  // beta 先成功结算写入 beta 归属；alpha 的缓冲帧释放时仍须保留 alpha 归属。
  resolvers[1](snap('r-beta', 0, 2))
  await beta
  afterBeta.forEach(r => r())
  resolvers[0](snap('r-alpha', 1, 1))
  await alpha
  afterAlpha.forEach(r => r())

  assert.deepEqual(seenProfiles, ['alpha'])
})
