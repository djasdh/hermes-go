import { HermesBridge, type HermesBridgeOptions } from '../src/bridge.ts'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { BridgeErrorPayload, BridgeOutboundMessage } from '../src/protocol.ts'

export interface WaitOptions {
  timeoutMs?: number
  label?: string
  from?: number
}

interface Waiter {
  predicate: (message: BridgeOutboundMessage) => boolean
  resolve: (message: BridgeOutboundMessage) => void
  timer: NodeJS.Timeout
}

export class BridgeHarness {
  readonly messages: BridgeOutboundMessage[] = []
  readonly bridge: HermesBridge
  readonly dataDirectory: string
  private readonly waiters: Waiter[] = []
  private sequence = 0

  constructor(options: Partial<HermesBridgeOptions> = {}) {
    const dataDirectory = options.dataDirectory ?? mkdtempSync(join(tmpdir(), 'desktop-test-'))
    if (!options.dataDirectory) process.once('exit', () => rmSync(dataDirectory, { recursive: true, force: true }))
    this.dataDirectory = dataDirectory
    this.bridge = new HermesBridge({
      dataDirectory,
      traceGateway: data => this.record({ type: 'event', event: 'trace.gateway', data }),
      write: (message) => this.record(message),
      log: () => {},
      ...options,
    })
  }

  private record(message: BridgeOutboundMessage): void {
    this.messages.push(message)
    for (const waiter of [...this.waiters]) {
      if (!waiter.predicate(message)) continue
      clearTimeout(waiter.timer)
      this.waiters.splice(this.waiters.indexOf(waiter), 1)
      waiter.resolve(message)
    }
  }

  mark(): number {
    return this.messages.length
  }

  waitFor<T extends BridgeOutboundMessage = BridgeOutboundMessage>(
    predicate: (message: BridgeOutboundMessage) => boolean,
    options: WaitOptions = {},
  ): Promise<T> {
    const { timeoutMs = 6000, label = 'message', from = 0 } = options
    const existing = this.messages.slice(from).find(predicate)
    if (existing) return Promise.resolve(existing as T)
    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.waiters.splice(
          this.waiters.findIndex((waiter) => waiter.timer === timer),
          1,
        )
        reject(new Error(`Timed out waiting for ${label}`))
      }, timeoutMs)
      timer.unref?.()
      this.waiters.push({
        predicate,
        resolve: (message) => resolve(message as T),
        timer,
      })
    })
  }

  waitForEvent(
    event: string,
    dataPredicate?: (data: unknown) => boolean,
    options: WaitOptions = {},
  ): Promise<{ type: 'event'; event: string; data?: unknown }> {
    return this.waitFor(
      (message) =>
        message.type === 'event' &&
        message.event === event &&
        (dataPredicate === undefined || dataPredicate(message.data)),
      { label: `event ${event}`, ...options },
    ) as Promise<{ type: 'event'; event: string; data?: unknown }>
  }

  private async sendCall(method: string, params?: unknown): Promise<{ id: string; pending: Promise<BridgeOutboundMessage> }> {
    const id = `test-${++this.sequence}`
    const pending = this.waitFor(
      (message) => (message.type === 'result' || message.type === 'error') && message.id === id,
      { timeoutMs: 10000, label: `${method} response` },
    )
    await this.bridge.handleLine(JSON.stringify({ type: 'call', id, method, params }))
    return { id, pending }
  }

  async call(method: string, params?: unknown): Promise<unknown> {
    const { pending } = await this.sendCall(method, params)
    const message = await pending
    if (message.type === 'error') {
      const error = new Error(message.error.message) as Error & { code?: string; data?: unknown }
      error.code = message.error.code
      error.data = message.error.data
      throw error
    }
    return message.type === 'result' ? message.result : undefined
  }

  async callError(method: string, params?: unknown): Promise<BridgeErrorPayload> {
    const { pending } = await this.sendCall(method, params)
    const message = await pending
    if (message.type === 'error') return message.error
    throw new Error(`Expected ${method} to fail, got result: ${JSON.stringify(message)}`)
  }

  line(raw: string): Promise<void> {
    return this.bridge.handleLine(raw)
  }
}
