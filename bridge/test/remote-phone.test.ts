import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test, type TestContext } from 'node:test'

import { ServerRequestDispatchChain } from '../src/bridge.ts'
import type { ServerRequest } from '../src/official.ts'
import { RemotePhone, type PhoneDispatcherContext } from '../src/remote-phone.ts'
import { BridgeHarness } from './harness.ts'
import { FakeHermesGateway } from './fake-gateway.ts'

type Reply =
  | { result: Record<string, unknown> }
  | { error: { code: number; message: string } }

function makeRequest(
  method: string,
  params: Record<string, unknown>,
  replayed = false,
): { request: ServerRequest; response: Promise<Reply>; replies: Reply[] } {
  const replies: Reply[] = []
  let settle!: (reply: Reply) => void
  const response = new Promise<Reply>((resolve) => {
    settle = resolve
  })
  const request: ServerRequest = {
    id: 'req-1',
    method,
    params,
    ...(replayed ? { replayed: true } : {}),
    respond(result) {
      const reply: Reply = { result }
      replies.push(reply)
      settle(reply)
      return true
    },
    fail(code, message) {
      const reply: Reply = { error: { code, message } }
      replies.push(reply)
      settle(reply)
      return true
    },
  }
  return { request, response, replies }
}

function setEnv(t: TestContext, values: Record<string, string | undefined>): void {
  const previous = new Map<string, string | undefined>()
  for (const [key, value] of Object.entries(values)) {
    previous.set(key, process.env[key])
    if (value === undefined) delete process.env[key]
    else process.env[key] = value
  }
  t.after(() => {
    for (const [key, value] of previous) {
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
  })
}

function pythonFixture(t: TestContext, source: string): string {
  const root = mkdtempSync(join(tmpdir(), 'remote-phone-test-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(join(root, 'hermes_mcp'))
  writeFileSync(join(root, 'hermes_mcp', '__init__.py'), '')
  writeFileSync(join(root, 'hermes_mcp', 'remote_worker.py'), source)
  return root
}

function phoneParams(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    plugin: 'hermes-phone',
    name: 'phone.call',
    session_id: 'session-1',
    payload: {
      name: 'apps',
      args: {},
      turn: 'turn-1',
      call: 'call-1',
    },
    ...overrides,
  }
}

const activeContext: PhoneDispatcherContext = {
  direct: true,
  connected: true,
  holdsSession: () => true,
}

test('通用分发链按注册顺序尝试，未命中返回 false，命中后停止', () => {
  const chain = new ServerRequestDispatchChain()
  const seen: string[] = []
  const removeFirst = chain.use(() => {
    seen.push('first')
    return false
  })
  chain.use(() => {
    seen.push('second')
  })
  const hit = makeRequest('plugin.request', { plugin: 'other' })
  assert.equal(chain.dispatch(hit.request), true)
  assert.deepEqual(seen, ['first', 'second'])
  assert.deepEqual(hit.replies, [])

  removeFirst()
  const missChain = new ServerRequestDispatchChain()
  const miss = makeRequest('plugin.request', { plugin: 'other' })
  assert.equal(missChain.dispatch(miss.request), false)
  assert.deepEqual(miss.replies, [])
})

test('分发链捕获处理器异常并回复 -32603', () => {
  const chain = new ServerRequestDispatchChain()
  chain.use(() => {
    throw new Error('boom')
  })
  const { request, replies } = makeRequest('plugin.request', { plugin: 'other' })
  assert.equal(chain.dispatch(request), true)
  assert.equal(replies.length, 1)
  assert.equal('error' in replies[0] && replies[0].error.code, -32603)
})

test('手机分发器自主匹配、校验会话与重放，未命中交回旧处理器', async () => {
  const phone = new RemotePhone()
  const other = makeRequest('plugin.request', { plugin: 'other' })
  assert.equal(phone.handleRequest(other.request, activeContext), false)
  assert.deepEqual(other.replies, [])

  const notDirect = makeRequest('plugin.request', phoneParams())
  assert.equal(phone.handleRequest(notDirect.request, { ...activeContext, direct: false }), true)
  assert.deepEqual(notDirect.replies, [{ error: { code: -32600, message: '手机请求不属于当前活动会话' } }])

  const notConnected = makeRequest('plugin.request', phoneParams())
  assert.equal(phone.handleRequest(notConnected.request, { ...activeContext, connected: false }), true)
  assert.equal('error' in notConnected.replies[0] && notConnected.replies[0].error.code, -32600)

  const unheld = makeRequest('plugin.request', phoneParams())
  assert.equal(phone.handleRequest(unheld.request, { ...activeContext, holdsSession: () => false }), true)
  assert.equal('error' in unheld.replies[0] && unheld.replies[0].error.code, -32600)

  const replayed = makeRequest('plugin.request', phoneParams(), true)
  assert.equal(phone.handleRequest(replayed.request, activeContext), true)
  assert.equal('error' in replayed.replies[0] && replayed.replies[0].error.code, -32600)

  const badName = makeRequest('plugin.request', phoneParams({ name: 'not.phone' }))
  assert.equal(phone.handleRequest(badName.request, activeContext), true)
  assert.deepEqual(badName.replies, [{ error: { code: -32602, message: '手机调用参数无效' } }])
})

test('手机分发器保持普通 phone.call 参数转发与回执协议', async (t) => {
  const root = pythonFixture(t, [
    'import json, sys',
    'request = json.loads(sys.stdin.readline())',
    'print(json.dumps({"ok": True, "value": {"echo": request}}, ensure_ascii=False), flush=True)',
  ].join('\n'))
  setEnv(t, {
    HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json',
    PYTHONPATH: root,
  })
  const phone = new RemotePhone()
  t.after(() => phone.close())
  const { request, response } = makeRequest('plugin.request', phoneParams())
  assert.equal(phone.handleRequest(request, activeContext), true)
  const reply = await response
  assert.ok('result' in reply)
  const value = reply.result as { ok: boolean; value: { echo: Record<string, unknown> } }
  assert.equal(value.ok, true)
  assert.equal(value.value.echo.session, 'session-1')
  assert.equal(value.value.echo.turn, 'turn-1')
  assert.equal(value.value.echo.name, 'apps')
  assert.equal(value.value.echo.call, 'call-1')
})

test('未命中的 plugin.request 仍交由旧 desktop.server_request 流程处理', async (t) => {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  await harness.call('connect', { mode: 'direct', url: gateway.url })
  const mark = harness.mark()
  const sent = gateway.sendServerRequest('plugin.request', { plugin: 'other', name: 'ping', payload: {} })
  const event = await harness.waitForEvent(
    'desktop.server_request',
    (data) => (data as { requestId?: string }).requestId === sent.id,
    { from: mark, label: 'legacy plugin.request' },
  )
  assert.equal((event.data as { method: string }).method, 'plugin.request')
  assert.deepEqual(await harness.call('desktop.respond', { requestId: sent.id, result: { ok: true, value: 1 } }), {
    delivered: true,
  })
  assert.deepEqual((await sent.response).result, { ok: true, value: 1 })
})

test('catalog 使用同 worker 解释器与 PYTHONPATH 读取工具清单', async (t) => {
  const marker = join(mkdtempSync(join(tmpdir(), 'remote-phone-marker-')), 'marker.json')
  t.after(() => rmSync(join(marker, '..'), { recursive: true, force: true }))
  const root = pythonFixture(t, [
    'import json, os, sys',
    'open(os.environ["CATALOG_MARKER"], "w", encoding="utf-8").write(json.dumps({',
    '    "argv": sys.argv, "dont_write_bytecode": sys.flags.dont_write_bytecode,',
    '    "pythonpath": os.environ.get("PYTHONPATH"),',
    '}))',
    'print(json.dumps({',
    '    "tools": [{"name": "phone_apps", "description": "查询应用",',
    '               "parameters": {"type": "object", "properties": {}}}],',
    '    "platforms": ["cli"],',
    '}, ensure_ascii=False))',
  ].join('\n'))
  setEnv(t, {
    HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json',
    PYTHONPATH: root,
    CATALOG_MARKER: marker,
  })
  const catalog = await new RemotePhone().catalog()
  assert.deepEqual(catalog, {
    tools: [{ name: 'phone_apps', description: '查询应用', parameters: { type: 'object', properties: {} } }],
    platforms: ['cli'],
  })
  const seen = JSON.parse(readFileSync(marker, 'utf8')) as {
    argv: string[]
    dont_write_bytecode: number
    pythonpath: string
  }
  assert.equal(seen.argv[0].endsWith('remote_worker.py'), true)
  assert.deepEqual(seen.argv.slice(1), ['--catalog'])
  assert.equal(seen.dont_write_bytecode, 1)
  assert.equal(seen.pythonpath, root)
})

test('catalog 拒绝超时、超大输出、失败退出与无效清单', async (t) => {
  setEnv(t, { HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json' })
  const timeoutRoot = pythonFixture(t, 'import time\ntime.sleep(10)\n')
  setEnv(t, { PYTHONPATH: timeoutRoot })
  await assert.rejects(new RemotePhone().catalog({ timeoutMs: 50 }), /超时/)

  const hugeRoot = pythonFixture(t, [
    'import json',
    'print(json.dumps({"tools": [], "platforms": ["cli"], "padding": "x" * 4096}))',
  ].join('\n'))
  setEnv(t, { PYTHONPATH: hugeRoot })
  await assert.rejects(new RemotePhone().catalog({ maxBytes: 128 }), /过大|大小|长度/)

  const failedRoot = pythonFixture(t, 'raise SystemExit(2)\n')
  setEnv(t, { PYTHONPATH: failedRoot })
  await assert.rejects(new RemotePhone().catalog(), /失败/)

  const invalidRoot = pythonFixture(t, 'print("{\\"tools\\": [], \\"platforms\\": [\\"tui\\"]}")\n')
  setEnv(t, { PYTHONPATH: invalidRoot })
  await assert.rejects(new RemotePhone().catalog(), /清单|无效/)
})

test('catalog 透传可选版本化 sdk 元数据并拒绝畸形目录', async (t) => {
  const sdk = {
    version: 1,
    groups: {
      phone_media: {
        namespace: 'media',
        actions: { list: { name: 'list', native: 'media', accepts: ['Image'] } },
      },
    },
  }
  const root = pythonFixture(t, [
    'import json',
    'print(json.dumps({',
    '    "tools": [{"name": "phone_media", "description": "媒体",',
    '               "parameters": {"type": "object", "properties": {}}}],',
    '    "platforms": ["cli"],',
    '    "sdk": ' + JSON.stringify(sdk) + ',',
    '}, ensure_ascii=False))',
  ].join('\n'))
  setEnv(t, { HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json', PYTHONPATH: root })
  const catalog = await new RemotePhone().catalog()
  assert.deepEqual(catalog, {
    tools: [{ name: 'phone_media', description: '媒体', parameters: { type: 'object', properties: {} } }],
    platforms: ['cli'],
    sdk,
  })

  const badPayloads = [
    { version: 2, groups: {} },
    { version: 1, groups: [] },
    { version: 1, groups: { phone_media: { namespace: '', actions: {} } } },
    { version: 1, groups: { phone_media: { namespace: 'media', actions: 'list' } } },
    { version: 1, groups: { phone_media: { namespace: 'media', actions: {}, extra: true } } },
    { version: 1, groups: {}, extra: true },
  ]
  for (const bad of badPayloads) {
    const badRoot = pythonFixture(t, [
      'import json',
      'print(json.dumps({"tools": [], "platforms": ["cli"], "sdk": ' + JSON.stringify(bad) + '}))',
    ].join('\n'))
    setEnv(t, { HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json', PYTHONPATH: badRoot })
    await assert.rejects(new RemotePhone().catalog(), /清单|无效/)
  }
})


test('attach 时 catalog sdk 随工具清单一并转发，不放入模型工具 schema', async (t) => {
  const sdk = {
    version: 1,
    groups: {
      phone_media: {
        namespace: 'media',
        actions: { list: { name: 'list', native: 'media' } },
      },
    },
  }
  const root = pythonFixture(t, [
    'import json',
    'print(json.dumps({',
    '    "tools": [{"name": "phone_media", "description": "媒体",',
    '               "parameters": {"type": "object", "properties": {}}}],',
    '    "platforms": ["cli"],',
    '    "sdk": ' + JSON.stringify(sdk) + ',',
    '}, ensure_ascii=False))',
  ].join('\n'))
  setEnv(t, { HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json', PYTHONPATH: root })
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  gateway.reply = ({ method }) => method === 'plugin.hermes-phone.catalog' ? { count: 1 } : undefined
  await harness.call('connect', { mode: 'direct', url: gateway.url })
  const notice = await harness.waitForEvent('desktop.notice', data => (data as { type: string }).type === 'phone.catalog.registered')
  assert.equal((notice.data as { count: number }).count, 1)
  const request = gateway.requests.find(item => item.method === 'plugin.hermes-phone.catalog')
  assert.deepEqual(request?.params, {
    tools: [{ name: 'phone_media', description: '媒体', parameters: { type: 'object', properties: {} } }],
    sdk,
  })
})

test('远端没有手机插件时明确报告接口不可用，普通会话仍可创建', async t => {
  const root = pythonFixture(t, [
    'import json',
    'print(json.dumps({"tools": [{"name": "phone_apps", "description": "查询应用", "parameters": {"type": "object"}}], "platforms": ["cli"]}))',
  ].join('\n'))
  setEnv(t, { HERMES_PHONE_BRIDGE_CONFIG: '/tmp/phone-bridge.json', PYTHONPATH: root })
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  const { epoch } = await harness.call('connect', { mode: 'direct', url: gateway.url }) as { epoch: string }
  const result = await harness.call('desktop.request', { method: 'session.create', params: {} }) as { session_id: string }
  assert.equal(result.session_id, 'sess-test')
  const notice = await harness.waitForEvent('desktop.notice')
  assert.deepEqual(notice.data, { epoch, type: 'phone.catalog.unavailable', reason: 'plugin_unavailable' })
})
