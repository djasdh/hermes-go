/**
 * Hermes Gateway v1.0.4 rejects Node's built-in WebSocket after the handshake
 * (abnormal close 1006) when the client offers `permessage-deflate`. The
 * `ws` client with compression disabled connects cleanly and receives
 * `gateway.ready` / JSON-RPC frames.
 *
 * The official GatewayClient uses the DOM WebSocket surface (`addEventListener`,
 * `send`, `close`, `readyState`), so this module installs a compatible global
 * constructor backed by `ws` before any client is created.
 */
import WsWebSocket from 'ws'

// 官方客户端原样转交每次 attach 的协议数组。只给该次远程拨号带上
// Webapp 的同源请求头；本机 Gateway 也使用票据，但要求原生拨号不带 Origin。
const remoteOrigins = new WeakMap<string[], string>()

export function remoteWebSocketProtocols(protocols: string[], origin: string): string[] {
  remoteOrigins.set(protocols, origin)
  return protocols
}

function socketErrorLabel(error: NodeJS.ErrnoException): string {
  // 只允许状态码和已知错误类型进入日志，避免输出 URL、票据或响应正文。
  const status = /^Unexpected server response: (\d{3})$/.exec(error.message)
  if (status) return `HTTP ${status[1]}`
  if (error.code && /^[A-Z][A-Z0-9_]{1,55}$/.test(error.code)) return error.code
  if (error.message.includes('subprotocol')) return '子协议协商失败'
  if (error.message.includes('timed out')) return '握手超时'
  return '传输错误'
}

interface DomLikeEvent {
  type: string
  target: unknown
  data?: unknown
  code?: number
  reason?: string
  wasClean?: boolean
}

type Listener = (event: DomLikeEvent) => void

class HermesGoWebSocket extends (WsWebSocket as unknown as {
  new (
    address: string | URL,
    protocols?: string | string[],
    options?: { perMessageDeflate?: boolean; handshakeTimeout?: number; origin?: string },
  ): InstanceType<typeof WsWebSocket>
}) {
  static readonly __hermesGoWebSocket = true

  private readonly domListeners = new Map<string, Map<Listener, (...args: unknown[]) => void>>()

  constructor(address: string | URL, protocols?: string | string[]) {
    const origin = Array.isArray(protocols) ? remoteOrigins.get(protocols) : undefined
    super(address, protocols, {
      perMessageDeflate: false,
      handshakeTimeout: 15_000,
      origin,
    })
    if (origin) {
      let opened = false
      this.once('open', () => { opened = true })
      this.once('error', (error) => {
        process.stderr.write(`[hermes-go-bridge] 远程 WebSocket ${opened ? '通信' : '握手'}失败：${socketErrorLabel(error)}\n`)
      })
    }
  }

  addEventListener(type: string, listener: Listener, options?: { once?: boolean }): void {
    const existing = this.domListeners.get(type) ?? new Map()
    const wrapped = (...args: unknown[]) => {
      let event: DomLikeEvent
      if (type === 'message') {
        event = { type, target: this, data: args[0] }
      } else if (type === 'close') {
        event = {
          type,
          target: this,
          code: typeof args[0] === 'number' ? args[0] : undefined,
          reason: typeof args[1] === 'string' ? args[1] : '',
          wasClean: args[2] === true,
        }
      } else {
        event = { type, target: this }
      }
      listener(event)
    }
    existing.set(listener, wrapped)
    this.domListeners.set(type, existing)
    if (options?.once) this.once(type, wrapped)
    else this.on(type, wrapped)
  }

  removeEventListener(type: string, listener: Listener): void {
    const wrapped = this.domListeners.get(type)?.get(listener)
    if (!wrapped) return
    this.off(type, wrapped)
    this.domListeners.get(type)?.delete(listener)
  }
}

/** Install the `ws`-backed constructor unless this process already uses it. */
export function installHermesWebSocket(): void {
  const current = (globalThis as { WebSocket?: { __hermesGoWebSocket?: boolean } }).WebSocket
  if (current?.__hermesGoWebSocket === true) return
  ;(globalThis as { WebSocket?: unknown }).WebSocket = HermesGoWebSocket
}
