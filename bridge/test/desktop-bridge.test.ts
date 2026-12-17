import { test, type TestContext } from 'node:test'
import assert from 'node:assert/strict'
import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'
import golden from './desktop-golden.json' with { type: 'json' }

async function connect(t: TestContext) {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  const options = { mode: 'direct', url: gateway.url }
  await harness.call('connect', options)
  const request = (method: string, params: Record<string, unknown>) => harness.call('desktop.request', { method, params })
  const flush = () => harness.call('desktop.request', { method: 'test.echo' })
  return { gateway, harness, options, request, flush }
}

test('Desktop 执行帧和分片经 WebSocket 与 Bridge 后对齐锁定录制', async t => {
  const { gateway, harness, flush } = await connect(t)
  for (const { input } of golden.authority) gateway.emitEvent(input)
  for (const [i, entries] of golden.segments.entries()) {
    for (const { type, payload } of entries) gateway.emitEvent({ type, session_id: `s${i}`, payload })
  }
  await flush()
  const events = harness.messages.flatMap(m => m.type === 'event' && m.event === 'trace.gateway'
    ? [m.data as { type: string; session_id: string; seq: number; payload: { text?: string; offset?: number } }] : [])
  assert.deepEqual(events.filter(e => e.session_id === 'shared').map(e => [e.type, e.seq]),
    golden.authority.filter(e => e.accepted).map(e => [e.input.type, e.input.seq]))
  for (const [i, entries] of golden.segments.entries()) {
    assert.deepEqual(events.filter(e => e.session_id === `s${i}`).map(e => [e.type, e.payload.text]),
      entries.flatMap(e => e.output ? [[e.type, e.output.text]] : []))
  }
  assert.equal(events.find(e => e.payload?.text === '安')?.payload.offset, 3)
})

test('移动端直接使用 Desktop 投影，断开后相同会话不可沿用旧授权', async t => {
  const { gateway, harness, options, request } = await connect(t)
  gateway.reply = ({ method, params }) => {
    if (method === 'session.resume') return {
      ...golden.snapshots.find(s => s.profile === params.profile)!.value, running: true,
      replay_epoch: 'a', last_sequence: 0, authority_epoch: 1,
    }
    if (method === 'approval.respond') return { prompt_id: params.prompt_id, status: 'resolved' }
  }
  for (const { profile } of golden.snapshots) {
    const snapshot = await harness.call('desktop.request', {
      method: 'session.resume', params: { session_id: 'same', profile },
    }) as Record<string, unknown>
    assert.ok(Array.isArray(snapshot.open_requests))
    assert.equal((snapshot.desktopState as any).profile, profile)
  }
  const decisions = golden.requests.filter(r => r.method === 'approval.respond').slice(0, 2)
  for (const { method, params, prepared } of decisions) {
    await request(method, params)
    assert.deepEqual(gateway.requests.at(-1), { method, params: prepared })
  }
  await harness.call('disconnect')
  await harness.call('connect', options)
  const { method, params } = decisions[0]
  await assert.rejects(request(method, params))
  assert.equal(gateway.requests.filter(r => r.method === method).length, 2)
})

test('同会话恢复合并，快照先于增量，未覆盖的事件和真实请求各投递一次', async t => {
  const { gateway, harness, request } = await connect(t)
  const session_id = 'live'
  const stamp = { session_id, replay_epoch: 'r', authority_epoch: 2, execution_generation: 3 }
  gateway.reply = ({ method }) => {
    if (method !== 'session.resume') return
    for (const seq of [5, 6]) {
      gateway.emitEvent({ ...stamp, type: 'message.delta', payload: { text: `片段${seq}` }, seq })
    }
    return { ...stamp, stored_session_id: 'stored', revision: 7, last_sequence: 5, running: true,
      messages: [{ role: 'assistant', content: '片段5' }], prompts: [],
      open_requests: [{ id: 'q', method: 'clarify', params: { session_id } }] }
  }
  const start = harness.mark()
  const answers = await Promise.all([request('session.resume', { session_id }), request('session.resume', { session_id })])
  assert.deepEqual(answers[0], answers[1])
  assert.equal(gateway.requests.filter(r => r.method === 'session.resume').length, 1)
  const messages = harness.messages.slice(start)
  assert.equal(messages.filter(m => m.type === 'event' && m.event === 'desktop.server_request').length, 1)
  assert.deepEqual(messages.flatMap(m => {
    if (m.type === 'result') return ['快照']
    if (m.type === 'event' && m.event === 'trace.gateway') return [(m.data as { payload: { text: string } }).payload.text]
    return []
  }), ['快照', '快照', '片段6'])
})

test('恢复失败仍释放期间收到的事件，其他 Profile 不被延迟', async t => {
  const { gateway, harness, request } = await connect(t)
  gateway.reply = ({ method }) => {
    if (method !== 'session.resume') return
    for (const profile of ['alpha', 'beta']) {
      gateway.emitEvent({ session_id: 'same', profile, type: 'message.delta', payload: { text: profile } })
    }
  }
  const start = harness.mark()
  await assert.rejects(request('session.resume', { session_id: 'same', profile: 'alpha' }))
  assert.deepEqual(harness.messages.slice(start).filter(m => m.type !== 'event' || m.event === 'trace.gateway').map(m => m.type === 'event'
    ? (m.data as { profile: string }).profile : m.type), ['beta', 'error', 'alpha'])
})

test('Desktop 创建、提交、审批、修改及恢复使用同一个官方客户端', async t => {
  const { gateway, request, flush } = await connect(t)
  const session_id = 'sess-test'
  const prompt_id = 'a-1'
  gateway.reply = ({ method, params }) => {
    if (method === 'prompt.submit') return { ref: { session_id, profile_id: 'default' }, admission_id: 'accepted', status: 'started' }
    if (method === 'approval.respond') return { prompt_id, status: 'resolved' }
    if (method === 'session.mutate') return { session_id, revision: 8, operation: params.operation }
  }
  await request('session.create', { cwd: '/workspace' })
  const submitted = await request('prompt.submit', { session_id, text: '你好', submission_id: 'input-1' })
  assert.equal((submitted as { admission_id: string }).admission_id, 'accepted')
  assert.equal(gateway.requests.at(-1)?.params.input_id, 'input-1')
  const stamp = { session_id, execution_generation: 2, authority_epoch: 1 }
  gateway.emitEvent({ ...stamp, type: 'message.start', payload: { turn_id: 't' } })
  gateway.emitEvent({ ...stamp, type: 'session.info', payload: { running: true, revision: 7 } })
  gateway.emitEvent({ ...stamp, type: 'approval.request', payload: { prompt_id, choices: ['once'] } })
  await flush()
  await request('approval.respond', { session_id, prompt_id, choice: 'once' })
  assert.deepEqual(gateway.requests.at(-1)?.params, { session_id, prompt_id, execution_generation: 2, choice: 'once' })
  gateway.emitEvent({ ...stamp, type: 'approval.settled', payload: { prompt_id } })
  await flush()
  await assert.rejects(request('approval.respond', { session_id, prompt_id, choice: 'once' }))
  await request('session.title', { session_id, title: '新标题' })
  assert.equal(gateway.requests.at(-1)?.method, 'session.mutate')
  assert.equal(gateway.requests.at(-1)?.params.expected_revision, 7)
})

test('命名 Profile 事件归属到请求 Profile：审批可响应，快照先于增量', async t => {
  const { gateway, harness, request } = await connect(t)
  const session_id = 'work-session'
  const profile = 'work'
  gateway.reply = ({ method }) => {
    if (method !== 'session.resume') {
      if (method === 'approval.respond') return { prompt_id: 'p', status: 'resolved' }
      return
    }
    // 真实网关事件不带 profile 字段，Profile 只能由请求声明推断。
    gateway.emitEvent({ session_id, authority_epoch: 1, execution_generation: 2,
      replay_epoch: 'e', seq: 1, type: 'session.info', payload: { running: true, revision: 7 } })
    gateway.emitEvent({ session_id, authority_epoch: 1, execution_generation: 2,
      replay_epoch: 'e', seq: 2, type: 'approval.request', payload: { prompt_id: 'p', choices: ['once'] } })
    return { session_id, stored_session_id: session_id, revision: 7, execution_generation: 2,
      running: true, replay_epoch: 'e', last_sequence: 1, prompts: [], messages: [], info: {} }
  }
  const start = harness.mark()
  await request('session.resume', { session_id, profile })
  const messages = harness.messages.slice(start)
  const resultIndex = messages.findIndex(m => m.type === 'result')
  const approvalIndex = messages.findIndex(m => m.type === 'event' && m.event === 'trace.gateway'
    && (m.data as { type?: string })?.type === 'approval.request')
  assert.ok(resultIndex >= 0 && approvalIndex > resultIndex, '审批事件应在快照结果之后发布')
  await request('approval.respond', { session_id, profile, prompt_id: 'p', choice: 'once' })
  assert.equal(gateway.requests.at(-1)?.method, 'approval.respond')
  assert.equal(gateway.requests.at(-1)?.params.execution_generation, 2)
})
