import assert from 'node:assert/strict'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { test, type TestContext } from 'node:test'

import { openAIRealtimeHttp, realtimeTarget } from '../src/live-openai.ts'
import { parseVoiceLiveStatus } from '../../third_party/hermes-desktop/src/lib/voice-live.ts'

const API_KEY = 'sk-live-secret-key-123'
const SETTINGS = {
  provider: 'openai' as const,
  baseUrl: 'https://api.openai.com/v1',
  apiKey: API_KEY,
  model: 'gpt-realtime-2.1',
  voice: 'marin',
}

interface CapturedRequest {
  method: string
  url: string
  headers: IncomingMessage['headers']
  body: string
}

async function startServer(
  t: TestContext,
  handler: (req: IncomingMessage, res: ServerResponse, body: string) => void,
) {
  const requests: CapturedRequest[] = []
  const server = createServer((req, res) => {
    let body = ''
    req.setEncoding('utf8')
    req.on('data', chunk => { body += chunk })
    req.on('end', () => {
      requests.push({ method: req.method ?? '', url: req.url ?? '', headers: req.headers, body })
      handler(req, res, body)
    })
  })
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => {
    server.closeAllConnections()
    server.close()
  })
  const { port } = server.address() as AddressInfo
  return { baseUrl: `http://127.0.0.1:${port}`, requests, server }
}

async function readJsonResponse(res: ServerResponse, status: number, value: unknown) {
  res.writeHead(status, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify(value))
}

interface MultipartPart {
  name: string
  contentType: string
  disposition: string
  body: string
}

function parseMultipart(body: string, contentType: string): MultipartPart[] {
  const match = /boundary="?([^";]+)"?/i.exec(contentType)
  assert.ok(match, '缺少 multipart boundary')
  const delimiter = `--${match[1]}`
  const pieces = body.split(delimiter).slice(1, -1)
  return pieces.map(piece => {
    assert.ok(piece.startsWith('\r\n'))
    const raw = piece.slice(2, piece.endsWith('\r\n') ? -2 : undefined)
    const split = raw.indexOf('\r\n\r\n')
    assert.ok(split >= 0)
    const headerLines = raw.slice(0, split).split('\r\n')
    const content = raw.slice(split + 4)
    const header = (name: string) => {
      const line = headerLines.find(value => value.toLowerCase().startsWith(`${name}:`))
      return line ? line.slice(line.indexOf(':') + 1).trim() : ''
    }
    const disposition = header('content-disposition')
    const name = /name="([^"]+)"/.exec(disposition)?.[1] ?? ''
    return { name, contentType: header('content-type'), disposition, body: content }
  })
}

const validOffer = 'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=offer\r\nt=0 0\r\n'
const validAnswer = 'v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=answer\r\nt=0 0'

test('status 返回锁定版 Desktop 可解析的 GPT-Live 就绪状态', async () => {
  const controller = new AbortController()
  const http = openAIRealtimeHttp(SETTINGS, controller.signal)
  const raw = await http('/api/audio/voice-live/status') as Record<string, any>
  assert.equal(raw.ok, true)
  assert.equal(raw.mode, 'gpt-live')
  assert.equal(raw.selected, 'gpt-live')
  assert.equal(raw.available, true)
  assert.equal(raw.model, SETTINGS.model)
  assert.equal(raw.voice, SETTINGS.voice)
  assert.equal(raw.greeting, true)
  assert.equal(raw.engines['gpt-live'].available, true)
  assert.equal(raw.engines['gpt-live'].model, SETTINGS.model)
  assert.equal(raw.engines['gpt-live'].voice, SETTINGS.voice)

  const parsed = parseVoiceLiveStatus(raw)
  assert.equal(parsed.mode, 'gpt-live')
  assert.equal(parsed.available, true)
  assert.equal(parsed.model, SETTINGS.model)
  assert.equal(parsed.voice, SETTINGS.voice)
  assert.equal(parsed.greeting, true)
  assert.equal(parsed.engines['gpt-live']?.available, true)
  assert.equal(parsed.engines['gpt-live']?.credentials?.apiKey, true)
})

test('session 以 typed multipart POST /realtime/calls，支持端口与子路径并补齐 SDP CRLF', async t => {
  const rig = await startServer(t, (_req, res) => {
    res.writeHead(201, {
      'Content-Type': 'application/sdp',
      Location: '/proxy/openai/v1/realtime/calls/call_42',
    })
    res.end(validAnswer)
  })
  const controller = new AbortController()
  const http = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: `${rig.baseUrl}/proxy/openai/v1/` },
    controller.signal,
  )

  const offerWithoutCrlf = validOffer.slice(0, -2)
  const result = await http('/api/audio/voice-live/session', {
    engine: 'gpt-live',
    history: [
      { type: 'message', role: 'user', content: [{ type: 'input_text', text: 'HISTORY_SEED_SHOULD_NOT_LEAK' }] },
    ],
    sdp: offerWithoutCrlf,
  }) as Record<string, any>

  assert.equal(rig.requests.length, 1)
  const request = rig.requests[0]
  assert.equal(request.method, 'POST')
  assert.equal(request.url, '/proxy/openai/v1/realtime/calls')
  assert.equal(request.headers.authorization, `Bearer ${API_KEY}`)
  assert.equal(request.headers.accept, 'application/sdp')
  const contentType = String(request.headers['content-type'])
  assert.match(contentType, /^multipart\/form-data; boundary=/)

  const parts = parseMultipart(request.body, contentType)
  assert.deepEqual(parts.map(part => part.name).sort(), ['sdp', 'session'])
  const sdpPart = parts.find(part => part.name === 'sdp')!
  const sessionPart = parts.find(part => part.name === 'session')!
  assert.equal(sdpPart.contentType, 'application/sdp')
  assert.equal(sessionPart.contentType, 'application/json')
  assert.equal(sdpPart.disposition.includes('filename'), false)
  assert.equal(sessionPart.disposition.includes('filename'), false)
  assert.equal(sdpPart.body, `${offerWithoutCrlf}\r\n`)
  assert.ok(sdpPart.body.endsWith('\r\n'))

  const session = JSON.parse(sessionPart.body) as Record<string, any>
  assert.equal(session.type, 'realtime')
  assert.equal(session.model, SETTINGS.model)
  assert.equal(session.audio.output.voice, SETTINGS.voice)
  assert.equal(session.tool_choice, 'auto')
  assert.ok(session.audio.input.transcription)
  assert.equal(typeof session.audio.input.transcription.model, 'string')
  assert.equal(session.tools.length, 1)
  const tool = session.tools[0]
  assert.equal(tool.type, 'function')
  assert.equal(tool.name, 'hermes_delegate')
  assert.deepEqual(tool.parameters.required, ['request'])
  assert.equal(tool.parameters.properties.request.type, 'string')
  assert.ok(tool.parameters.properties.request.description.length > 0)
  assert.match(session.instructions, /You are Hermes/)
  assert.match(session.instructions, /Backchannel policy/)
  assert.match(session.instructions, /hermes_delegate/)
  assert.match(session.instructions, /已经委派给后台代理/)
  assert.doesNotMatch(session.instructions, /Hand every question|Never mention Hermes/)
  assert.equal(session.instructions.includes('HISTORY_SEED_SHOULD_NOT_LEAK'), false)
  assert.equal('input' in session, false)
  assert.equal('initial_items' in session, false)
  assert.equal('delegation' in session, false)

  assert.equal(result.ok, true)
  assert.equal(result.engine, 'gpt-live')
  assert.equal(result.session.id, 'call_42')
  assert.equal(result.release_id, 'call_42')
  assert.equal(result.transport.type, 'webrtc')
  assert.equal(result.transport.sdp, `${validAnswer}\r\n`)
  assert.ok(result.transport.sdp.endsWith('\r\n'))
  assert.equal(typeof result.greeting, 'string')
  assert.ok(result.greeting.length > 0)
})

test('已带 CRLF 的 SDP 原样发送，release 转发到 hangup 且空编号不发请求', async t => {
  const rig = await startServer(t, (req, res) => {
    if (req.url?.endsWith('/hangup')) {
      res.writeHead(200)
      res.end()
      return
    }
    res.writeHead(201, { 'Content-Type': 'application/sdp' })
    res.end(validAnswer)
  })
  const controller = new AbortController()
  const http = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: `${rig.baseUrl}/v1` },
    controller.signal,
  )

  await http('/api/audio/voice-live/session', { engine: 'gpt-live', sdp: validOffer })
  const contentType = String(rig.requests[0].headers['content-type'])
  const sdpPart = parseMultipart(rig.requests[0].body, contentType).find(part => part.name === 'sdp')!
  assert.equal(sdpPart.body, validOffer)
  assert.ok(sdpPart.body.endsWith('\r\n'))

  const released = await http('/api/audio/voice-live/release', {
    engine: 'gpt-live',
    release_id: 'call/with space',
  }) as Record<string, any>
  assert.deepEqual(released, { ok: true, outcome: 'confirmed', usage: null })
  assert.equal(rig.requests.length, 2)
  assert.equal(rig.requests[1].method, 'POST')
  assert.equal(rig.requests[1].url, '/v1/realtime/calls/call%2Fwith%20space/hangup')
  assert.equal(rig.requests[1].headers.authorization, `Bearer ${API_KEY}`)

  const unknown = await http('/api/audio/voice-live/release', { engine: 'gpt-live', release_id: '' }) as Record<string, any>
  assert.deepEqual(unknown, { ok: true, outcome: 'unknown', usage: null })
  assert.equal(rig.requests.length, 2)
})

test('HTTP 错误脱敏不泄露 Key，3xx 不跟随重定向', async t => {
  const errorRig = await startServer(t, (_req, res) => {
    void readJsonResponse(res, 401, {
      error: { message: `Incorrect API key provided: ${API_KEY}`, type: 'invalid_request_error' },
    })
  })
  const http = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: `${errorRig.baseUrl}/v1` },
    new AbortController().signal,
  )
  await assert.rejects(
    http('/api/audio/voice-live/session', { sdp: validOffer }),
    error => {
      const message = String((error as Error).message)
      assert.match(message, /HTTP 401/)
      assert.match(message, /\[REDACTED\]/)
      assert.equal(message.includes(API_KEY), false)
      return true
    },
  )

  let redirected = 0
  const target = await startServer(t, (_req, res) => {
    redirected += 1
    res.writeHead(200)
    res.end('should not be reached')
  })
  const redirectRig = await startServer(t, (_req, res) => {
    res.writeHead(307, { Location: `${target.baseUrl}/redirected-target` })
    res.end()
  })
  const redirectHttp = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: `${redirectRig.baseUrl}/v1` },
    new AbortController().signal,
  )
  await assert.rejects(redirectHttp('/api/audio/voice-live/session', { sdp: validOffer }), /重定向/)
  assert.equal(redirected, 0)
  assert.equal(target.requests.length, 0)
})

test('取消与超时中止请求，网络错误不包含密钥', async t => {
  const started = new AbortController()
  started.abort()
  const http = openAIRealtimeHttp(SETTINGS, started.signal)
  await assert.rejects(
    http('/api/audio/voice-live/session', { sdp: validOffer }),
    error => (error as Error).name === 'AbortError',
  )

  let received!: () => void
  const gotRequest = new Promise<void>(resolve => { received = resolve })
  const rig = await startServer(t, (_req, res) => {
    received()
    res.writeHead(200, { 'Content-Type': 'text/plain' })
    res.write('partial')
    // 保持响应未结束，由取消信号中止读取。
  })
  const controller = new AbortController()
  const liveHttp = openAIRealtimeHttp({ ...SETTINGS, baseUrl: `${rig.baseUrl}/v1` }, controller.signal)
  const pending = liveHttp('/api/audio/voice-live/session', { sdp: validOffer })
  await gotRequest
  controller.abort()
  await assert.rejects(pending, error => (error as Error).name === 'AbortError')

  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => {
    throw new Error(`network failed with ${API_KEY}`)
  }) as typeof fetch
  t.after(() => { globalThis.fetch = originalFetch })
  const networkHttp = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: 'https://example.test/v1' },
    new AbortController().signal,
  )
  await assert.rejects(
    networkHttp('/api/audio/voice-live/session', { sdp: validOffer }),
    error => {
      const message = String((error as Error).message)
      assert.match(message, /无法连接 Live 服务/)
      assert.equal(message.includes(API_KEY), false)
      return true
    },
  )
  globalThis.fetch = originalFetch

  const originalFetchForTimeout = globalThis.fetch
  globalThis.fetch = ((_url: string | URL | Request, init?: RequestInit) => {
    return new Promise<Response>((_resolve, reject) => {
      init?.signal?.addEventListener('abort', () => {
        reject(new DOMException('aborted', 'AbortError'))
      }, { once: true })
    })
  }) as typeof fetch
  t.after(() => { globalThis.fetch = originalFetchForTimeout })
  t.mock.timers.enable({ apis: ['setTimeout'] })
  t.after(() => { t.mock.timers.reset() })

  const timeoutHttp = openAIRealtimeHttp(
    { ...SETTINGS, baseUrl: 'https://example.test/v1' },
    new AbortController().signal,
  )
  const timed = timeoutHttp('/api/audio/voice-live/session', { sdp: validOffer })
  const expectation = assert.rejects(timed, /Live 连接超时/)
  t.mock.timers.tick(45_000)
  await expectation
  globalThis.fetch = originalFetchForTimeout
})

test('阿里云百炼提供商使用原始 SDP WebRTC 端点并保留自定义模型音色', async t => {
  const originalFetch = globalThis.fetch
  const calls: Array<{ url: string; init: RequestInit }> = []
  globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(input), init: init ?? {} })
    return new Response(validAnswer, { status: 200, headers: { 'Content-Type': 'application/sdp' } })
  }) as typeof fetch
  t.after(() => { globalThis.fetch = originalFetch })

  const settings = {
    ...SETTINGS,
    provider: 'aliyun' as const,
    baseUrl: 'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/',
    model: 'qwen3.8-omni-flash-realtime',
    voice: 'Tina',
  }
  assert.deepEqual(realtimeTarget(settings), {
    dialect: 'aliyun', model: 'qwen3.8-omni-flash-realtime', voice: 'Tina',
  })
  // 端点由 provider 决定，而不是按主机猜测；同一地址选 OpenAI 兼容时仍走标准端点。
  assert.equal(realtimeTarget({ ...settings, provider: 'openai' }).dialect, 'openai')

  const http = openAIRealtimeHttp(settings, new AbortController().signal)
  const status = await http('/api/audio/voice-live/status') as Record<string, any>
  assert.equal(status.model, 'qwen3.8-omni-flash-realtime')
  assert.equal(status.voice, 'Tina')
  assert.equal(status.available, true)

  const offerWithoutCrlf = validOffer.slice(0, -2)
  const result = await http('/api/audio/voice-live/session', {
    engine: 'gpt-live', history: [], sdp: offerWithoutCrlf,
  }) as Record<string, any>
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url,
    'https://ws-demo.cn-beijing.maas.aliyuncs.com/api/v1/webrtc/realtime?model=qwen3.8-omni-flash-realtime')
  assert.equal(calls[0].init.method, 'POST')
  const headers = calls[0].init.headers as Record<string, string>
  assert.equal(headers.Authorization, `Bearer ${API_KEY}`)
  assert.equal(headers['Content-Type'], 'application/sdp')
  assert.equal(calls[0].init.body, `${offerWithoutCrlf}\r\n`)
  assert.equal(result.ok, true)
  assert.equal(result.transport.sdp, `${validAnswer}\r\n`)
  assert.equal('release_id' in result, false)

  const released = await http('/api/audio/voice-live/release', { engine: 'gpt-live', release_id: 'unused' })
  assert.equal((released as Record<string, any>).outcome, 'client_closed')
  assert.equal(calls.length, 1)

  const custom = openAIRealtimeHttp({ ...settings, model: 'qwen3.5-omni-plus-realtime', voice: 'Cherry' },
    new AbortController().signal)
  const customStatus = await custom('/api/audio/voice-live/status') as Record<string, any>
  assert.equal(customStatus.model, 'qwen3.5-omni-plus-realtime')
  assert.equal(customStatus.voice, 'Cherry')

  // OpenAI 兼容提供商面对同样主机仍使用标准 multipart /realtime/calls。
  const openaiHttp = openAIRealtimeHttp({ ...settings, provider: 'openai' }, new AbortController().signal)
  await openaiHttp('/api/audio/voice-live/session', { engine: 'gpt-live', sdp: validOffer })
  assert.equal(calls.length, 2)
  assert.equal(calls[1].url,
    'https://ws-demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/realtime/calls')
  assert.match(String((calls[1].init.headers as Record<string, string>)['Content-Type']), /^multipart\/form-data; boundary=/)
})

test('拒绝未知路径与无效请求', async () => {
  const http = openAIRealtimeHttp(SETTINGS, new AbortController().signal)
  await assert.rejects(http('/api/audio/other'), /未知/)
  await assert.rejects(http('/api/audio/voice-live/session', { sdp: '   ' }), /SDP/)
  await assert.rejects(http('/api/audio/voice-live/session', { engine: 'other', sdp: validOffer }), /引擎/)
  await assert.rejects(http('/api/audio/voice-live/release', 'bad'), /释放请求无效/)
})
