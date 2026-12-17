import assert from 'node:assert/strict'
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'

import { DesktopHistory, HistoryError } from '../src/desktop-history.ts'
import {
  clearTranscriptTailPaging,
  createTranscriptTailRefresh,
  recordTranscriptBackfillPage,
  recordTranscriptTail,
  rewindTranscriptTail,
  transcriptTailState,
} from '../../third_party/hermes-desktop/src/store/transcript-tail.ts'

interface GoldenStep {
  input: { op: 'tail' | 'older' | 'refresh' | 'release'; start: number; last?: number }
  state: Record<string, unknown>
}

interface TestServer {
  port: number
  origin: string
  requests: Array<{ url: URL; headers: IncomingMessage['headers']; method: string }>
  close: () => Promise<void>
}

async function startServer(
  handler: (req: IncomingMessage, res: ServerResponse, body: Buffer) => void | Promise<void>,
): Promise<TestServer> {
  const requests: TestServer['requests'] = []
  const server = createServer((req, res) => {
    const chunks: Buffer[] = []
    req.on('data', chunk => chunks.push(Buffer.from(chunk)))
    req.on('end', () => {
      const url = new URL(req.url ?? '/', 'http://127.0.0.1')
      requests.push({ url, headers: req.headers, method: req.method ?? 'GET' })
      Promise.resolve(handler(req, res, Buffer.concat(chunks))).catch(() => {
        if (!res.headersSent) res.statusCode = 500
        res.end('test handler failure')
      })
    })
  })
  await new Promise<void>((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => resolve())
  })
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('server did not bind a port')
  return {
    port: address.port,
    origin: `http://127.0.0.1:${address.port}`,
    requests,
    close: async () => {
      server.closeAllConnections?.()
      await new Promise<void>((resolve) => server.close(() => resolve()))
    },
  }
}

function json(res: ServerResponse, body: unknown, status = 200): void {
  res.statusCode = status
  res.setHeader('content-type', 'application/json')
  res.end(JSON.stringify(body))
}

function makeFakeHermes(body: string): { bin: string; dir: string } {
  const dir = mkdtempSync(join(tmpdir(), 'hgo-history-'))
  const bin = join(dir, 'hermes')
  writeFileSync(bin, `#!${process.execPath}\n${body}\n`, 'utf8')
  chmodSync(bin, 0o755)
  return { bin, dir }
}

function fakeTicketServe(options: {
  apiOrigin: string
  instanceId: string
  profileId: string
  pidFile?: string
  hello?: boolean
}): string {
  return `
const fs = require('node:fs')
const args = process.argv.slice(2)
const expectedArgs = ${JSON.stringify(['--profile', 'local-prof', 'gateway', 'tickets', '--serve'])}
if (JSON.stringify(args) !== JSON.stringify(expectedArgs)) {
  process.stderr.write('unexpected args: ' + JSON.stringify(args) + '\\n')
  process.exit(9)
}
${options.pidFile ? `fs.writeFileSync(${JSON.stringify(options.pidFile)}, String(process.pid))` : ''}
const hello = { type: 'hello', protocol: 1, endpoint: { profile_id: ${JSON.stringify(options.profileId)}, instance_id: ${JSON.stringify(options.instanceId)}, api_origin: ${JSON.stringify(options.apiOrigin)} } }
if (${options.hello === false ? 'false' : 'true'}) process.stdout.write(JSON.stringify(hello) + '\\n')
let count = 0
let buffer = ''
process.stdin.setEncoding('utf8')
process.stdin.on('data', chunk => {
  buffer += chunk
  for (;;) {
    const newline = buffer.indexOf('\\n')
    if (newline < 0) break
    const line = buffer.slice(0, newline).trim()
    buffer = buffer.slice(newline + 1)
    if (!line) continue
    const request = JSON.parse(line)
    if (request.purpose !== 'native-http') {
      process.stdout.write(JSON.stringify({ id: request.id, ok: false, error: { code: 'unsupported_purpose', message: 'bad' } }) + '\\n')
      continue
    }
    const profile = request.profile || 'launch'
    count += 1
    process.stdout.write(JSON.stringify({ id: request.id, ok: true, ticket: 'ticket:' + profile + ':' + count, expires_in: 30 }) + '\\n')
  }
})
process.stdin.on('end', () => process.exit(0))
`
}

async function waitGone(pid: number, timeoutMs = 2000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try {
      process.kill(pid, 0)
    } catch {
      return
    }
    await new Promise(resolve => setTimeout(resolve, 20))
  }
  throw new Error(`process ${pid} still alive`)
}

test('history-golden.json：解锁版 transcript-tail 与冻结基线逐字一致', () => {
  clearTranscriptTailPaging()
  const goldenText = readFileSync(new URL('./history-golden.json', import.meta.url), 'utf8')
  const golden = JSON.parse(goldenText) as GoldenStep[]
  const range = (start: number, end: number) =>
    Array.from({ length: end - start + 1 }, (_, i) => ({ rowId: start + i, serverRowSpan: 1 }))
  const actual: GoldenStep[] = []

  for (const step of golden) {
    const { op, start, last } = step.input
    const page = {
      messages: range(start, start + 119).map(({ rowId }) => ({ content: `m${rowId}`, id: rowId, role: 'user' })),
      pagination: {
        has_more: true,
        limit: 120,
        next_cursor: `cursor-${start}`,
        offset: 0,
        order: 'latest',
        returned: 120,
      },
    }
    if (op === 'tail') recordTranscriptTail('s1', page as never)
    if (op === 'older') recordTranscriptBackfillPage('s1', page as never, undefined, { usedCursor: true })
    if (op === 'refresh') {
      const refresh = createTranscriptTailRefresh()
      refresh.sink.capture('s1', page as never)
      refresh.commit(range(61, 300), range(61, last ?? 0))
    }
    if (op === 'release') rewindTranscriptTail('s1', start)
    actual.push({
      input: step.input,
      state: transcriptTailState('s1') as unknown as Record<string, unknown>,
    })
  }

  assert.equal(actual.length, golden.length)
  assert.equal(JSON.stringify(actual, null, 2) + '\n', goldenText)
  clearTranscriptTailPaging()
})

test('direct 模式：远端令牌只进 X-Hermes-Session-Token 头，支持游标翻页', async (t) => {
  clearTranscriptTailPaging()
  const server = await startServer((req, res) => {
    assert.equal(req.headers['x-hermes-session-token'], 'secret-token')
    assert.equal(req.headers['authorization'], undefined)
    assert.equal(req.url?.includes('secret-token'), false)
    assert.equal(req.url?.includes('token='), false)
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    assert.equal(url.pathname, '/hermes/api/sessions/s1/messages')
    assert.equal(url.searchParams.get('profile'), 'work')
    assert.equal(url.searchParams.get('limit'), '2')
    assert.equal(url.searchParams.get('order'), 'latest')
    assert.equal(url.searchParams.get('include_compacted'), 'true')
    assert.equal(url.searchParams.get('tool_preview_chars'), '2048')

    if (url.searchParams.get('before_cursor') === 'cursor-11') {
      assert.equal(url.searchParams.has('offset'), false)
      json(res, {
        session_id: 's1',
        profile: 'work',
        messages: [
          { id: 9, role: 'user', content: 'u9' },
          { id: 10, role: 'assistant', content: 'a10' },
        ],
        pagination: { has_more: false, limit: 2, next_cursor: null, offset: 0, order: 'latest', returned: 2 },
      })
      return
    }

    json(res, {
      session_id: 's1',
      profile: 'work',
      messages: [
        { id: 11, role: 'user', content: 'u11' },
        { id: 12, role: 'assistant', content: 'a12' },
      ],
      pagination: { has_more: true, limit: 2, next_cursor: 'cursor-11', offset: 0, order: 'latest', returned: 2 },
    })
  })
  t.after(() => server.close())

  const history = new DesktopHistory({
    mode: 'direct',
    url: `ws://127.0.0.1:${server.port}/hermes/api/ws?token=secret-token`,
    profileId: 'work',
    instanceId: 'remote-instance',
  })
  t.after(() => history.close())

  const first = await history.messages({ session_id: 's1', profile: 'work', limit: 2 })
  assert.deepEqual(first.messages.map(row => row.id), [11, 12])
  assert.equal(first.pagination?.next_cursor, 'cursor-11')
  assert.deepEqual(first.tail, {
    cursorBacked: true,
    nextCursor: 'cursor-11',
    nextOffset: 2,
    oldestRowId: 11,
    possiblyTruncated: true,
    profile: 'work',
  })

  const other = new DesktopHistory({ mode: 'direct', url: `ws://127.0.0.1:${server.port}/api/ws` })
  await assert.rejects(other.messages({ session_id: 's1', profile: 'work', older: true }), { code: 'NO_TAIL' })
  await assert.rejects(history.messages({ session_id: 's1', profile: 'other', older: true }), { code: 'NO_TAIL' })
  other.close()
  const older = await history.messages({ session_id: 's1', profile: 'work', limit: 2, older: true })
  assert.deepEqual(older.messages.map(row => row.id), [9, 10])
  assert.equal(older.pagination?.has_more, false)
  assert.deepEqual(older.tail, {
    cursorBacked: true,
    nextOffset: 4,
    oldestRowId: 9,
    possiblyTruncated: false,
    profile: 'work',
  })
  assert.equal(server.requests.length, 2)
  assert.equal(JSON.stringify(first).includes('secret-token'), false)
  assert.equal(JSON.stringify(older).includes('secret-token'), false)
})

test('direct 模式：旧后端无游标时用 offset 回退，并识别忽略 order 的旧页', async (t) => {
  clearTranscriptTailPaging()
  let mode: 'offset' | 'orderless' = 'offset'
  const server = await startServer((_req, res) => {
    const url = new URL(_req.url ?? '/', 'http://127.0.0.1')
    if (mode === 'offset') {
      if (url.searchParams.get('offset') === '2') {
        json(res, {
          session_id: 's2',
          messages: [{ id: 20, role: 'user', content: 'u20' }],
          pagination: { limit: 2, offset: 2, order: 'latest', returned: 1 },
        })
      } else {
        json(res, {
          session_id: 's2',
          messages: [
            { id: 21, role: 'user', content: 'u21' },
            { id: 22, role: 'assistant', content: 'a22' },
          ],
          pagination: { limit: 2, offset: 0, order: 'latest', returned: 2 },
        })
      }
      return
    }
    json(res, {
      session_id: 's3',
      messages: [
        { id: 1, role: 'user', content: 'u1' },
        { id: 2, role: 'assistant', content: 'a2' },
        { id: 3, role: 'user', content: 'u3' },
      ],
      pagination: { limit: 5, offset: 0, returned: 3 },
    })
  })
  t.after(() => server.close())

  const history = new DesktopHistory({ mode: 'direct', url: `ws://127.0.0.1:${server.port}/api/ws` })
  t.after(() => history.close())

  const first = await history.messages({ session_id: 's2', limit: 2 })
  assert.equal(first.tail?.cursorBacked, undefined)
  assert.equal(first.tail?.possiblyTruncated, true)
  assert.equal(first.tail?.nextOffset, 2)

  const older = await history.messages({ session_id: 's2', limit: 2, older: true })
  assert.deepEqual(older.messages.map(row => row.id), [20])
  assert.equal(older.tail?.nextOffset, 3)
  assert.equal(older.tail?.possiblyTruncated, false)
  assert.equal(server.requests[1].url.searchParams.get('offset'), '2')

  mode = 'orderless'
  const orderless = await history.messages({ session_id: 's3', limit: 5 })
  assert.deepEqual(orderless.messages.map(row => row.id), [1, 2, 3])
  assert.equal(orderless.pagination, undefined)
  assert.equal(orderless.tail?.possiblyTruncated, false)
  assert.equal(server.requests.length, 3)
})

test('direct 模式：拒绝重定向与错误响应，不泄露令牌', async (t) => {
  clearTranscriptTailPaging()
  let targetHits = 0
  const target = await startServer((_req, res) => {
    targetHits += 1
    json(res, { stolen: true })
  })
  t.after(() => target.close())
  const server = await startServer((req, res) => {
    if (req.url?.startsWith('/api/sessions/redirected/')) {
      res.statusCode = 302
      res.setHeader('location', `${target.origin}/steal`)
      res.end()
      return
    }
    res.statusCode = 401
    res.end('{"detail":"bad secret-token"}')
  })
  t.after(() => server.close())

  const history = new DesktopHistory({
    mode: 'direct',
    url: `ws://127.0.0.1:${server.port}/api/ws?token=secret-token`,
  })
  t.after(() => history.close())

  await assert.rejects(
    () => history.messages({ session_id: 'redirected' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'REDIRECT')
      assert.equal(error.message.includes('secret-token'), false)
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
      assert.equal(error.message.includes('secret-token'), false)
      assert.equal(JSON.stringify(error).includes('secret-token'), false)
      return true
    },
  )

  await assert.rejects(
    () => history.messages({ session_id: 'denied', older: true }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'NO_TAIL')
      return true
    },
  )
})

test('local 模式：ticket 走 native-http 头部，profile 路由按请求 mint，close 清理缓存与子进程', async (t) => {
  clearTranscriptTailPaging()
  const server = await startServer((req, res) => {
    const ticket = req.headers['x-hermes-gateway-ticket']
    assert.ok(typeof ticket === 'string')
    assert.match(ticket, /^ticket:work:\d+$/)
    assert.equal(req.url?.includes('ticket:'), false)
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    assert.equal(url.pathname, '/api/sessions/s1/messages')
    assert.equal(url.searchParams.get('profile'), 'work')
    assert.equal(url.searchParams.get('limit'), '3')
    assert.equal(url.searchParams.get('order'), 'latest')
    json(res, {
      session_id: 's1',
      profile: 'work',
      messages: [
        { id: 31, role: 'user', content: 'u31' },
        { id: 32, role: 'assistant', content: 'a32' },
        { id: 33, role: 'user', content: 'u33' },
      ],
      pagination: { has_more: true, limit: 3, next_cursor: 'cursor-31', offset: 0, order: 'latest', returned: 3 },
    })
  })
  t.after(() => server.close())

  const pidDir = mkdtempSync(join(tmpdir(), 'hgo-history-'))
  const pidFile = join(pidDir, 'pid')
  t.after(() => rmSync(pidDir, { recursive: true, force: true }))
  const fake = makeFakeHermes(
    fakeTicketServe({
      apiOrigin: server.origin,
      instanceId: 'local-instance',
      profileId: '/home/hermes/.hermes',
      pidFile,
    }),
  )
  t.after(() => rmSync(fake.dir, { recursive: true, force: true }))

  const history = new DesktopHistory({
    mode: 'local',
    url: `ws://127.0.0.1:${server.port}/api/ws`,
    profileId: '/home/hermes/.hermes',
    instanceId: 'local-instance',
    hermesBin: fake.bin,
    profile: 'local-prof',
  })

  const result = await history.messages({ session_id: 's1', profile: 'work', limit: 3 })
  assert.deepEqual(result.messages.map(row => row.id), [31, 32, 33])
  assert.equal(result.tail?.nextCursor, 'cursor-31')
  assert.equal(result.tail?.nextOffset, 3)
  assert.equal(JSON.stringify(result).includes('ticket:'), false)
  assert.equal(server.requests.length, 1)
  assert.equal(server.requests[0].url.searchParams.get('profile'), 'work')

  const pid = Number(readFileSync(pidFile, 'utf8'))
  assert.ok(pid > 0)
  history.close()
  assert.equal(transcriptTailState('s1', 'work'), undefined)
  await waitGone(pid)
})

test('local 模式：hello 与连接实例/Profile 不符或超时都拒绝，不发起 HTTP', async (t) => {
  clearTranscriptTailPaging()
  const server = await startServer((_req, res) => {
    json(res, { session_id: 's1', messages: [], pagination: { limit: 1, offset: 0, order: 'latest', returned: 0 } })
  })
  t.after(() => server.close())

  const mismatch = makeFakeHermes(
    fakeTicketServe({
      apiOrigin: server.origin,
      instanceId: 'other-instance',
      profileId: '/home/hermes/.hermes',
    }),
  )
  t.after(() => rmSync(mismatch.dir, { recursive: true, force: true }))
  const history1 = new DesktopHistory({
    mode: 'local',
    url: `ws://127.0.0.1:${server.port}/api/ws`,
    profileId: '/home/hermes/.hermes',
    instanceId: 'expected-instance',
    hermesBin: mismatch.bin,
    profile: 'local-prof',
  })
  t.after(() => history1.close())
  await assert.rejects(
    () => history1.messages({ session_id: 's1' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'TICKET_FAILED')
      return true
    },
  )

  const wrongProfile = makeFakeHermes(
    fakeTicketServe({
      apiOrigin: server.origin,
      instanceId: 'expected-instance',
      profileId: '/home/hermes/.other',
    }),
  )
  t.after(() => rmSync(wrongProfile.dir, { recursive: true, force: true }))
  const history2 = new DesktopHistory({
    mode: 'local',
    url: `ws://127.0.0.1:${server.port}/api/ws`,
    profileId: '/home/hermes/.hermes',
    instanceId: 'expected-instance',
    hermesBin: wrongProfile.bin,
    profile: 'local-prof',
  })
  t.after(() => history2.close())
  await assert.rejects(() => history2.messages({ session_id: 's1' }))

  const oldHello = process.env.HERMES_GO_HISTORY_HELLO_TIMEOUT_MS
  process.env.HERMES_GO_HISTORY_HELLO_TIMEOUT_MS = '120'
  t.after(() => {
    if (oldHello === undefined) delete process.env.HERMES_GO_HISTORY_HELLO_TIMEOUT_MS
    else process.env.HERMES_GO_HISTORY_HELLO_TIMEOUT_MS = oldHello
  })
  const silent = makeFakeHermes('setInterval(() => {}, 1000)')
  t.after(() => rmSync(silent.dir, { recursive: true, force: true }))
  const history3 = new DesktopHistory({
    mode: 'local',
    url: `ws://127.0.0.1:${server.port}/api/ws`,
    instanceId: 'expected-instance',
    hermesBin: silent.bin,
  })
  t.after(() => history3.close())
  await assert.rejects(
    () => history3.messages({ session_id: 's1' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'TIMEOUT')
      return true
    },
  )
  assert.equal(server.requests.length, 0)
})

test('local 模式：close 取消正在进行的 HTTP 请求并结束 ticket 进程', async (t) => {
  clearTranscriptTailPaging()
  let releaseRequest!: () => void
  const requestSeen = new Promise<void>((resolve) => {
    releaseRequest = resolve
  })
  const server = await startServer((_req, res) => {
    releaseRequest()
    // Keep the response open so close() has to abort the in-flight fetch.
    res.statusCode = 200
    res.flushHeaders()
  })
  t.after(() => server.close())

  const dir = mkdtempSync(join(tmpdir(), 'hgo-history-'))
  const pidFile = join(dir, 'pid')
  const fake = makeFakeHermes(
    fakeTicketServe({
      apiOrigin: server.origin,
      instanceId: 'local-instance',
      profileId: '/home/hermes/.hermes',
      pidFile,
    }),
  )
  t.after(() => rmSync(fake.dir, { recursive: true, force: true }))
  // fakeTicketServe asserts --profile local-prof in argv.
  const history = new DesktopHistory({
    mode: 'local',
    url: `ws://127.0.0.1:${server.port}/api/ws`,
    profileId: '/home/hermes/.hermes',
    instanceId: 'local-instance',
    hermesBin: fake.bin,
    profile: 'local-prof',
  })
  const pending = history.messages({ session_id: 's1' })
  await requestSeen
  const pid = Number(readFileSync(pidFile, 'utf8'))
  history.close()
  await assert.rejects(pending, (error: unknown) => {
    assert.ok(error instanceof HistoryError)
    assert.equal(error.code, 'CLOSED')
    return true
  })
  await waitGone(pid)
})

test('参数校验与 close 幂等', async () => {
  clearTranscriptTailPaging()
  assert.throws(() => new DesktopHistory({ mode: 'local', url: 'ftp://x' } as never))
  const history = new DesktopHistory({ mode: 'direct', url: 'ws://127.0.0.1:1/api/ws' })
  await assert.rejects(() => history.messages({ session_id: '' }), (error: unknown) => {
    assert.ok(error instanceof HistoryError)
    assert.equal(error.code, 'INVALID_PARAMS')
    return true
  })
  await assert.rejects(() => history.messages({ session_id: 's', limit: 0 }), /limit/)
  await assert.rejects(() => history.messages({ session_id: 's', older: 'yes' }), /older/)
  history.close()
  history.close()
  await assert.rejects(
    () => history.messages({ session_id: 's' }),
    (error: unknown) => {
      assert.ok(error instanceof HistoryError)
      assert.equal(error.code, 'CLOSED')
      return true
    },
  )
})
