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
    options?: { perMessageDeflate?: boolean; handshakeTimeout?: number },
  ): InstanceType<typeof WsWebSocket>
}) {
  static readonly __hermesGoWebSocket = true

  private readonly domListeners = new Map<string, Map<Listener, (...args: unknown[]) => void>>()

  constructor(address: string | URL, protocols?: string | string[]) {
    super(address, protocols, {
      perMessageDeflate: false,
      handshakeTimeout: 15_000,
    })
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
