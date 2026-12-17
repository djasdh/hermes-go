import assert from 'node:assert/strict'
import { test, type TestContext } from 'node:test'
import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'

const target = { session_id: 'r1', profile: 'work' }
const stamp = { ...target, replay_epoch: 'replay-1', execution_generation: 5, authority_epoch: 1 }
type Row = Record<string, any>

async function fixture(t: TestContext) {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const h = new BridgeHarness()
  t.after(async () => { await h.bridge.shutdown(); await gateway.stop() })
  const posts: Row[] = []
  gateway.history = (req, res) => {
    if (req.method !== 'POST') { res.writeHead(404).end(); return }
    let data = ''
    req.setEncoding('utf8')
    req.on('data', chunk => { data += chunk })
    req.on('end', () => {
      posts.push({ url: req.url, token: req.headers['x-hermes-session-token'], body: JSON.parse(data) })
      res.end(JSON.stringify({ ok: true, session: { id: 'live1' }, release_id: 'release1',
        transport: { type: 'webrtc', sdp: 'answer\r\n' } }))
    })
  }
  gateway.reply = ({ method }) => {
    if (method === 'session.resume') return { ...stamp, subscription_id: 'viewer', stored_session_id: 's1',
      last_sequence: 0, revision: 2, running: false, prompts: [], pending: [], info: {}, messages: [
        { id: 1, role: 'user', content: '你好' }, { id: 2, role: 'assistant', content: '欢迎' },
      ] }
    if (method === 'prompt.submit') return { ref: target, status: 'started', admission_id: 'a1', user_row_id: 3 }
  }
  await h.call('connect', { mode: 'direct', url: `${gateway.url}?token=secret` })
  await h.call('desktop.request', { method: 'session.resume', params: target })
  const media = async (op: string, match?: (data: Row) => boolean) => (await h.waitForEvent('desktop.live.media',
    (data: any) => data.op === op && (!match || match(data)), { label: op, timeoutMs: 9000 })).data as Row
  const { callId } = await h.call('desktop.live.start', target) as Row
  assert.equal((await media('open')).callId, callId)
  const signal = (type: string, fields: Row = {}) => h.call('desktop.live.signal', { type, callId, ...fields })
  const message = (data: Row) => signal('message', { text: JSON.stringify(data) })
  return { h, gateway, posts, media, callId, signal, message }
}

test('Live：同一会话的历史、媒体协商、静音、语音委托、结果朗读与挂断', async t => {
  const { h, gateway, posts, media, signal, message } = await fixture(t)
  await signal('offer', { sdp: 'offer\r\n' })
  assert.equal((await media('answer')).sdp, 'answer\r\n')
  assert.equal(posts[0].url, '/api/audio/voice-live/session?profile=work')
  assert.equal(posts[0].token, 'secret')
  assert.equal(posts[0].body.engine, 'gpt-live')
  assert.equal(posts[0].body.sdp, 'offer\r\n')
  assert.deepEqual(posts[0].body.history.map((m: Row) => m.content[0].text), ['你好', '欢迎'])
  await signal('answered')
  await signal('open')
  await message({ type: 'session.started', session: { id: 'live1' } })
  await h.waitForEvent('desktop.live.changed', (d: any) => d.status === 'listening')
  await h.call('desktop.live.mute', target)
  await media('mute', d => d.muted === true)
  await h.call('desktop.live.mute', target)
  await media('mute', d => d.muted === false)
  await message({ type: 'session.input_transcript.delta', delta: '查询杭州天气', start_ms: 100, end_ms: 850 })
  await message({ type: 'session.delegation.created', delegation: { id: 'task1' } })
  await h.waitForEvent('desktop.changed', (d: any) => d.patch.turnAdmissionId === 'a1')
  const submit = gateway.requests.find(r => r.method === 'prompt.submit')!.params
  assert.equal(submit.session_id, 'r1')
  assert.equal(submit.profile, 'work')
  assert.equal(submit.surface, 'voice-live')
  assert.equal(submit.text, '查询杭州天气')
  assert.match(String(submit.voice_context), /查询杭州天气/)
  gateway.emitEvent({ ...stamp, seq: 1, type: 'message.start', payload: { turn_id: 'turn' } })
  gateway.emitEvent({ ...stamp, seq: 2, type: 'message.complete', payload: { text: '杭州今天晴。' } })
  const speech = await media('send', d => JSON.parse(d.text).type === 'session.commentary.append')
  assert.match(JSON.parse(speech.text).content, /杭州今天晴/)
  await h.call('desktop.live.end', target)
  await media('close')
  await t.waitFor(() => assert.equal(posts.length, 2))
  assert.deepEqual(posts[1], { url: '/api/audio/voice-live/release?profile=work', token: 'secret',
    body: { engine: 'gpt-live', release_id: 'release1' } })
  assert.equal(gateway.requests.filter(r => r.method === 'session.resume').length, 1)
  assert.equal(gateway.requests.some(r => r.method === 'session.detach' || r.method === 'session.interrupt'), false)
})

test('Live：权限拒绝释放媒体，旧回调不能关闭新通话，断线自动挂断', async t => {
  const { h, media, callId, signal, posts } = await fixture(t)
  assert.equal((await h.callError('desktop.live.start', target)).code, 'LIVE_BUSY')
  await signal('error', { text: '麦克风权限被拒绝' })
  await h.waitForEvent('desktop.live.changed', (d: any) => d.status === 'idle' && d.error === '麦克风权限被拒绝')
  await media('close', d => d.callId === callId)
  const second = await h.call('desktop.live.start', target) as Row
  assert.notEqual(callId, second.callId)
  assert.equal(await signal('closed'), false)
  assert.equal(await signal('offer', { sdp: 'late' }), false)
  await h.call('disconnect')
  await media('close', d => d.callId === second.callId)
  assert.equal(posts.length, 0)
})
