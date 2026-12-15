import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  buildAttachArgs,
  connectionFromAttachPayload,
  DirectAttachProvider,
  parseLastJsonLine,
} from '../src/attach.ts'

test('parseLastJsonLine picks the final JSON object among CLI diagnostics', () => {
  const stdout = [
    'starting attach...',
    '{"state":"starting"}',
    '{"state":"ready","url":"ws://127.0.0.1:18642/api/ws","protocols":["hermes-gateway-v1","hermes-gateway-ticket.abc"],"endpoint":{"profile_id":"default","instance_id":"inst-1"}}',
    '',
  ].join('\n')

  const payload = parseLastJsonLine(stdout) as Record<string, unknown>
  assert.equal(payload.state, 'ready')

  const connection = connectionFromAttachPayload(payload)
  assert.equal(connection.url, 'ws://127.0.0.1:18642/api/ws')
  assert.deepEqual(connection.protocols, ['hermes-gateway-v1', 'hermes-gateway-ticket.abc'])
  assert.equal(connection.profile_id, 'default')
  assert.equal(connection.instance_id, 'inst-1')
})

test('connectionFromAttachPayload rejects non-attachable states', () => {
  assert.throws(
    () =>
      connectionFromAttachPayload({
        state: 'absent',
        reason_code: 'not_running',
        message: 'Gateway is not running',
      }),
    (error: unknown) =>
      error instanceof Error &&
      (error as { code?: string }).code === 'ATTACH_FAILED' &&
      /Gateway is not running/.test(error.message),
  )

  assert.throws(
    () => connectionFromAttachPayload({ state: 'ready', endpoint: {} }),
    (error: unknown) =>
      error instanceof Error &&
      (error as { code?: string }).code === 'ATTACH_FAILED' &&
      /missing url\/protocols/.test(error.message),
  )
})

test('buildAttachArgs uses --start for first attach and --recover for recovery', () => {
  assert.deepEqual(
    buildAttachArgs({ start: true, recover: false, timeoutMs: 20_000 }),
    ['gateway', 'attach', '--start', '--json', '--timeout', '20'],
  )
  assert.deepEqual(
    buildAttachArgs({ start: false, recover: true, timeoutMs: 20_000, profile: 'work' }),
    ['--profile', 'work', 'gateway', 'attach', '--recover', '--json', '--timeout', '20'],
  )
  assert.deepEqual(
    buildAttachArgs({ start: false, recover: false, timeoutMs: 5_200 }),
    ['gateway', 'attach', '--json', '--timeout', '6'],
  )
})


test('direct attach keeps an explicit empty protocol list for remote token gateways', async () => {
  const provider = new DirectAttachProvider({ url: 'ws://example.test/api/ws', protocols: [] })
  const connection = await provider.attach()
  assert.deepEqual(connection.protocols, [])
  const defaulted = await new DirectAttachProvider({ url: 'ws://example.test/api/ws' }).attach()
  assert.deepEqual(defaulted.protocols, ['hermes-gateway-v1'])
})

