import assert from 'node:assert/strict'
import { test, type TestContext } from 'node:test'
import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'

const target = { session_id: 'r1', profile: 'work' }
const stamp = { ...target, replay_epoch: 'replay-1', execution_generation: 5, authority_epoch: 1 }
const base = { ...stamp, subscription_id: 'viewer', stored_session_id: 's1', last_sequence: 0, revision: 2,
  running: false, messages: [], prompts: [], pending: [], info: {} }
type Row = Record<string, any>

async function fixture(t: TestContext, token = '') {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const h = new BridgeHarness()
  t.after(async () => { await h.bridge.shutdown(); await gateway.stop() })
  const connect = () => h.call('connect', { mode: 'direct', url: gateway.url + token }) as Promise<Row>
  const { epoch } = await connect()
  const request = (method: string, params: Row = target, options: Row = {}) =>
    h.call('desktop.request', { method, params, ...options }) as Promise<Row>
  const state = (params: Row = target) => h.call('desktop.state', params) as Promise<Row>
  const emit = (type: string, payload: Row, seq: number) => gateway.emitEvent({ ...stamp, seq, type, payload })
  const flush = () => request('test.echo', {})
  return { gateway, h, epoch, connect, request, state, emit, flush }
}

test('手机请求只接受租约内会话，拒绝跨 profile 与错误方法', async t => {
  const { gateway, request } = await fixture(t)
  gateway.reply = ({ method }) => method === 'session.resume' ? base : undefined
  await request('session.resume')
  const send = (params: Row) => gateway.sendServerRequest('plugin.request', {
    ...target, plugin: 'hermes-phone', name: 'phone.call', ...params,
  }).response
  assert.equal((await send({ profile: 'other' })).error?.code, -32600)
  assert.equal((await send({ session_id: 'unheld' })).error?.code, -32600)
  assert.equal((await send({ name: 'not.phone' })).error?.code, -32602)
})

test('消费同一 viewer：重读获得最新水位，退出页面后后台跟到终态才释放', async t => {
  const { gateway, h, request, state, emit, flush, epoch } = await fixture(t)
  gateway.reply = ({ method }) => {
    if (method === 'session.resume') return { ...base, running: true }
    if (method === 'session.detach') return { detached: true }
  }
  const start = await h.call('desktop.subscribe', { ...target, session_id: 's1' }) as Row
  assert.equal(start.epoch, epoch)
  assert.equal(start.session_id, 'r1')
  emit('message.start', { turn_id: 'turn' }, 1)
  emit('message.delta', { turn_id: 'turn', segment: 0, offset: 0, text: '片段' }, 2)
  await flush()
  const latest = await h.call('desktop.subscribe', { ...target, consumer: 'notification' }) as Row
  assert.ok(latest.version > start.version)
  assert.equal(latest.state.messages.at(-1).parts.at(-1).text, '片段')
  assert.deepEqual(await state({ ...target, session_id: 's1' }), latest)
  assert.equal(await state({ ...target, profile: 'other' }), null)
  await request('session.detach')
  await h.call('desktop.unsubscribe', { ...target, consumer: 'notification' })
  assert.equal(gateway.requests.filter(r => r.method === 'session.detach').length, 0)
  emit('message.complete', { text: '片段完成' }, 3)
  await flush()
  await flush()
  assert.equal(gateway.requests.filter(r => r.method === 'session.resume').length, 1)
  assert.deepEqual(gateway.requests.filter(r => r.method === 'session.detach').map(r => r.params),
    [{ session_id: 'r1', subscription_id: 'viewer', profile: 'work' }])
  const last = await state()
  assert.equal(last.state.busy, false)
  const changes = h.messages.flatMap(m => m.type === 'event' && m.event === 'desktop.changed' ? [m.data as Row] : [])
  let messages: Row[] = []
  for (const [index, frame] of changes.entries()) {
    assert.equal(frame.baseVersion, index)
    assert.equal(frame.epoch, epoch)
    if (frame.messageTail) messages = [...messages.slice(0, frame.messageStart), ...frame.messageTail]
  }
  assert.equal(changes.length, last.version)
  assert.deepEqual(messages, last.state.messages)
})

test('重拨按 stored id 恢复，旧卡片不能回复新连接，合成与真实请求各自结算', async t => {
  const { gateway, h, epoch, request, state } = await fixture(t)
  gateway.reply = ({ method }) => {
    if (method === 'session.resume') return { ...base, running: true, prompts: [{ kind: 'approval',
      execution_generation: 5, prompt_id: 'p1', command: 'ls', choices: ['once', 'deny'] }] }
    if (method === 'approval.respond') return { prompt_id: 'p1', status: 'resolved' }
  }
  const initial = (await request('session.resume')).desktopState
  const answer = { ...initial.state.prompts[0], ...target, epoch, answer: 'once' }
  assert.equal(answer.requestId, null)
  gateway.dropConnections()
  await h.waitForEvent('desktop.changed', (data: any) => data.epoch !== epoch && data.patch.prompts?.length === 1)
  const resumed = await state()
  assert.notEqual(resumed.epoch, epoch)
  assert.deepEqual(gateway.requests.filter(r => r.method === 'session.resume').map(r => r.params.session_id), ['r1', 's1'])
  assert.equal((await h.callError('desktop.answer', answer)).code, 'STALE_CONNECTION')
  assert.equal(await h.call('desktop.answer', { ...answer, epoch: resumed.epoch }), true)
  assert.deepEqual((await state()).state.prompts, [])
  const server = gateway.sendServerRequest('approval', { ...target, command: 'ls', request_id: 'real', choices: ['once', 'deny'] })
  await h.waitForEvent('desktop.changed', (data: any) => data.patch.prompts?.[0]?.requestId === server.id)
  const prompt = (await state()).state.prompts[0]
  assert.equal(await h.call('desktop.answer', { ...prompt, ...target, epoch: resumed.epoch, answer: 'deny' }), true)
  assert.deepEqual((await server.response).result, { choice: 'deny' })
  assert.deepEqual((await state()).state.prompts, [])
})

test('提交失败显式重试、准入与输入分离，迟到 queued 回执不会复活已退休的卡片', async t => {
  const { gateway, h, request, state, emit, connect } = await fixture(t)
  let attempt = 0
  gateway.reply = ({ method, params }) => {
    if (method === 'session.resume') return base
    if (method !== 'prompt.submit') return
    if (++attempt === 1) return { ref: { session_id: 'other' }, admission_id: 'wrong', status: 'started' }
    if (params.queued) {
      emit('session.info', { pending: [{ admission_id: 'q', input_id: params.submission_id, text: '排队', status: 'queued' }] }, 1)
      emit('session.info', { pending: [] }, 2)
      return { ref: target, admission_id: 'q', status: 'queued' }
    }
    return { ref: target, admission_id: 'a', status: 'started', user_row_id: 23 }
  }
  await request('session.resume')
  await assert.rejects(request('prompt.submit', { ...target, text: '重试' }))
  await h.call('disconnect')
  await connect()
  await request('session.resume')
  const pending = await h.call('desktop.pending', target) as Row[]
  assert.equal(attempt, 1)
  assert.equal(pending.length, 1)
  const result = await request('prompt.submit', pending[0].params, { display: '展示' })
  assert.equal(result.submission_id, pending[0].id)
  assert.notEqual(result.submission_id, result.admission_id)
  assert.deepEqual(await h.call('desktop.pending', target), [])
  const sent = (await state()).state
  assert.equal(sent.messages.at(-1).rowId, 23)
  assert.equal(sent.messages.at(-1).parts[0].text, '展示')
  assert.equal(sent.turnAdmissionId, 'a')
  await request('prompt.submit', { ...target, text: '排队', queued: true })
  assert.deepEqual((await state()).state.queue, [])
})

test('官方历史转换与终态重试：重复确认不保留乐观气泡，不遗留等待态', async t => {
  const { gateway, request, state } = await fixture(t)
  gateway.reply = ({ method }) => {
    if (method === 'session.resume') return { ...base, messages: [
      { id: 3, role: 'user', content: '你好' }, { id: 4, role: 'assistant', content: '早上好' },
    ] }
    if (method === 'prompt.submit') return { ref: target, admission_id: 'done', status: 'terminal' }
  }
  const { desktopState } = await request('session.resume')
  assert.deepEqual(desktopState.state.messages.map((m: Row) => m.parts[0].text), ['你好', '早上好'])
  await request('prompt.submit', { ...target, text: '你好' })
  const final = (await state()).state
  assert.equal(final.busy, false)
  assert.equal(final.awaitingResponse, false)
  assert.equal(final.messages.length, 2)
})

test('冷恢复以持久行号比较 REST 和 WS，补页重叠只渲染一次', async t => {
  const { gateway, h, request, state } = await fixture(t, '?token=secret')
  const row = (id: number) => ({ role: 'user', id, content: `行${id}` })
  gateway.history = (req, res) => {
    assert.equal(req.headers['x-hermes-session-token'], 'secret')
    const url = new URL(req.url!, 'http://localhost')
    const older = url.searchParams.get('before_cursor') === 'cursor'
    res.writeHead(200, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify({ session_id: 's1', messages: older ? [row(1), row(2)] : [row(2), row(3)],
      pagination: { limit: 2, order: 'latest', offset: 0, returned: 2, has_more: !older, next_cursor: older ? null : 'cursor' } }))
  }
  gateway.reply = ({ method }) => method === 'session.resume'
    ? { ...base, messages: [row(1), row(2), row(3)], display_messages: [{ role: 'user', text: 'TUI' }] } : undefined
  const first = (await request('session.resume', { ...target, session_id: 's1' })).desktopState
  assert.deepEqual(first.state.messages.map((m: Row) => m.rowId), [2, 3])
  assert.equal(first.state.historyTail.possiblyTruncated, true)
  await h.call('desktop.history', { ...target, older: true })
  const final = await state()
  assert.deepEqual(final.state.messages.map((m: Row) => m.rowId), [1, 2, 3])
  assert.equal(final.state.historyTail.possiblyTruncated, false)
})

test('关闭进程前冲刷流式尾部：同一准入恢复续写，已结算的准入不复活', async t => {
  const { gateway, h, request, state, emit, flush, connect } = await fixture(t)
  let running = true
  gateway.reply = ({ method }) => method === 'session.resume' ? {
    ...base, running, pending: running ? [{ admission_id: 'a', input_id: 'input', status: 'started' }] : [],
  } : undefined
  await request('session.resume')
  emit('message.start', { turn_id: 't' }, 1)
  emit('message.delta', { turn_id: 't', segment: 0, offset: 0, text: '未完' }, 2)
  await flush()
  const first = (await state()).state
  assert.equal(first.messages.at(-1).parts[0].text, '未完')
  await h.call('disconnect')
  await connect()
  const restored = (await request('session.resume')).desktopState.state
  assert.equal(restored.messages.at(-1)?.parts[0].text, '未完')
  assert.equal(restored.streamId, restored.messages.at(-1).id)
  assert.equal(restored.turnAdmissionId, 'a')
  emit('message.delta', { turn_id: 't', segment: 0, offset: 2, text: '继续' }, 3)
  await flush()
  const continued = (await state()).state
  assert.equal(continued.messages.length, 1)
  assert.equal(continued.messages[0].parts[0].text, '未完继续')
  await h.call('disconnect')
  running = false
  await connect()
  const done = (await request('session.resume')).desktopState.state
  assert.equal(done.busy, false)
  assert.deepEqual(done.messages, [])
})
