import { createServer, type RequestListener, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { WebSocketServer, WebSocket } from 'ws'

export interface FakeGatewayRequest {
  method: string
  params: Record<string, unknown>
}

export interface JsonRpcMessage {
  jsonrpc?: string
  id?: string | number
  method?: string
  params?: Record<string, unknown>
  result?: unknown
  error?: { code: number; message: string; data?: unknown }
}

export interface ServerRequestHandle {
  id: string
  response: Promise<JsonRpcMessage>
}

/**
 * Minimal in-process Hermes gateway speaking the canonical
 * `hermes-gateway-v1` JSON-RPC over WebSocket. It only implements what the
 * official GatewayClient touches for P0: runtime.describe, session.create,
 * echo/test methods, event fanout, server->client requests and close.
 */
export class FakeHermesGateway {
  private readonly http: Server
  private readonly wss: WebSocketServer
  private readonly responseWaiters = new Map<string, (message: JsonRpcMessage) => void>()
  private nextServerRequestId = 1

  readonly requests: FakeGatewayRequest[] = []
  readonly connections: WebSocket[] = []
  /** 由场景注入应答，可在 RPC 返回前发送真实 WebSocket 帧。 */
  reply?: (request: FakeGatewayRequest) => unknown
  history?: RequestListener
  url = ''

  async start(): Promise<void> {
    await new Promise<void>((resolve) => this.http.listen(0, '127.0.0.1', resolve))
    const address = this.http.address() as AddressInfo
    this.url = `ws://127.0.0.1:${address.port}/api/ws`
  }

  constructor() {
    this.http = createServer((_request, response) => {
      if (this.history) return this.history(_request, response)
      response.writeHead(404)
      response.end()
    })
    this.wss = new WebSocketServer({
      noServer: true,
      handleProtocols: (protocols) => protocols.values().next().value ?? false,
    })
    this.http.on('upgrade', (request, socket, head) => {
      this.wss.handleUpgrade(request, socket, head, (ws) => {
        this.wss.emit('connection', ws, request)
      })
    })
    this.wss.on('connection', (ws) => {
      this.connections.push(ws)
      ws.on('message', (data) => this.handleMessage(ws, String(data)))
      ws.on('close', () => {
        const index = this.connections.indexOf(ws)
        if (index >= 0) this.connections.splice(index, 1)
      })
    })
  }

  private openSocket(): WebSocket {
    const ws = [...this.connections].reverse().find((candidate) => candidate.readyState === WebSocket.OPEN)
    if (!ws) throw new Error('fake gateway has no open connection')
    return ws
  }

  private send(ws: WebSocket, message: JsonRpcMessage): void {
    if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(message))
  }

  private respond(ws: WebSocket, id: string | number, result: unknown): void {
    this.send(ws, { jsonrpc: '2.0', id, result })
  }

  private respondError(ws: WebSocket, id: string | number, code: number, message: string, data?: unknown): void {
    this.send(ws, {
      jsonrpc: '2.0',
      id,
      error: { code, message, ...(data === undefined ? {} : { data }) },
    })
  }

  private handleMessage(ws: WebSocket, text: string): void {
    let message: JsonRpcMessage
    try {
      message = JSON.parse(text) as JsonRpcMessage
    } catch {
      return
    }

    // Response from the client to a server->client request.
    if (message.method === undefined && message.id !== undefined) {
      if ('result' in message || 'error' in message) {
        const waiter = this.responseWaiters.get(String(message.id))
        if (waiter) {
          this.responseWaiters.delete(String(message.id))
          waiter(message)
        }
      }
      return
    }

    if (message.method === undefined || message.id === undefined) return
    const params = message.params ?? {}
    this.requests.push({ method: message.method, params })
    const response = this.reply?.({ method: message.method, params })
    if (response !== undefined) {
      this.respond(ws, message.id, response)
      return
    }

    switch (message.method) {
      case 'runtime.describe':
        this.respond(ws, message.id, {
          session_create: {
            sources: ['gui', 'tui', 'cli'],
            parameters: ['source', 'request_id', 'client', 'cwd', 'profile', 'model', 'title', 'provider'],
          },
          capabilities: ['clarify-batch-v1'],
          skin: null,
        })
        return
      case 'session.create':
        this.respond(ws, message.id, {
          session_id: 'sess-test',
          stored_session_id: 'stored-test',
          messages: [],
          message_count: 0,
          running: false,
          authority_epoch: 1,
          replay_epoch: 'epoch-1',
          last_sequence: 0,
          revision: 0,
          execution_generation: 1,
          pending: [],
          prompts: [],
          info: {},
        })
        return
      case 'test.echo':
        this.respond(ws, message.id, params)
        return
      case 'test.fail':
        this.respondError(ws, message.id, -32050, 'test failure', { reason: 'synthetic' })
        return
      default:
        this.respondError(ws, message.id, -32601, `Unknown method: ${message.method}`)
    }
  }

  emitEvent(event: Record<string, unknown>): number {
    const open = this.connections.filter((candidate) => candidate.readyState === WebSocket.OPEN)
    for (const ws of open) {
      this.send(ws, { jsonrpc: '2.0', method: 'event', params: event as unknown as Record<string, unknown> })
    }
    return open.length
  }

  /** Send an approval/clarify-style server request; resolves with the client's JSON-RPC reply. */
  sendServerRequest(
    method: string,
    params: Record<string, unknown>,
    id = `srv-${this.nextServerRequestId++}`,
  ): ServerRequestHandle {
    const ws = this.openSocket()
    const response = new Promise<JsonRpcMessage>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.responseWaiters.delete(id)
        reject(new Error(`timed out waiting for client response to ${id}`))
      }, 5000)
      timer.unref?.()
      this.responseWaiters.set(id, (message) => {
        clearTimeout(timer)
        resolve(message)
      })
    })
    this.send(ws, { jsonrpc: '2.0', id, method, params })
    return { id, response }
  }

  /** Drop every connected socket to exercise GatewayClient reconnect/owner recovery. */
  dropConnections(): void {
    for (const ws of [...this.connections]) {
      try {
        ws.terminate()
      } catch {
        // ignore
      }
    }
  }

  async stop(): Promise<void> {
    this.dropConnections()
    await new Promise<void>((resolve) => this.wss.close(() => resolve()))
    this.http.closeAllConnections?.()
    await new Promise<void>((resolve) => this.http.close(() => resolve()))
  }
}
