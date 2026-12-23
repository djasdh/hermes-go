import assert from 'node:assert/strict'
import { test } from 'node:test'

import type { GatewayAttachProvider } from '../src/attach.ts'
import { BridgeHarness } from './harness.ts'
import { FakeHermesGateway } from './fake-gateway.ts'

test('ping, status and pre-connect validation errors', async () => {
  const harness = new BridgeHarness()

  const ping = (await harness.call('ping')) as Record<string, unknown>
  assert.equal(ping.pong, true)
  assert.equal(ping.state, 'idle')
  assert.equal(ping.runtime, 'hermes-headless')

  const runtime = (await harness.call('runtime.describe')) as Record<string, unknown>
  assert.equal(runtime.runtime, 'hermes-headless')
  assert.equal(runtime.protocolVersion, 2)
  assert.equal(ping.protocolVersion, runtime.protocolVersion)
  assert.equal(ping.version, runtime.hostVersion)
  assert.ok((runtime.capabilities as string[]).includes('desktop-state'))
  assert.equal((runtime.process as Record<string, unknown>).node, process.version)
  assert.ok((runtime.capabilities as string[]).includes('gateway-client'))
  assert.ok((runtime.capabilities as string[]).includes('gateway-remote-cookie-ticket'))

  const status = (await harness.call('status')) as Record<string, unknown>
  assert.equal(status.state, 'idle')
  assert.equal(status.connected, false)
  assert.equal(status.canonical, false)

  const notConnected = await harness.callError('desktop.request', { method: 'test.echo' })
  assert.equal(notConnected.code, 'NOT_CONNECTED')

  const unknownServerRequest = await harness.callError('desktop.respond', {
    requestId: 'missing',
    result: {},
  })
  assert.equal(unknownServerRequest.code, 'UNKNOWN_SERVER_REQUEST')

  const unknownMethod = await harness.callError('nope')
  assert.equal(unknownMethod.code, 'UNKNOWN_METHOD')

  const badMode = await harness.callError('connect', { mode: 'cloud' })
  assert.equal(badMode.code, 'INVALID_PARAMS')

  const missingUrl = await harness.callError('connect', { mode: 'direct' })
  assert.equal(missingUrl.code, 'INVALID_PARAMS')

  const badSource = await harness.callError('connect', { mode: 'local', source: 'evil' })
  assert.equal(badSource.code, 'INVALID_PARAMS')

  const mark = harness.mark()
  await harness.line('{not json')
  const invalidJson = await harness.waitFor(
    (message) => message.type === 'error' && message.error.code === 'INVALID_JSON',
    { from: mark, label: 'INVALID_JSON error' },
  )
  assert.equal(invalidJson.type, 'error')

  const mark2 = harness.mark()
  await harness.line(JSON.stringify({ type: 'event', event: 'x' }))
  const invalidRequest = await harness.waitFor(
    (message) => message.type === 'error' && message.error.code === 'INVALID_REQUEST',
    { from: mark2, label: 'INVALID_REQUEST error' },
  )
  assert.equal(invalidRequest.type, 'error')

  await harness.bridge.shutdown()
})

test('connect direct: canonical RPC, events, server requests and disconnect', async () => {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness({ version: '0.1.0' })

  try {
    const connected = (await harness.call('connect', {
      mode: 'direct',
      url: gateway.url,
      protocols: ['hermes-gateway-v1'],
      profileId: 'profile-1',
      instanceId: 'instance-1',
      timeoutMs: 5000,
    })) as Record<string, unknown>

    assert.equal(connected.connected, true)
    assert.equal(connected.state, 'connected')
    assert.equal(connected.canonical, true)
    assert.equal(connected.profileId, 'profile-1')
    assert.equal(connected.instanceId, 'instance-1')

    const status = (await harness.call('status')) as Record<string, unknown>
    assert.equal(status.state, 'connected')
    assert.equal(status.connected, true)
    assert.equal(status.canonical, true)
    assert.equal(status.profileId, 'profile-1')
    assert.equal(status.instanceId, 'instance-1')

    const alreadyConnected = await harness.callError('connect', { mode: 'direct', url: gateway.url })
    assert.equal(alreadyConnected.code, 'ALREADY_CONNECTED')

    assert.ok(gateway.requests.some((request) => request.method === 'runtime.describe'))

    const echo = await harness.call('desktop.request', {
      method: 'test.echo',
      params: { value: 42 },
    })
    assert.deepEqual(echo, { value: 42 })

    const created = (await harness.call('desktop.request', {
      method: 'session.create',
      params: { cwd: '/workspace' },
    })) as Record<string, unknown>
    assert.equal(created.session_id, 'sess-test')

    const createRequest = gateway.requests.find((request) => request.method === 'session.create')
    assert.ok(createRequest)
    assert.equal(createRequest.params.source, 'gui')
    assert.equal(createRequest.params.cwd, '/workspace')
    assert.equal(typeof createRequest.params.request_id, 'string')
    assert.equal((createRequest.params.client as Record<string, unknown>).name, 'hermes-go')
    assert.equal((createRequest.params.client as Record<string, unknown>).version, '0.1.0')

    // Gateway event fanout -> bridge gateway.event
    const markEvent = harness.mark()
    gateway.emitEvent({ type: 'message.delta', session_id: 'sess-test', payload: { text: 'hello' } })
    const event = await harness.waitForEvent(
      'trace.gateway',
      (data) =>
        (data as { type?: string }).type === 'message.delta' &&
        (data as { payload?: { text?: string } }).payload?.text === 'hello',
      { from: markEvent, label: 'message.delta gateway.event' },
    )
    assert.equal((event.data as { session_id?: string }).session_id, 'sess-test')

    // Server->client approval request -> bridge gateway.server_request, then respond
    const markApproval = harness.mark()
    const approval = gateway.sendServerRequest('approval.request', {
      session_id: 'sess-test',
      command: 'rm -rf build',
    })
    const approvalEvent = await harness.waitForEvent(
      'desktop.server_request',
      (data) => (data as { requestId?: string }).requestId === approval.id,
      { from: markApproval, label: 'approval.request server request' },
    )
    assert.equal((approvalEvent.data as { method: string }).method, 'approval.request')
    assert.equal(
      (approvalEvent.data as { params: { command: string } }).params.command,
      'rm -rf build',
    )
    assert.equal((approvalEvent.data as { replayed: boolean }).replayed, false)

    const delivered = await harness.call('desktop.respond', {
      requestId: approval.id,
      result: { approved: true },
    })
    assert.deepEqual(delivered, { delivered: true })
    const approvalResponse = await approval.response
    assert.deepEqual(approvalResponse.result, { approved: true })

    const duplicate = await harness.callError('desktop.respond', {
      requestId: approval.id,
      result: {},
    })
    assert.equal(duplicate.code, 'UNKNOWN_SERVER_REQUEST')

    // Server->client clarify request answered with a JSON-RPC error
    const markClarify = harness.mark()
    const clarify = gateway.sendServerRequest('clarify.request', {
      session_id: 'sess-test',
      question: 'which environment?',
    })
    await harness.waitForEvent(
      'desktop.server_request',
      (data) => (data as { requestId?: string }).requestId === clarify.id,
      { from: markClarify, label: 'clarify.request server request' },
    )
    await harness.call('desktop.respond', {
      requestId: clarify.id,
      error: { code: -32011, message: 'user cancelled' },
    })
    const clarifyResponse = await clarify.response
    assert.equal(clarifyResponse.error?.code, -32011)
    assert.equal(clarifyResponse.error?.message, 'user cancelled')

    // Gateway JSON-RPC error is surfaced with stable code and rpc details.
    const rpcError = await harness.callError('desktop.request', { method: 'test.fail' })
    assert.equal(rpcError.code, 'GATEWAY_RPC_ERROR')
    assert.equal((rpcError.data as { rpcCode?: number }).rpcCode, -32050)

    const logs = (await harness.call('logs', { limit: 20 })) as { lines: string[] }
    assert.ok(Array.isArray(logs.lines))

    await harness.call('disconnect')
    const afterDisconnect = (await harness.call('status')) as Record<string, unknown>
    assert.equal(afterDisconnect.state, 'disconnected')
    assert.equal(afterDisconnect.connected, false)

    const notConnected = await harness.callError('desktop.request', { method: 'test.echo' })
    assert.equal(notConnected.code, 'NOT_CONNECTED')
  } finally {
    await harness.bridge.shutdown()
    await gateway.stop()
  }
})

test('reconnect: official GatewayClient recovers transport and bridge re-subscribes', async () => {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const attachCalls: Array<{ start: boolean; recover: boolean }> = []
  const provider: GatewayAttachProvider = {
    async attach(context) {
      attachCalls.push({ start: context.start, recover: context.recover })
      return {
        url: gateway.url,
        protocols: ['hermes-gateway-v1'],
        profile_id: 'profile-reconnect',
        instance_id: 'instance-reconnect',
      }
    },
  }
  const harness = new BridgeHarness({ attachProviderFactory: () => provider })

  try {
    await harness.call('connect', { mode: 'direct', url: 'ws://placeholder.invalid', timeoutMs: 5000 })
    assert.equal(attachCalls.length, 1)
    assert.deepEqual(attachCalls[0], { start: true, recover: false })

    const mark = harness.mark()
    gateway.dropConnections()

    await harness.waitForEvent(
      'connection.state',
      (data) => (data as { state?: string }).state === 'reconnecting',
      { from: mark, label: 'reconnecting state' },
    )

    const reconnected = await harness.waitForEvent(
      'connection.state',
      (data) => (data as { state?: string }).state === 'connected',
      { from: mark, timeoutMs: 8000, label: 'connected state after reconnect' },
    )
    assert.equal((reconnected.data as { canonical?: boolean }).canonical, true)

    assert.ok(attachCalls.length >= 2, 'attach provider should be called again after drop')
    assert.deepEqual(attachCalls[1], { start: false, recover: true })

    const echo = await harness.call('desktop.request', {
      method: 'test.echo',
      params: { after: 'reconnect' },
    })
    assert.deepEqual(echo, { after: 'reconnect' })

    const markEvent = harness.mark()
    gateway.emitEvent({
      type: 'message.delta',
      session_id: 'sess-test',
      payload: { text: 'back' },
    })
    await harness.waitForEvent(
      'trace.gateway',
      (data) =>
        (data as { type?: string }).type === 'message.delta' &&
        (data as { payload?: { text?: string } }).payload?.text === 'back',
      { from: markEvent, label: 'event after reconnect' },
    )

    await harness.call('disconnect')
  } finally {
    await harness.bridge.shutdown()
    await gateway.stop()
  }
})

test('connect failure: attach provider error rejects CONNECT_FAILED and leaves error state', async () => {
  const harness = new BridgeHarness({
    attachProviderFactory: () => ({
      async attach() {
        throw new Error('hermes CLI not installed')
      },
    }),
  })

  const error = await harness.callError('connect', { mode: 'direct', url: 'ws://placeholder.invalid' })
  assert.equal(error.code, 'CONNECT_FAILED')
  assert.match(error.message, /hermes CLI not installed/)

  const status = (await harness.call('status')) as Record<string, unknown>
  assert.equal(status.state, 'error')
  assert.equal(status.connected, false)

  // A failed connect can be retried.
  const second = await harness.callError('connect', { mode: 'direct', url: 'ws://placeholder.invalid' })
  assert.equal(second.code, 'CONNECT_FAILED')

  await harness.bridge.shutdown()
})

test('connect timeout: hanging attach rejects CONNECT_TIMEOUT', async () => {
  const harness = new BridgeHarness({
    attachProviderFactory: () => ({
      attach: () => new Promise(() => {}),
    }),
  })

  const startedAt = Date.now()
  const error = await harness.callError('connect', {
    mode: 'direct',
    url: 'ws://placeholder.invalid',
    timeoutMs: 150,
  })
  assert.equal(error.code, 'CONNECT_TIMEOUT')
  assert.ok(Date.now() - startedAt >= 100)

  const status = (await harness.call('status')) as Record<string, unknown>
  assert.equal(status.state, 'error')

  await harness.bridge.shutdown()
})
