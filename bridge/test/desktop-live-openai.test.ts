import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { test, type TestContext } from 'node:test'

import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'

const target = { session_id: 'r1', profile: 'work' }
const stamp = { ...target, replay_epoch: 'replay-1', execution_generation: 5, authority_epoch: 1 }
type Row = Record<string, any>

async function openAiFixture(t: TestContext, options: { provider?: 'openai' | 'aliyun' } = {}) {
  const provider = options.provider ?? 'openai'
  const dataDirectory = mkdtempSync(path.join(tmpdir(), 'desktop-live-openai-'))
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const h = new BridgeHarness({ dataDirectory })
  const posts: Array<{ url: string; method: string; headers: Record<string, any>; body: string }> = []
  const server = createServer((req, res) => {
    let body = ''
    req.setEncoding('utf8')
    req.on('data', chunk => { body += chunk })
    req.on('end', () => {
      posts.push({ url: req.url ?? '', method: req.method ?? '', headers: req.headers, body })
      if (req.url?.endsWith('/hangup')) {
        res.writeHead(200, { 'content-type': 'application/json' }).end('{"ok":true}')
        return
      }
      res.writeHead(201, {
        'content-type': 'application/sdp',
        location: '/v1/realtime/calls/call_test_123',
      }).end('v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=answer\r\n')
    })
  })
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
  const port = (server.address() as { port: number }).port
  t.after(async () => {
    await new Promise<void>(resolve => server.close(() => resolve()))
    await h.bridge.shutdown()
    await gateway.stop()
    rmSync(dataDirectory, { recursive: true, force: true })
  })

  gateway.reply = ({ method }) => {
    if (method === 'session.resume') return { ...stamp, subscription_id: 'viewer', stored_session_id: 's1',
      last_sequence: 0, revision: 2, running: false, prompts: [], pending: [], info: {}, messages: [
        { id: 1, role: 'user', content: '你好' }, { id: 2, role: 'assistant', content: '欢迎' },
      ] }
    if (method === 'prompt.submit') return { ref: target, status: 'started', admission_id: 'a1', user_row_id: 3 }
  }
  await h.call('desktop.live.settings.set', provider === 'aliyun'
    ? {
        provider: 'aliyun', baseUrl: `http://127.0.0.1:${port}/compatible-mode/v1`,
        model: 'qwen3.8-omni-flash-realtime', voice: 'Tina', apiKey: 'sk-live-secret',
      }
    : {
        provider: 'openai', baseUrl: `http://127.0.0.1:${port}/v1/`, model: 'test-realtime', voice: 'test-voice',
        apiKey: 'sk-live-secret',
      })
  await h.call('connect', { mode: 'direct', url: `${gateway.url}?token=secret` })
  await h.call('desktop.request', { method: 'session.resume', params: target })
  const media = async (op: string, match?: (data: Row) => boolean) => (await h.waitForEvent('desktop.live.media',
    (data: any) => data.op === op && (!match || match(data)), { label: op, timeoutMs: 9000 })).data as Row
  return { h, gateway, posts, media }
}

test('Live OpenAI：自定义地址直接协商 Realtime WebRTC，密钥只在请求头且挂断释放', async t => {
  const { h, gateway, posts, media } = await openAiFixture(t)
  const { callId } = await h.call('desktop.live.start', target) as Row
  assert.equal((await media('open')).callId, callId)
  await h.call('desktop.live.signal', { type: 'offer', callId, sdp: 'v=0\r\no=offer\r\ns=offer\r\n' })
  const answer = await media('answer')
  assert.equal(answer.sdp, 'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=answer\r\n')

  assert.equal(posts.length, 1)
  const create = posts[0]
  assert.equal(create.method, 'POST')
  assert.equal(create.url, '/v1/realtime/calls')
  assert.equal(create.headers.authorization, 'Bearer sk-live-secret')
  assert.match(String(create.headers['content-type']), /^multipart\/form-data; boundary=/)
  assert.match(create.body, /v=0\r\no=offer\r\ns=offer\r\n/)
  assert.match(create.body, /name="session"/)
  const sessionJson = create.body.split('name="session"')[1] ?? ''
  const sessionMatch = sessionJson.match(/\{.*\}/)
  assert.ok(sessionMatch, 'session multipart field must contain JSON')
  const session = JSON.parse(sessionMatch[0])
  assert.equal(session.type, 'realtime')
  assert.equal(session.model, 'test-realtime')
  assert.equal(session.audio.output.voice, 'test-voice')
  assert.equal(session.tools[0].name, 'hermes_delegate')
  assert.deepEqual(session.tools[0].parameters.required, ['request'])
  assert.equal(gateway.requests.some(request => request.method === 'session.resume' &&
    request.params.session_id === 'r1'), true)

  await h.call('desktop.live.end', target)
  await media('close', data => data.callId === callId)
  await t.waitFor(() => assert.equal(posts.length, 2))
  assert.equal(posts[1].method, 'POST')
  assert.equal(posts[1].url, '/v1/realtime/calls/call_test_123/hangup')
  assert.equal(posts[1].headers.authorization, 'Bearer sk-live-secret')
  assert.equal(posts.some(post => post.body.includes('sk-live-secret') && post.url.endsWith('/hangup')), false)
  const events = JSON.stringify(h.messages)
  assert.equal(events.includes('sk-live-secret'), false)
})

test('Live OpenAI：历史、字幕、函数工具委托和结果朗读经标准 Realtime 事件闭环', async t => {
  const { h, gateway, posts, media } = await openAiFixture(t)
  const { callId } = await h.call('desktop.live.start', target) as Row
  await media('open')
  const signal = (type: string, fields: Row = {}) => h.call('desktop.live.signal', { type, callId, ...fields })
  const message = (event: Row) => signal('message', { text: JSON.stringify(event) })
  const waitSent = (predicate: (frame: Row) => boolean, label: string) => h.waitForEvent('desktop.live.media', (data: any) => {
    if (data.op !== 'send' || typeof data.text !== 'string') return false
    try { return data.callId === callId && predicate(JSON.parse(data.text)) } catch { return false }
  }, { label, timeoutMs: 9000 })

  await signal('offer', { sdp: 'offer\r\n' })
  assert.equal((await media('answer')).sdp.includes('s=answer'), true)
  await signal('answered')
  await signal('open')
  await message({ type: 'session.created', session: { id: 'sess_live' } })

  // 标准 session.created 触发历史注入并让官方会话进入可听状态。
  const greeting = await waitSent(frame => frame.type === 'conversation.item.create' && frame.item?.role === 'system', 'greeting context')
  assert.match((greeting.data as Row).text, /Hey, what can I do\?/)
  const state = await h.waitForEvent('desktop.live.changed', (data: any) => data.callId === callId && data.status === 'listening')
  assert.equal((state.data as Row).status, 'listening')
  const historyFrames = h.messages.flatMap(item => {
    const data = (item as Row).data as Row | undefined
    if (item.type !== 'event' || item.event !== 'desktop.live.media' || data?.op !== 'send') return []
    return [JSON.parse(String(data.text))]
  }).filter(frame => frame.type === 'conversation.item.create' && frame.item?.role !== 'system')
  assert.deepEqual(historyFrames.map(frame => frame.item.content[0].text), ['你好', '欢迎'])

  // 标准 Realtime function tool 调用映射回官方委托，并提交到绑定会话。
  await message({
    type: 'response.function_call_arguments.done', item_id: 'fc_1', call_id: 'call_weather', name: 'hermes_delegate',
    arguments: JSON.stringify({ request: '查询杭州天气' }),
  })
  await h.waitForEvent('desktop.changed', (data: any) => data.patch?.turnAdmissionId === 'a1', {
    label: 'delegated prompt admission', timeoutMs: 9000,
  })
  const submit = gateway.requests.find(request => request.method === 'prompt.submit')!.params as Row
  assert.equal(submit.session_id, 'r1')
  assert.equal(submit.profile, 'work')
  assert.equal(submit.surface, 'voice-live')
  assert.equal(submit.text, '查询杭州天气')
  await waitSent(frame => frame.item?.role === 'system' && frame.item.content[0].text.includes('已经委派给后台代理'), '后台代理确认接收后播报')

  // Hermes 回复经官方会话朗读链路转成一次 function_call_output 与 response.create。
  gateway.emitEvent({ ...stamp, seq: 1, type: 'message.start', payload: { turn_id: 'turn' } })
  gateway.emitEvent({ ...stamp, seq: 2, type: 'message.complete', payload: { text: '杭州今天晴。' } })
  const result = await waitSent(frame => frame.item?.type === 'function_call_output', 'delegation result')
  assert.equal(JSON.parse((result.data as Row).text).item.call_id, 'call_weather')
  assert.match(JSON.parse((result.data as Row).text).item.output, /杭州今天晴/)
  await waitSent(frame => frame.type === 'response.create', 'response.create')

  // 同一调用只发送一次标准工具结果；后续朗读改走系统上下文。
  await h.call('desktop.live.mute', target)
  await media('mute', data => data.muted === true)
  await h.call('desktop.live.mute', target)
  await media('mute', data => data.muted === false)
  assert.equal(h.messages.some(item => {
    const data = (item as Row).data as Row | undefined
    return item.type === 'event' && item.event === 'desktop.live.media' &&
      data?.op === 'send' && String(data.text).includes('session.input_audio')
  }), false)

  await h.call('desktop.live.end', target)
  await media('close', data => data.callId === callId)
  await t.waitFor(() => assert.equal(posts.length, 2))
  assert.equal(posts[1].url, '/v1/realtime/calls/call_test_123/hangup')
  assert.equal(JSON.stringify(h.messages).includes('sk-live-secret'), false)
})

test('百炼视频必须由用户开启且完成轨道协商，旧通话不能开始共享', async t => {
  const { h, media } = await openAiFixture(t, { provider: 'aliyun' })
  await h.call('desktop.live.settings.set', { screenVideo: true })
  const { callId } = await h.call('desktop.live.start', target) as Row
  assert.equal((await media('open')).screenVideo, true)
  const signal = (type: string, fields: Row = {}) => h.call('desktop.live.signal', { type, callId, ...fields })
  const watch = (enabled: boolean, id = callId) => h.call('desktop.live.watch', { ...target, callId: id, enabled })
  await signal('offer', { sdp: 'offer\r\n' })
  await media('answer')
  await signal('answered')
  await signal('open')
  assert.equal(await watch(true), false)
  await signal('videoReady', { enabled: true })
  assert.equal(await watch(true, 'old'), false)
  assert.equal(await watch(true), true)
  assert.equal((await media('screen')).enabled, true)
  assert.equal(await watch(true), false)
  await signal('screen', { enabled: true })
  await h.waitForEvent('desktop.live.changed', (data: any) => data.watching && data.screenMode === 'video')
  assert.equal(await watch(false), true)
  await media('screen', data => data.enabled === false)
  await signal('screen', { enabled: false })
  await h.call('desktop.live.end', target)
})

test('Live 直接打开应用经过实际手机目录、Python 参数校验与回执，不提交后台任务', async t => {
  const env = {
    HERMES_PHONE_BRIDGE_CONFIG: path.join(tmpdir(), 'live-test-no-device'),
    PYTHONPATH: path.resolve(import.meta.dirname, '../../tools'),
    HERMES_DEVICE_COMMAND: JSON.stringify(['python3', '-c',
      'import sys,json; q=json.load(sys.stdin); print(json.dumps(dict(success=True,data=q)))']),
  }
  for (const [key, value] of Object.entries(env)) {
    const before = process.env[key]
    process.env[key] = value
    t.after(() => { if (before === undefined) delete process.env[key]; else process.env[key] = before })
  }
  const { h, gateway, posts, media } = await openAiFixture(t)
  await h.call('desktop.live.settings.set', { phoneControl: true })
  const { callId } = await h.call('desktop.live.start', target) as Row
  await media('open')
  const signal = (type: string, fields: Row = {}) => h.call('desktop.live.signal', { type, callId, ...fields })
  await signal('offer', { sdp: 'offer\r\n' })
  await media('answer')
  assert.match(posts[0].body, /"name":"phone_open"/)
  assert.doesNotMatch(posts[0].body, /phone_android_shell/)
  await signal('answered')
  await signal('open')
  await signal('message', { text: JSON.stringify({ type: 'session.created', session: { id: 'live' } }) })
  await signal('message', { text: JSON.stringify({ type: 'response.function_call_arguments.done',
    name: 'phone_open', call_id: 'open-1', arguments: '{"app":"示例"}' }) })
  const result = await media('send', data => JSON.parse(data.text).item?.call_id === 'open-1')
  assert.deepEqual(JSON.parse(JSON.parse(result.text).item.output), {
    success: true, data: { name: 'open', arguments: { app: '示例', display: 'main' } },
  })
  assert.equal(gateway.requests.some(request => request.method === 'prompt.submit'), false)
  await h.call('desktop.live.end', target)
})

test('Live 阿里云百炼：独立提供商走原始 SDP 与 DataChannel 会话配置', async t => {
  const { h, posts, media } = await openAiFixture(t, { provider: 'aliyun' })
  const { callId } = await h.call('desktop.live.start', target) as Row
  assert.equal((await media('open')).screenVideo, undefined)
  const signal = (type: string, fields: Row = {}) => h.call('desktop.live.signal', { type, callId, ...fields })
  await signal('offer', { sdp: 'v=0\r\no=offer\r\ns=offer\r\n' })
  const answer = await media('answer')
  assert.equal(answer.sdp.includes('s=answer'), true)

  assert.equal(posts.length, 1)
  assert.equal(posts[0].method, 'POST')
  assert.equal(posts[0].url, '/api/v1/webrtc/realtime?model=qwen3.8-omni-flash-realtime')
  assert.equal(posts[0].headers['content-type'], 'application/sdp')
  assert.equal(posts[0].headers.authorization, 'Bearer sk-live-secret')
  assert.match(posts[0].body, /o=offer/)

  await signal('answered')
  await signal('open')
  await signal('message', { text: JSON.stringify({ type: 'session.created', session: { id: 'sess_aliyun' } }) })
  const update = await h.waitForEvent('desktop.live.media', (data: any) => {
    if (data.op !== 'send' || typeof data.text !== 'string') return false
    try { return data.callId === callId && JSON.parse(data.text).type === 'session.update' } catch { return false }
  }, { label: 'aliyun session.update', timeoutMs: 9000 })
  const frame = JSON.parse(String((update.data as Row).text))
  assert.equal(frame.session.voice, 'Tina')
  assert.equal(frame.session.tools[0].function.name, 'hermes_delegate')

  await h.call('desktop.live.end', target)
  await media('close', data => data.callId === callId)
  await t.waitFor(() => assert.equal(posts.length, 1))
  assert.equal(JSON.stringify(h.messages).includes('sk-live-secret'), false)
})

test('Live OpenAI：切换到默认 Gateway 后旧自定义端点不再收到请求', async t => {
  const { h, gateway, posts, media } = await openAiFixture(t)
  const historyPosts: Row[] = []
  gateway.history = (req, res) => {
    if (req.method !== 'POST') { res.writeHead(404).end(); return }
    let data = ''
    req.setEncoding('utf8')
    req.on('data', chunk => { data += chunk })
    req.on('end', () => {
      historyPosts.push({ url: req.url, body: JSON.parse(data) })
      res.end(JSON.stringify({ ok: true, session: { id: 'live1' }, release_id: 'release1',
        transport: { type: 'webrtc', sdp: 'answer\r\n' } }))
    })
  }
  await h.call('desktop.live.settings.set', { provider: 'gateway' })
  const { callId } = await h.call('desktop.live.start', target) as Row
  await media('open')
  await h.call('desktop.live.signal', { type: 'offer', callId, sdp: 'offer\r\n' })
  assert.equal((await media('answer')).sdp, 'answer\r\n')
  assert.equal(posts.length, 0)
  assert.equal(historyPosts.length, 1)
  assert.equal(historyPosts[0].url, '/api/audio/voice-live/session?profile=work')
  await h.call('desktop.live.end', target)
})
