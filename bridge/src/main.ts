import readline from 'node:readline'
import { Console } from 'node:console'

import { HermesBridge } from './bridge.ts'
import type { BridgeOutboundMessage } from './protocol.ts'
import { installHermesWebSocket } from './websocket.ts'

import runtime from '../runtime.json' with { type: 'json' }

// Desktop 的调试输出也必须避开承载 JSON Lines 的 stdout。
globalThis.console = new Console(process.stderr)

// Must run before GatewayClient opens a socket: Hermes v1.0.4 closes Node's
// built-in WebSocket when it offers permessage-deflate.
installHermesWebSocket()

function log(line: string): void {
  process.stderr.write(`[hermes-go-bridge] ${line}\n`)
}

function write(message: BridgeOutboundMessage): void {
  process.stdout.write(`${JSON.stringify(message)}\n`)
}

const bridge = new HermesBridge({ write, log })

// First line on stdout is always bridge.ready; stdout is reserved for the JSON Lines protocol.
write({
  type: 'event',
  event: 'bridge.ready',
  data: {
    protocolVersion: runtime.protocolVersion,
    pid: process.pid,
    node: process.version,
    version: runtime.hostVersion,
    capabilities: runtime.capabilities,
  },
})

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
rl.on('line', (line) => {
  void bridge.handleLine(line)
})
rl.on('close', () => {
  void bridge.shutdown().finally(() => process.exit(0))
})
process.on('SIGINT', () => {
  void bridge.shutdown().finally(() => process.exit(0))
})
process.on('SIGTERM', () => {
  void bridge.shutdown().finally(() => process.exit(0))
})
process.on('uncaughtException', (error) => {
  log(`uncaughtException: ${error.stack ?? error.message}`)
  process.exit(1)
})
process.on('unhandledRejection', (reason) => {
  log(`unhandledRejection: ${reason instanceof Error ? (reason.stack ?? reason.message) : String(reason)}`)
})
