#!/usr/bin/env node
// Manual smoke test against a real local Hermes install (starts Gateway if needed):
//   npm run build
//   node scripts/smoke-local.mjs --hermes-bin "/path/to/hermes"
// or set HERMES_BIN. Uses `hermes gateway attach --start --json` just like the
// Android PRoot runtime will. Read-only checks: runtime.describe + session.list.
import { spawn } from 'node:child_process'
import readline from 'node:readline'
import path from 'node:path'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const bridgeEntry = path.resolve(here, '..', 'dist', 'bridge.cjs')

let hermesBin = process.env.HERMES_BIN || 'hermes'
const argv = process.argv.slice(2)
for (let i = 0; i < argv.length; i++) {
  if (argv[i] === '--hermes-bin' && argv[i + 1]) {
    hermesBin = argv[i + 1]
    i++
  }
}

if (!fs.existsSync(bridgeEntry)) {
  console.error(`Missing ${bridgeEntry}; run "npm run build" first.`)
  process.exit(2)
}

const child = spawn(process.execPath, [bridgeEntry], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true })
let stderr = ''
child.stderr.setEncoding('utf8')
child.stderr.on('data', (chunk) => { stderr += chunk })

const parsed = []
const rawLines = []
const waiters = []
readline.createInterface({ input: child.stdout }).on('line', (line) => {
  rawLines.push(line)
  let message
  try {
    message = JSON.parse(line)
  } catch {
    console.error(`Non-JSON stdout line: ${line}`)
    process.exitCode = 1
    return
  }
  parsed.push(message)
  for (const waiter of [...waiters]) {
    if (!waiter.predicate(message)) continue
    clearTimeout(waiter.timer)
    waiters.splice(waiters.indexOf(waiter), 1)
    waiter.resolve(message)
  }
})

function waitFor(predicate, label, timeoutMs = 45000) {
  const existing = parsed.find(predicate)
  if (existing) return Promise.resolve(existing)
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      reject(new Error(`Timed out waiting for ${label}\nbridge stderr:\n${stderr}`))
    }, timeoutMs)
    waiters.push({ predicate, resolve, timer })
  })
}
function send(message) {
  child.stdin.write(`${JSON.stringify(message)}\n`)
}

try {
  const ready = await waitFor((m) => m.type === 'event' && m.event === 'bridge.ready', 'bridge.ready', 5000)
  console.log(`bridge.ready protocol=${ready.data.protocolVersion} node=${ready.data.node}`)

  send({
    type: 'call', id: 'connect', method: 'connect',
    params: { mode: 'local', hermesBin, timeoutMs: 40000, startupTimeoutMs: 40000 },
  })
  const connect = await waitFor((m) => m.id === 'connect', 'connect result')
  if (connect.type === 'error') throw new Error(`connect failed: ${JSON.stringify(connect.error)}`)
  console.log(`connected canonical=${connect.result.canonical} profile=${connect.result.profileId ?? ''} instance=${connect.result.instanceId ?? ''}`)

  send({ type: 'call', id: 'describe', method: 'gateway.request', params: { method: 'runtime.describe', params: {} } })
  const describe = await waitFor((m) => m.id === 'describe', 'runtime.describe')
  if (describe.type === 'error') throw new Error(`runtime.describe failed: ${JSON.stringify(describe.error)}`)
  console.log(`runtime.describe sources=${(describe.result.session_create?.sources ?? []).join(',')} capabilities=${(describe.result.capabilities ?? []).length}`)

  send({ type: 'call', id: 'list', method: 'gateway.request', params: { method: 'session.list', params: {} } })
  const list = await waitFor((m) => m.id === 'list', 'session.list')
  if (list.type === 'error') throw new Error(`session.list failed: ${JSON.stringify(list.error)}`)
  console.log(`session.list sessions=${Array.isArray(list.result?.sessions) ? list.result.sessions.length : 'n/a'}`)

  send({ type: 'call', id: 'disconnect', method: 'disconnect' })
  const disconnect = await waitFor((m) => m.id === 'disconnect', 'disconnect')
  if (disconnect.type === 'error') throw new Error(`disconnect failed: ${JSON.stringify(disconnect.error)}`)
  console.log('disconnected')

  child.stdin.end()
  const code = await new Promise((resolve) => child.once('exit', resolve))
  if (code !== 0) throw new Error(`bridge exited with code ${code}`)
  if (process.env.SHOW_STDERR) console.log(`--- bridge stderr ---\n${stderr}`)
  console.log('SMOKE OK')
} catch (error) {
  console.error(`SMOKE FAILED: ${error instanceof Error ? error.message : String(error)}`)
  console.error(stderr)
  try { child.kill() } catch {}
  process.exitCode = 1
}

