import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import readline from 'node:readline'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

import { FakeHermesGateway } from './fake-gateway.ts'

const here = path.dirname(fileURLToPath(import.meta.url))
const bridgeEntry = path.resolve(here, '..', 'dist', 'bridge.cjs')

test('built dist/bridge.cjs: JSON Lines stdio process end-to-end', async () => {
  const gateway = new FakeHermesGateway()
  await gateway.start()

  const home = mkdtempSync(path.join(tmpdir(), 'desktop-stdio-'))
  const child = spawn(process.execPath, [bridgeEntry], {
    env: { ...process.env, HOME: home },
    stdio: ['pipe', 'pipe', 'pipe'],
    windowsHide: true,
  })

  const rawLines: string[] = []
  const parsedLines: Array<Record<string, unknown>> = []
  const parseFailures: string[] = []
  const waiters: Array<{
    predicate: (message: Record<string, unknown>) => boolean
    resolve: (message: Record<string, unknown>) => void
    timer: NodeJS.Timeout
  }> = []
  let stderr = ''
  child.stderr.setEncoding('utf8')
  child.stderr.on('data', (chunk: string) => {
    stderr += chunk
  })

  const rl = readline.createInterface({ input: child.stdout })
  rl.on('line', (line) => {
    rawLines.push(line)
    let message: Record<string, unknown>
    try {
      message = JSON.parse(line) as Record<string, unknown>
    } catch (error) {
      parseFailures.push(`${line} (${error instanceof Error ? error.message : String(error)})`)
      return
    }
    parsedLines.push(message)
    for (const waiter of [...waiters]) {
      if (!waiter.predicate(message)) continue
      clearTimeout(waiter.timer)
      waiters.splice(waiters.indexOf(waiter), 1)
      waiter.resolve(message)
    }
  })

  const waitFor = (
    predicate: (message: Record<string, unknown>) => boolean,
    label: string,
    timeoutMs = 8000,
  ): Promise<Record<string, unknown>> => {
    const existing = parsedLines.find(predicate)
    if (existing) return Promise.resolve(existing)
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const index = waiters.findIndex((waiter) => waiter.timer === timer)
        if (index >= 0) waiters.splice(index, 1)
        reject(new Error(`Timed out waiting for ${label}; stderr=${stderr}`))
      }, timeoutMs)
      waiters.push({ predicate, resolve, timer })
    })
  }

  const send = (message: Record<string, unknown>): void => {
    child.stdin.write(`${JSON.stringify(message)}\n`)
  }

  try {
    const ready = await waitFor(
      (message) => message.type === 'event' && message.event === 'bridge.ready',
      'bridge.ready',
    )
    assert.equal((ready.data as { protocolVersion: number }).protocolVersion, 2)
    assert.equal((ready.data as { node: string }).node, process.version)

    send({
      type: 'call',
      id: '1',
      method: 'connect',
      params: {
        mode: 'direct',
        url: gateway.url,
        protocols: ['hermes-gateway-v1'],
        profileId: 'process-profile',
        instanceId: 'process-instance',
        timeoutMs: 5000,
      },
    })
    const connected = await waitFor(
      (message) => message.type === 'result' && message.id === '1',
      'connect result',
    )
    assert.equal((connected.result as { connected: boolean }).connected, true)

    send({
      type: 'call',
      id: '2',
      method: 'desktop.request',
      params: { method: 'test.echo', params: { from: 'process' } },
    })
    const echo = await waitFor(
      (message) => message.type === 'result' && message.id === '2',
      'desktop.request result',
    )
    assert.deepEqual(echo.result, { from: 'process' })

    // 在最终单文件产物里跑 Desktop 变更翻译和流式重放，避免仅在源码模式下生效。
    gateway.reply = ({ method, params }) => method === 'session.mutate'
      ? { session_id: params.session_id, revision: 1, execution_generation: 2 } : undefined
    send({ type: 'call', id: 'create', method: 'desktop.request', params: { method: 'session.create', params: {} } })
    const created = await waitFor(m => m.id === 'create', 'Desktop 创建')
    assert.equal(created.type, 'result')
    const session_id = 'sess-test'
    send({ type: 'call', id: 'rename', method: 'desktop.request',
      params: { method: 'session.title', params: { session_id, title: '移动端' } } })
    const renamed = await waitFor(m => m.id === 'rename', 'Desktop 重命名')
    assert.equal(renamed.type, 'result')
    assert.equal(gateway.requests.at(-1)?.params.operation, 'rename')
    assert.equal(gateway.requests.at(-1)?.params.expected_revision, 0)
    const stamp = { session_id, execution_generation: 2, authority_epoch: 1 }
    gateway.emitEvent({ ...stamp, type: 'session.info', payload: { running: true } })
    gateway.emitEvent({ ...stamp, type: 'tool.progress', payload: { tool_id: 't', percent: 40, message: '读取' } })
    await waitFor(m => m.event === 'desktop.changed' && (m.data as any).patch.toolProgress?.t?.percent === 40, '工具进度')
    gateway.emitEvent({ ...stamp, type: 'message.start', payload: { turn_id: 'a' } })
    for (const entry of ['早', '早', '早安']) {
      gateway.emitEvent({ ...stamp, type: 'message.delta', payload: { text: entry, turn_id: 'a', segment: 0, offset: 0 } })
    }
    gateway.emitEvent({ ...stamp, type: 'message.complete', payload: { text: '早安' } })
    await waitFor(m => m.event === 'desktop.changed' && (m.data as any).patch.busy === false &&
      (m.data as any).messageTail?.length === 1, 'Desktop 终态')
    send({ type: 'call', id: 'state', method: 'desktop.state', params: { session_id } })
    const snapshot = (await waitFor(m => m.id === 'state', 'Desktop 状态')).result as any
    assert.equal(snapshot.state.busy, false)
    assert.deepEqual(snapshot.state.toolProgress, {})
    assert.deepEqual(snapshot.state.messages.map((m: any) => m.parts.map((p: any) => p.text)), [['早安']])
    assert.equal(parsedLines.some(m => m.event === 'gateway.event'), false)

    send({ type: 'call', id: '3', method: 'disconnect' })
    const disconnected = await waitFor(
      (message) => message.type === 'result' && message.id === '3',
      'disconnect result',
    )
    assert.deepEqual(disconnected.result, { state: 'disconnected' })

    child.stdin.end()
    const exitCode = await new Promise<number | null>((resolve) => child.once('exit', (code) => resolve(code)))
    assert.equal(exitCode, 0)

    assert.deepEqual(parseFailures, [])
    assert.ok(rawLines.length >= 4)
    assert.ok(parsedLines.every((message) => typeof message.type === 'string'))
    assert.ok(gateway.requests.some((request) => request.method === 'runtime.describe'))
    assert.ok(gateway.requests.some((request) => request.method === 'test.echo'))
    assert.equal(
      /hermes-go-bridge/.test(stderr),
      true,
      'bridge diagnostics should go to stderr',
    )
  } finally {
    rl.close()
    if (child.exitCode === null) child.kill()
    await gateway.stop()
    rmSync(home, { recursive: true, force: true })
  }
})


