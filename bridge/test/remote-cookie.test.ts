import assert from 'node:assert/strict'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { test, type TestContext } from 'node:test'
import { WebSocketServer, WebSocket } from 'ws'

import { DirectAttachProvider } from '../src/attach.ts'
import { DesktopHistory, HistoryError } from '../src/desktop-history.ts'
import { installHermesWebSocket } from '../src/websocket.ts'
import { BridgeHarness } from './harness.ts'

// 使用与手机端相同的 ws 适配器，覆盖真实的握手请求头。
installHermesWebSocket()

const PREFIX = '/hermes'

interface RecordedRequest {
  method: string
  url: URL
  headers: IncomingMessage['headers']
  body: string
}

interface UpgradeRecord {
  protocols: string[]
  ticket?: string
  headers: IncomingMessage['headers']
}

interface RpcRequest {
  method: string
  params: Record<string, unknown>
}

interface RemoteTestServer {
  port: number
  origin: string
  wsUrl: string
  ticketRequests: RecordedRequest[]
  restRequests: RecordedRequest[]
  liveRequests: RecordedRequest[]
  upgrades: UpgradeRecord[]
  wsRequests: RpcRequest[]
  connections: WebSocket[]
  ticketHandler?: (request: RecordedRequest, response: ServerResponse) => void | Promise<void>
  restHandler?: (request: RecordedRequest, response: ServerResponse) => void | Promise<void>
  liveHandler?: (request: RecordedRequest, response: ServerResponse) => void | Promise<void>
  dropConnections: () => void
  close: () => Promise<void>
}

function json(res: ServerResponse, body: unknown, status = 200): void {
  res.statusCode = status
  res.setHeader('content-type', 'application/json')
  res.end(JSON.stringify(body))
}

function sessionPage(sessionId = 's1'): Record<string, unknown> {
  return {
    session_id: sessionId,
    profile: 'default',
    messages: [{ id: 1, role: 'user', content: 'hello' }],
    pagination: { has_more: false, limit: 2, next_cursor: null, offset: 0, order: 'latest', returned: 1 },
  }
}

function readBody(req: IncomingMessage): Promise<string> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = []
    req.on('data', (chunk) => chunks.push(Buffer.from(chunk)))
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    req.on('error', reject)
  })
}

async function startRemoteServer(t: TestContext): Promise<RemoteTestServer> {
  const ticketRequests: RecordedRequest[] = []
  const restRequests: RecordedRequest[] = []
  const liveRequests: RecordedRequest[] = []
  const upgrades: UpgradeRecord[] = []
  const wsRequests: RpcRequest[] = []
  const connections: WebSocket[] = []
  const validTickets = new Set<string>()
  const usedTickets = new Set<string>()
  let ticketCounter = 0

  const server: RemoteTestServer = {
    port: 0,
    origin: '',
    wsUrl: '',
    ticketRequests,
    restRequests,
    liveRequests,
    upgrades,
    wsRequests,
    connections,
    dropConnections: () => {
      for (const ws of [...connections]) {
        try {
          ws.terminate()
        } catch {
          // ignore
        }
      }
    },
    close: async () => {
      server.dropConnections()
      await new Promise<void>((resolve) => wss.close(() => resolve()))
      http.closeAllConnections?.()
      await new Promise<void>((resolve) => http.close(() => resolve()))
    },
  }

  const wss = new WebSocketServer({
    noServer: true,
    handleProtocols: (protocols) => (protocols.has('hermes-gateway-v1') ? 'hermes-gateway-v1' : false),
  })

  const sendRpc = (ws: WebSocket, id: string | number, result: unknown): void => {
    if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ jsonrpc: '2.0', id, result }))
  }
  const sendRpcError = (ws: WebSocket, id: string | number, code: number, message: string): void => {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ jsonrpc: '2.0', id, error: { code, message } }))
    }
  }

  wss.on('connection', (ws) => {
    connections.push(ws)
    ws.on('close', () => {
      const index = connections.indexOf(ws)
      if (index >= 0) connections.splice(index, 1)
    })
    ws.on('message', (data) => {
      let message: Record<string, unknown>
      try {
        message = JSON.parse(String(data)) as Record<string, unknown>
      } catch {
        return
      }
      if (typeof message.method !== 'string') return
      if (typeof message.id !== 'string' && typeof message.id !== 'number') return
      const params = typeof message.params === 'object' && message.params !== null && !Array.isArray(message.params)
        ? message.params as Record<string, unknown>
        : {}
      wsRequests.push({ method: message.method, params })
      if (message.method === 'runtime.describe') {
        sendRpc(ws, message.id, {
          session_create: {
            sources: ['gui', 'tui', 'cli'],
            parameters: ['source', 'request_id', 'client', 'cwd', 'profile', 'model', 'title', 'provider'],
          },
          capabilities: ['clarify-batch-v1'],
          skin: null,
        })
        return
      }
      if (message.method === 'test.echo') {
        sendRpc(ws, message.id, params)
        return
      }
      sendRpcError(ws, message.id, -32601, `Unknown method: ${message.method}`)
    })
  })

  const http = createServer((req, res) => {
    void (async () => {
      const body = await readBody(req)
      const url = new URL(req.url ?? '/', 'http://127.0.0.1')
      const recorded: RecordedRequest = {
        method: req.method ?? 'GET',
        url,
        headers: req.headers,
        body,
      }
      if (recorded.method === 'POST' && url.pathname === `${PREFIX}/api/auth/ws-ticket`) {
        ticketRequests.push(recorded)
        if (server.ticketHandler) {
          await server.ticketHandler(recorded, res)
          return
        }
        const ticket = `ticket-secret-${++ticketCounter}`
        validTickets.add(ticket)
        json(res, { ticket, ttl_seconds: 30 })
        return
      }
      if (recorded.method === 'GET' && url.pathname.startsWith(`${PREFIX}/api/sessions/`) &&
          url.pathname.endsWith('/messages')) {
        restRequests.push(recorded)
        if (server.restHandler) {
          await server.restHandler(recorded, res)
          return
        }
        json(res, sessionPage(url.pathname.split('/').at(-2)))
        return
      }
      if (url.pathname.startsWith(`${PREFIX}/api/audio/voice-live/`)) {
        liveRequests.push(recorded)
        if (server.liveHandler) {
          await server.liveHandler(recorded, res)
          return
        }
        json(res, { ok: true })
        return
      }
      res.statusCode = 404
      res.end('not found')
    })().catch(() => {
      if (!res.headersSent) res.statusCode = 500
      if (!res.writableEnded) res.end('test handler failure')
    })
  })

  http.on('upgrade', (req, socket, head) => {
    const rawHeader = req.headers['sec-websocket-protocol']
    const protocols = typeof rawHeader === 'string'
      ? rawHeader.split(',').map((value) => value.trim()).filter(Boolean)
      : []
    const ticketProtocol = protocols.find((value) => value.startsWith('hermes-gateway-ticket.'))
    const ticket = ticketProtocol?.slice('hermes-gateway-ticket.'.length)
    upgrades.push({ protocols, ...(ticket ? { ticket } : {}), headers: req.headers })
    if (!protocols.includes('hermes-gateway-v1') || !ticket ||
        !validTickets.has(ticket) || usedTickets.has(ticket)) {
      socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n')
      socket.destroy()
      return
    }
    usedTickets.add(ticket)
    wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req))
  })

  await new Promise<void>((resolve, reject) => {
    http.once('error', reject)
    http.listen(0, '127.0.0.1', () => resolve())
  })
  const address = http.address() as AddressInfo
  server.port = address.port
  server.origin = `http://127.0.0.1:${address.port}`
  server.wsUrl = `ws://127.0.0.1:${address.port}${PREFIX}/api/ws`
  t.after(() => server.close())
  return server
}

test('remote cookie: ticket POST, REST Cookie/Origin, Set-Cookie rotation and reconnect', async (t) => {
  const server = await startRemoteServer(t)
  server.restHandler = (_request, res) => {
    res.statusCode = 200
    res.setHeader('content-type', 'application/json')
    res.setHeader('set-cookie', 'hermes_session=cookie-secret-2; Path=/hermes; HttpOnly; SameSite=Lax')
    res.end(JSON.stringify(sessionPage('s1')))
  }

  const logs: string[] = []
  const harness = new BridgeHarness({ log: (line) => logs.push(line) })
  t.after(async () => {
    await harness.bridge.shutdown()
  })

  const connected = await harness.call('connect', {
    mode: 'direct',
    url: server.wsUrl,
    cookie: 'hermes_session=cookie-secret-1; theme=dark',
    profileId: 'cookie-profile',
    instanceId: 'cookie-instance',
    timeoutMs: 5000,
  }) as Record<string, unknown>
  assert.equal(connected.connected, true)
  assert.equal(connected.canonical, true)
  assert.equal(connected.profileId, 'cookie-profile')
  assert.equal(connected.instanceId, 'cookie-instance')

  assert.equal(server.ticketRequests.length, 1)
  const firstTicket = server.ticketRequests[0]
  assert.equal(firstTicket.method, 'POST')
  assert.equal(firstTicket.url.pathname, `${PREFIX}/api/auth/ws-ticket`)
  assert.equal(firstTicket.headers.cookie, 'hermes_session=cookie-secret-1; theme=dark')
  assert.equal(firstTicket.headers.origin, server.origin)
  assert.equal(firstTicket.body, '{}')
  assert.equal(server.ticketRequests.some((request) => request.url.search !== ''), false)

  assert.equal(server.upgrades.length, 1)
  assert.equal(server.upgrades[0].headers.origin, server.origin)
  assert.equal(server.upgrades[0].headers.cookie, undefined)
  assert.deepEqual(server.upgrades[0].protocols, [
    'hermes-gateway-v1',
    'hermes-gateway-ticket.ticket-secret-1',
  ])
  assert.equal(server.upgrades[0].ticket, 'ticket-secret-1')

  const history = await harness.call('desktop.history', {
    session_id: 's1',
    profile: 'default',
    limit: 2,
  }) as Record<string, unknown>
  assert.ok(Array.isArray(history.messages))
  assert.equal(server.restRequests.length, 1)
  const firstRest = server.restRequests[0]
  assert.equal(firstRest.method, 'GET')
  assert.equal(firstRest.url.pathname, `${PREFIX}/api/sessions/s1/messages`)
  assert.equal(firstRest.url.searchParams.get('limit'), '2')
  assert.equal(firstRest.url.searchParams.get('order'), 'latest')
  assert.equal(firstRest.headers.cookie, 'hermes_session=cookie-secret-1; theme=dark')
  assert.equal(firstRest.headers.origin, server.origin)
  assert.equal(firstRest.headers['x-hermes-session-token'], undefined)
  assert.equal(firstRest.url.href.includes('cookie-secret'), false)

  const mark = harness.mark()
  server.dropConnections()
  await harness.waitForEvent(
    'connection.state',
    (data) => (data as { state?: string }).state === 'reconnecting',
    { from: mark, label: 'reconnecting state' },
  )
  const reconnected = await harness.waitForEvent(
    'connection.state',
    (data) => (data as { state?: string }).state === 'connected',
    { from: mark, timeoutMs: 10_000, label: 'connected after reconnect' },
  )
  assert.equal((reconnected.data as { canonical?: boolean }).canonical, true)

  assert.equal(server.ticketRequests.length, 2)
  const secondTicket = server.ticketRequests[1]
  assert.equal(secondTicket.headers.cookie, 'hermes_session=cookie-secret-2; theme=dark')
  assert.equal(secondTicket.headers.origin, server.origin)
  assert.equal(server.upgrades.length, 2)
  assert.equal(server.upgrades[1].headers.origin, server.origin)
  assert.deepEqual(server.upgrades[1].protocols, [
    'hermes-gateway-v1',
    'hermes-gateway-ticket.ticket-secret-2',
  ])

  const outbound = JSON.stringify(harness.messages)
  const logText = logs.join('\n')
  for (const secret of ['cookie-secret-1', 'cookie-secret-2', 'ticket-secret-1', 'ticket-secret-2']) {
    assert.equal(outbound.includes(secret), false, `outbound protocol leaked ${secret}`)
    assert.equal(logText.includes(secret), false, `bridge log leaked ${secret}`)
  }
})

test('remote history/live REST: same-origin Cookie/Origin, updateCookie, redirects and errors do not leak', async (t) => {
  let targetHits = 0
  const target = createServer((_req, res) => {
    targetHits += 1
    json(res, { stolen: true })
  })
  await new Promise<void>((resolve) => target.listen(0, '127.0.0.1', () => resolve()))
  const targetAddress = target.address() as AddressInfo
  t.after(async () => {
    target.closeAllConnections?.()
    await new Promise<void>((resolve) => target.close(() => resolve()))
  })

  const requests: RecordedRequest[] = []
  let sessionCounter = 0
  let mode: 'normal' | 'redirect' | 'denied' = 'normal'
  const server = createServer((req, res) => {
    void (async () => {
      const body = await readBody(req)
      const url = new URL(req.url ?? '/', 'http://127.0.0.1')
      const recorded: RecordedRequest = {
        method: req.method ?? 'GET',
        url,
        headers: req.headers,
        body,
      }
      requests.push(recorded)
      if (url.pathname.includes('/redirect')) {
        mode = 'redirect'
      } else if (url.pathname.includes('/denied')) {
        mode = 'denied'
      } else {
        mode = 'normal'
      }
      if (mode === 'redirect') {
        res.statusCode = 302
        res.setHeader('location', `http://127.0.0.1:${targetAddress.port}/steal`)
        res.end()
        return
      }
      if (mode === 'denied') {
        res.statusCode = 401
        res.end('{"detail":"denied cookie-secret-1"}')
        return
      }
      if (url.pathname.startsWith(`${PREFIX}/api/audio/voice-live/`)) {
        json(res, { ok: true, status: 'ready' })
        return
      }
      sessionCounter += 1
      res.statusCode = 200
      res.setHeader('content-type', 'application/json')
      if (sessionCounter === 1) {
        res.setHeader('set-cookie', 'hermes_session=cookie-secret-2; Path=/hermes; HttpOnly')
      }
      res.end(JSON.stringify(sessionPage(url.pathname.split('/').at(-2))))
    })().catch(() => {
      if (!res.headersSent) res.statusCode = 500
      if (!res.writableEnded) res.end('test handler failure')
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', () => resolve()))
  const address = server.address() as AddressInfo
  const origin = `http://127.0.0.1:${address.port}`
  t.after(async () => {
    server.closeAllConnections?.()
    await new Promise<void>((resolve) => server.close(() => resolve()))
  })

  const history = new DesktopHistory({
    mode: 'direct',
    url: `ws://127.0.0.1:${address.port}${PREFIX}/api/ws`,
    cookie: 'hermes_session=cookie-secret-1; theme=dark',
  })
  t.after(() => history.close())

  await history.messages({ session_id: 's1', limit: 2 })
  assert.equal(requests.length, 1)
  assert.equal(requests[0].url.pathname, `${PREFIX}/api/sessions/s1/messages`)
  assert.equal(requests[0].headers.cookie, 'hermes_session=cookie-secret-1; theme=dark')
  assert.equal(requests[0].headers.origin, origin)
  assert.equal(requests[0].headers['x-hermes-session-token'], undefined)

  await history.messages({ session_id: 's2', limit: 1 })
  assert.equal(requests.length, 2)
  assert.equal(requests[1].headers.cookie, 'hermes_session=cookie-secret-2; theme=dark')
  assert.equal(requests[1].headers.origin, origin)

  const live = await history.liveRequest('work', '/api/audio/voice-live/status')
  assert.deepEqual(live, { ok: true, status: 'ready' })
  assert.equal(requests.length, 3)
  assert.equal(requests[2].method, 'GET')
  assert.equal(requests[2].url.pathname, `${PREFIX}/api/audio/voice-live/status`)
  assert.equal(requests[2].url.searchParams.get('profile'), 'work')
  assert.equal(requests[2].headers.cookie, 'hermes_session=cookie-secret-2; theme=dark')
  assert.equal(requests[2].headers.origin, origin)

  await history.liveRequest('work', '/api/audio/voice-live/session', { sdp: 'offer' })
  assert.equal(requests.length, 4)
  assert.equal(requests[3].method, 'POST')
  assert.equal(requests[3].headers.cookie, 'hermes_session=cookie-secret-2; theme=dark')
  assert.equal(requests[3].headers.origin, origin)
  assert.equal(requests[3].headers['content-type'], 'application/json')

  history.updateCookie('hermes_session=cookie-secret-3; extra=1')
  await history.messages({ session_id: 's3' })
  assert.equal(requests[4].headers.cookie, 'hermes_session=cookie-secret-3; extra=1')
  assert.equal(requests[4].headers.origin, origin)

  await assert.rejects(
    () => history.messages({ session_id: 'redirect' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'REDIRECT')
      assert.equal(JSON.stringify(error).includes('cookie-secret'), false)
      return true
    },
  )
  assert.equal(targetHits, 0)

  await assert.rejects(
    () => history.messages({ session_id: 'denied' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'HTTP_ERROR')
      assert.equal(error.status, 401)
      assert.equal(error.message.includes('cookie-secret'), false)
      assert.equal(JSON.stringify(error).includes('cookie-secret'), false)
      return true
    },
  )
  assert.equal(targetHits, 0)
})

test('remote cookie validation: rejects query/credentials/empty cookie and preserves old direct mode', async () => {
  assert.throws(
    () => new DesktopHistory({
      mode: 'direct',
      url: 'ws://example.test/hermes/api/ws?token=legacy',
      cookie: 'hermes_session=abc',
    }),
    (error: unknown) => error instanceof HistoryError && error.code === 'INVALID_PARAMS',
  )
  assert.throws(
    () => new DesktopHistory({
      mode: 'direct',
      url: 'ws://example.test/hermes/api/ws',
      cookie: '   ',
    }),
    (error: unknown) => error instanceof HistoryError && error.code === 'INVALID_PARAMS',
  )
  assert.throws(
    () => new DesktopHistory({
      mode: 'local',
      url: 'ws://example.test/api/ws',
      cookie: 'hermes_session=abc',
    }),
    (error: unknown) => error instanceof HistoryError && error.code === 'INVALID_PARAMS',
  )
  assert.throws(
    () => new DesktopHistory({
      mode: 'direct',
      url: 'http://example.test/api/ws',
      cookie: 'hermes_session=abc',
    }),
    (error: unknown) => error instanceof HistoryError && error.code === 'INVALID_PARAMS',
  )

  const legacy = new DirectAttachProvider({ url: 'ws://example.test/api/ws', protocols: [] })
  assert.deepEqual((await legacy.attach()).protocols, [])
  const legacyDefault = new DirectAttachProvider({ url: 'ws://example.test/api/ws' })
  assert.deepEqual((await legacyDefault.attach()).protocols, ['hermes-gateway-v1'])
})

test('remote cookie bridge validation and ticket failure do not leak secrets', async (t) => {
  const logs: string[] = []
  const harness = new BridgeHarness({ log: (line) => logs.push(line) })
  t.after(async () => {
    await harness.bridge.shutdown()
  })

  for (const params of [
    { mode: 'direct', url: 'ws://example.test/api/ws', cookie: '' },
    { mode: 'direct', url: 'ws://example.test/api/ws', cookie: '  ' },
    { mode: 'direct', url: 'ws://example.test/api/ws', cookie: 'a=b\r\nInjected: yes' },
    { mode: 'direct', url: 'ws://example.test/api/ws?token=legacy', cookie: 'a=b' },
    { mode: 'direct', url: 'http://example.test/api/ws', cookie: 'a=b' },
    { mode: 'direct', url: 'ws://user:pass@example.test/api/ws', cookie: 'a=b' },
    { mode: 'direct', url: 'ws://example.test/prefix', cookie: 'a=b' },
  ]) {
    const error = await harness.callError('connect', params)
    assert.equal(error.code, 'INVALID_PARAMS')
    assert.equal(JSON.stringify(error).includes('Injected'), false)
  }

  const server = await startRemoteServer(t)
  let redirectHits = 0
  const target = createServer((_req, res) => {
    redirectHits += 1
    json(res, { ticket: 'stolen' })
  })
  await new Promise<void>((resolve) => target.listen(0, '127.0.0.1', () => resolve()))
  const targetAddress = target.address() as AddressInfo
  t.after(async () => {
    target.closeAllConnections?.()
    await new Promise<void>((resolve) => target.close(() => resolve()))
  })
  server.ticketHandler = (_request, res) => {
    res.statusCode = 302
    res.setHeader('location', `http://127.0.0.1:${targetAddress.port}/steal`)
    res.end()
  }

  const error = await harness.callError('connect', {
    mode: 'direct',
    url: server.wsUrl,
    cookie: 'hermes_session=bridge-cookie-secret',
    timeoutMs: 2000,
  })
  assert.equal(error.code, 'CONNECT_FAILED')
  assert.match(error.message, /redirected/)
  assert.equal(redirectHits, 0)
  assert.equal(JSON.stringify(error).includes('bridge-cookie-secret'), false)
  assert.equal(JSON.stringify(harness.messages).includes('bridge-cookie-secret'), false)
  assert.equal(logs.join('\n').includes('bridge-cookie-secret'), false)
})

test('remote ticket failure: redirects not followed, invalid tickets rejected, timeout bounded and no cookie leak', async (t) => {
  const server = await startRemoteServer(t)
  const provider = new DirectAttachProvider({
    url: server.wsUrl,
    cookie: 'hermes_session=secret-cookie-value',
  })

  let redirectHits = 0
  const redirectTarget = createServer((_req, res) => {
    redirectHits += 1
    json(res, { ticket: 'stolen' })
  })
  await new Promise<void>((resolve) => redirectTarget.listen(0, '127.0.0.1', () => resolve()))
  const redirectAddress = redirectTarget.address() as AddressInfo
  t.after(async () => {
    redirectTarget.closeAllConnections?.()
    await new Promise<void>((resolve) => redirectTarget.close(() => resolve()))
  })

  server.ticketHandler = (_request, res) => {
    res.statusCode = 302
    res.setHeader('location', `http://127.0.0.1:${redirectAddress.port}/steal`)
    res.end()
  }
  await assert.rejects(
    () => provider.attach({ start: true, recover: false, timeoutMs: 1000 }),
    (error: unknown) => {
      assert.ok(error instanceof Error)
      assert.equal((error as { code?: string }).code, 'ATTACH_FAILED')
      assert.match(error.message, /redirected/)
      assert.equal(JSON.stringify(error).includes('secret-cookie-value'), false)
      return true
    },
  )
  assert.equal(redirectHits, 0)

  server.ticketHandler = (_request, res) => {
    json(res, { ticket: 'invalid ticket with spaces' })
  }
  await assert.rejects(
    () => provider.attach({ start: true, recover: false, timeoutMs: 1000 }),
    (error: unknown) => {
      assert.ok(error instanceof Error)
      assert.equal((error as { code?: string }).code, 'ATTACH_FAILED')
      assert.equal(error.message.includes('secret-cookie-value'), false)
      return true
    },
  )

  server.ticketHandler = async (_request, res) => {
    res.statusCode = 401
    res.end('{"detail":"secret-cookie-value"}')
  }
  await assert.rejects(
    () => provider.attach({ start: true, recover: false, timeoutMs: 1000 }),
    (error: unknown) => {
      assert.ok(error instanceof Error)
      assert.equal((error as { code?: string }).code, 'ATTACH_FAILED')
      assert.equal(error.message, 'Gateway ticket request failed (HTTP 401)')
      assert.equal(JSON.stringify(error).includes('secret-cookie-value'), false)
      return true
    },
  )

  server.ticketHandler = () => new Promise(() => {})
  const startedAt = Date.now()
  await assert.rejects(
    () => provider.attach({ start: true, recover: false, timeoutMs: 150 }),
    (error: unknown) => {
      assert.ok(error instanceof Error)
      assert.equal((error as { code?: string }).code, 'ATTACH_TIMEOUT')
      assert.match(error.message, /timed out/)
      assert.equal(error.message.includes('secret-cookie-value'), false)
      return true
    },
  )
  assert.ok(Date.now() - startedAt < 1500)
})
