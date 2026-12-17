import assert from 'node:assert/strict'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { test } from 'node:test'

import {
  buildAttachArgs,
  connectionFromAttachPayload,
  DirectAttachProvider,
  LocalCliAttachProvider,
  parseLastJsonLine,
} from '../src/attach.ts'

interface FakeHermes {
  bin: string
  cwd: string
  env: NodeJS.ProcessEnv
  calls: () => Array<{ args: string[]; at: number }>
  cleanup: () => void
}

/**
 * `node gateway attach ...` runs a temp script named `gateway` from the
 * provider's cwd. Using process.execPath keeps the test portable (no shell).
 */
function makeFakeHermes(script: string): FakeHermes {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'hermes-attach-test-'))
  writeFileSync(path.join(dir, 'gateway'), script)
  const logPath = path.join(dir, 'calls.jsonl')
  writeFileSync(logPath, '')
  return {
    bin: process.execPath,
    cwd: dir,
    env: { ATTACH_LOG: logPath },
    calls: () =>
      readFileSync(logPath, 'utf8')
        .split(/\r?\n/)
        .filter((line) => line.trim().length > 0)
        .map((line) => JSON.parse(line) as { args: string[]; at: number }),
    cleanup: () => rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 50 }),
  }
}

const LOG_AND_HANG = `
const fs = require('node:fs')
const args = process.argv.slice(2)
fs.appendFileSync(process.env.ATTACH_LOG, JSON.stringify({ args, at: Date.now() }) + '\\n')
setInterval(() => {}, 1000)
`

const LOG_AND_DISCOVER_OR_HANG = `
const fs = require('node:fs')
const args = process.argv.slice(2)
fs.appendFileSync(process.env.ATTACH_LOG, JSON.stringify({ args, at: Date.now() }) + '\\n')
if (args.includes('--start') || args.includes('--recover')) {
  setInterval(() => {}, 1000)
} else {
  process.stdout.write(JSON.stringify({ state: 'absent', reason_code: 'not_running', message: 'Gateway is not running' }) + '\\n')
  process.exit(1)
}
`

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


test('local attach keeps a hanging discovery/start inside the caller budget', async () => {
  const fake = makeFakeHermes(LOG_AND_HANG)
  const provider = new LocalCliAttachProvider({
    hermesBin: fake.bin,
    cwd: fake.cwd,
    env: fake.env,
  })

  try {
    const startedAt = Date.now()
    await assert.rejects(
      provider.attach({ start: true, recover: false, timeoutMs: 700 }),
      (error: unknown) =>
        error instanceof Error &&
        (error as { code?: string }).code === 'ATTACH_TIMEOUT',
    )
    const elapsed = Date.now() - startedAt
    // The old implementation added a 5s process grace and a 3s floor, so a
    // 700ms budget could run for many seconds.
    assert.ok(elapsed < 2000, `attach overran its budget: ${elapsed}ms`)

    const calls = fake.calls()
    assert.ok(calls.length >= 2, 'discovery then start should both be attempted')
    assert.equal(calls[0].args.includes('--start'), false)
    assert.equal(calls[1].args.includes('--start'), true)
  } finally {
    fake.cleanup()
  }
})

test('local reconnect recover is bounded and uses --recover, never --start', async () => {
  const fake = makeFakeHermes(LOG_AND_DISCOVER_OR_HANG)
  const provider = new LocalCliAttachProvider({
    hermesBin: fake.bin,
    cwd: fake.cwd,
    env: fake.env,
  })

  try {
    const startedAt = Date.now()
    await assert.rejects(
      provider.attach({ start: false, recover: true, timeoutMs: 900 }),
      (error: unknown) =>
        error instanceof Error &&
        (error as { code?: string }).code === 'ATTACH_TIMEOUT',
    )
    const elapsed = Date.now() - startedAt
    assert.ok(elapsed < 2200, `recover overran its budget: ${elapsed}ms`)

    const calls = fake.calls()
    const recover = calls.find((call) => call.args.includes('--recover'))
    assert.ok(recover, 'reconnect should invoke gateway attach --recover')
    assert.equal(calls.some((call) => call.args.includes('--start')), false)
  } finally {
    fake.cleanup()
  }
})

test('local attach still returns a canonical grant from discovery or --start', async () => {
  const grant = {
    state: 'ready',
    url: 'ws://127.0.0.1:18642/api/ws',
    protocols: ['hermes-gateway-v1'],
    endpoint: { profile_id: 'default', instance_id: 'inst-local' },
  }
  const fake = makeFakeHermes(`
const fs = require('node:fs')
const args = process.argv.slice(2)
fs.appendFileSync(process.env.ATTACH_LOG, JSON.stringify({ args, at: Date.now() }) + '\\n')
process.stdout.write(${JSON.stringify(JSON.stringify(grant))} + '\\n')
`)
  const provider = new LocalCliAttachProvider({
    hermesBin: fake.bin,
    cwd: fake.cwd,
    env: fake.env,
  })

  try {
    const connection = await provider.attach({ start: true, recover: false, timeoutMs: 5000 })
    assert.equal(connection.url, grant.url)
    assert.deepEqual(connection.protocols, grant.protocols)
    assert.equal(connection.profile_id, 'default')
    assert.equal(connection.instance_id, 'inst-local')
    const calls = fake.calls()
    assert.equal(calls.length, 1, 'ready discovery should avoid --start')
    assert.equal(calls[0].args.includes('--start'), false)
  } finally {
    fake.cleanup()
  }
})

test('local attach polls discovery when --start exits while the owner is still starting', async () => {
  const grant = {
    state: 'ready',
    url: 'ws://127.0.0.1:18642/api/ws',
    protocols: ['hermes-gateway-v1', 'hermes-gateway-ticket.abc'],
    endpoint: { profile_id: 'default', instance_id: 'inst-poll' },
  }
  const fake = makeFakeHermes(`
const fs = require('node:fs')
const args = process.argv.slice(2)
const log = process.env.ATTACH_LOG
const prior = fs.existsSync(log)
  ? fs.readFileSync(log, 'utf8').split(/\\r?\\n/).filter((line) => line.trim().length > 0)
  : []
const callIndex = prior.length
fs.appendFileSync(log, JSON.stringify({ args, at: Date.now() }) + '\\n')
if (args.includes('--start') || args.includes('--recover')) {
  process.stdout.write(JSON.stringify({ state: 'starting', message: 'Gateway is still starting' }) + '\\n')
  process.exit(1)
}
if (callIndex === 0) {
  process.stdout.write(JSON.stringify({ state: 'absent', reason_code: 'not_running', message: 'Gateway is not running' }) + '\\n')
  process.exit(1)
}
process.stdout.write(${JSON.stringify(JSON.stringify(grant))} + '\\n')
`)
  const provider = new LocalCliAttachProvider({
    hermesBin: fake.bin,
    cwd: fake.cwd,
    env: fake.env,
  })

  try {
    const startedAt = Date.now()
    const connection = await provider.attach({ start: true, recover: false, timeoutMs: 5000 })
    const elapsed = Date.now() - startedAt
    assert.equal(connection.instance_id, 'inst-poll')
    assert.ok(elapsed < 3000, `readiness polling took too long: ${elapsed}ms`)

    const calls = fake.calls()
    assert.equal(calls.length, 3)
    assert.equal(calls[0].args.includes('--start'), false)
    assert.equal(calls[1].args.includes('--start'), true)
    assert.equal(calls[2].args.includes('--start'), false)
  } finally {
    fake.cleanup()
  }
})

test('local discovery-only attach respects a short caller budget', async () => {
  const fake = makeFakeHermes(LOG_AND_HANG)
  const provider = new LocalCliAttachProvider({
    hermesBin: fake.bin,
    cwd: fake.cwd,
    env: fake.env,
  })

  try {
    const startedAt = Date.now()
    await assert.rejects(
      provider.attach({ start: false, recover: false, timeoutMs: 150 }),
      (error: unknown) =>
        error instanceof Error &&
        (error as { code?: string }).code === 'ATTACH_TIMEOUT',
    )
    const elapsed = Date.now() - startedAt
    assert.ok(elapsed < 1200, `attach overran its short budget: ${elapsed}ms`)

    const calls = fake.calls()
    assert.equal(calls.length, 1)
    assert.equal(calls[0].args.includes('--start'), false)
    assert.equal(calls[0].args.includes('--recover'), false)
  } finally {
    fake.cleanup()
  }
})

test('direct attach keeps an explicit empty protocol list for remote token gateways', async () => {
  const provider = new DirectAttachProvider({ url: 'ws://example.test/api/ws', protocols: [] })
  const connection = await provider.attach()
  assert.deepEqual(connection.protocols, [])
  const defaulted = await new DirectAttachProvider({ url: 'ws://example.test/api/ws' }).attach()
  assert.deepEqual(defaulted.protocols, ['hermes-gateway-v1'])
})

