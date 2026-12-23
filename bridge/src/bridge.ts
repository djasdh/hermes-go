import { GatewayClient } from './official.ts'
import { homedir } from 'node:os'
import { join } from 'node:path'
import { DesktopRuntime } from './desktop-runtime.ts'
import { RemotePhone } from './remote-phone.ts'
import { LiveSettingsStore } from './live-settings.ts'
import type {
  AnyGatewayEvent,
  GatewayClientOptions,
  GatewayConnection,
  ServerRequest,
} from './official.ts'
import {
  DirectAttachProvider,
  LocalCliAttachProvider,
  type GatewayAttachProvider,
} from './attach.ts'
import {
  parseRemoteCookieUrl,
  RemoteAuthError,
  RemoteCookieSession,
  validateCookieHeader,
} from './remote-auth.ts'
import {
  BridgeError,
  extractRequestId,
  isBridgeCall,
  isRecord,
  toBridgeErrorPayload,
  type BridgeConnectionState,
  type BridgeOutboundMessage,
  type BridgeRequestId,
} from './protocol.ts'
import { HEADLESS_RUNTIME_MANIFEST, runtimeManifestJson } from './runtime-manifest.ts'

const DEFAULT_CONNECT_TIMEOUT_MS = 30_000
const DEFAULT_REQUEST_TIMEOUT_MS = 120_000
const MAX_LOG_TAIL = 200
const CLIENT_NAME_PATTERN = /^[a-z0-9][a-z0-9._-]{0,63}$/
const LAUNCH_SOURCES = ['gui', 'tui', 'cli', 'acp', 'tool', 'oneshot'] as const
type LaunchSource = (typeof LAUNCH_SOURCES)[number]

export interface ConnectParams {
  /** `local` (default): run `hermes gateway attach` inside PRoot. `direct`: use params.url as a grant. */
  mode: 'local' | 'direct'
  profile?: string
  hermesBin?: string
  url?: string
  protocols?: string[]
  /** 远端 Webapp 登录后的 Cookie 请求头值（仅 direct 模式；每次 attach 换取新票据）。 */
  cookie?: string
  username?: string
  profileId?: string
  instanceId?: string
  source: LaunchSource
  timeoutMs?: number
  startupTimeoutMs?: number
  requestTimeoutMs?: number
  clientName?: string
  clientVersion?: string
}

export interface ConnectResult {
  epoch: string
  connected: true
  state: 'connected'
  canonical: boolean
  profileId?: string
  instanceId?: string
}

export interface HermesBridgeOptions {
  write: (message: BridgeOutboundMessage) => void
  log?: (line: string) => void
  version?: string
  dataDirectory?: string
  traceGateway?: (event: Record<string, unknown>) => void
  clientName?: string
  connectTimeoutMs?: number
  requestTimeoutMs?: number
  /** Test/extension seam: override how attach grants are produced per connection. */
  attachProviderFactory?: (params: ConnectParams) => GatewayAttachProvider
}

interface ConnectWaiter {
  resolve: (result: ConnectResult) => void
  reject: (error: unknown) => void
  timer: NodeJS.Timeout
  settled: boolean
}

function positiveNumber(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : fallback
}

function optionalPositiveNumber(value: unknown, name: string): number | undefined {
  if (value === undefined) return undefined
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) {
    throw new BridgeError('INVALID_PARAMS', `${name} must be a positive number`)
  }
  return value
}

function optionalString(value: unknown, name: string): string | undefined {
  if (value === undefined) return undefined
  if (typeof value !== 'string' || value.length === 0) {
    throw new BridgeError('INVALID_PARAMS', `${name} must be a non-empty string`)
  }
  return value
}

export type ServerRequestDispatcher = (request: ServerRequest) => boolean | void

/**
 * 通用服务器请求分发链：处理器按注册顺序尝试，返回 false 表示未命中并交给下一个。
 * 所有处理器都未命中时返回 false，由调用方交回旧处理器。
 */
export class ServerRequestDispatchChain {
  private readonly handlers: ServerRequestDispatcher[] = []

  constructor(private readonly onError?: (error: unknown, request: ServerRequest) => void) {}

  use(handler: ServerRequestDispatcher): () => void {
    this.handlers.push(handler)
    return () => {
      const index = this.handlers.indexOf(handler)
      if (index >= 0) this.handlers.splice(index, 1)
    }
  }

  dispatch(request: ServerRequest): boolean {
    for (const handler of this.handlers) {
      let handled: boolean | void
      try {
        handled = handler(request)
      } catch (error) {
        request.fail(-32603, `server request handler crashed: ${request.method}`)
        this.onError?.(error, request)
        return true
      }
      if (handled !== false) return true
    }
    return false
  }
}

export function normalizeConnectParams(raw: Record<string, unknown>): ConnectParams {
  const mode = raw.mode === undefined ? 'local' : raw.mode
  if (mode !== 'local' && mode !== 'direct') {
    throw new BridgeError('INVALID_PARAMS', 'mode must be "local" or "direct"')
  }

  const source = raw.source === undefined ? 'gui' : raw.source
  if (typeof source !== 'string' || !LAUNCH_SOURCES.includes(source as LaunchSource)) {
    throw new BridgeError('INVALID_PARAMS', `source must be one of: ${LAUNCH_SOURCES.join(', ')}`)
  }

  const protocols = raw.protocols
  if (protocols !== undefined) {
    if (
      !Array.isArray(protocols) ||
      protocols.some((item) => typeof item !== 'string' || item.length === 0)
    ) {
      throw new BridgeError('INVALID_PARAMS', 'protocols must be an array of non-empty strings')
    }
  }

  const clientName = optionalString(raw.clientName, 'clientName')
  if (clientName !== undefined && !CLIENT_NAME_PATTERN.test(clientName)) {
    throw new BridgeError(
      'INVALID_PARAMS',
      'clientName must match ^[a-z0-9][a-z0-9._-]{0,63}$',
    )
  }

  const params: ConnectParams = {
    mode,
    source: source as LaunchSource,
  }

  const profile = optionalString(raw.profile, 'profile')
  if (profile !== undefined) params.profile = profile

  const hermesBin = optionalString(raw.hermesBin, 'hermesBin')
  if (hermesBin !== undefined) params.hermesBin = hermesBin

  const url = optionalString(raw.url, 'url')
  if (url !== undefined) params.url = url

  if (protocols !== undefined) params.protocols = [...(protocols as string[])]

  if (mode === 'direct' && raw.cookie !== undefined) {
    try {
      const cookie = validateCookieHeader(raw.cookie)
      if (!url) throw new RemoteAuthError('INVALID_PARAMS', 'direct mode requires params.url')
      parseRemoteCookieUrl(url)
      params.cookie = cookie
      params.username = optionalString(raw.username, 'username')
    } catch (error) {
      if (error instanceof RemoteAuthError) {
        throw new BridgeError('INVALID_PARAMS', error.message)
      }
      throw error
    }
  }

  const profileId = optionalString(raw.profileId, 'profileId')
  if (profileId !== undefined) params.profileId = profileId

  const instanceId = optionalString(raw.instanceId, 'instanceId')
  if (instanceId !== undefined) params.instanceId = instanceId

  const timeoutMs = optionalPositiveNumber(raw.timeoutMs, 'timeoutMs')
  if (timeoutMs !== undefined) params.timeoutMs = timeoutMs

  const startupTimeoutMs = optionalPositiveNumber(raw.startupTimeoutMs, 'startupTimeoutMs')
  if (startupTimeoutMs !== undefined) params.startupTimeoutMs = startupTimeoutMs

  const requestTimeoutMs = optionalPositiveNumber(raw.requestTimeoutMs, 'requestTimeoutMs')
  if (requestTimeoutMs !== undefined) params.requestTimeoutMs = requestTimeoutMs

  if (clientName !== undefined) params.clientName = clientName

  const clientVersion = optionalString(raw.clientVersion, 'clientVersion')
  if (clientVersion !== undefined) params.clientVersion = clientVersion

  if (mode === 'direct' && !params.url) {
    throw new BridgeError('INVALID_PARAMS', 'direct mode requires params.url')
  }

  return params
}

/**
 * Hermes Go Node Bridge.
 *
 * Owns one official GatewayClient at a time and exposes it to the mobile host
 * as JSON Lines calls/events. Never writes to stdout directly; everything goes
 * through the injected `write` callback (main.ts binds it to stdout).
 */
export class HeadlessRuntimeHost {
  private readonly write: (message: BridgeOutboundMessage) => void
  private readonly log: (line: string) => void
  private readonly version: string
  private readonly clientName: string
  private readonly defaultConnectTimeoutMs: number
  private readonly defaultRequestTimeoutMs: number
  private readonly attachProviderFactory?: (params: ConnectParams) => GatewayAttachProvider

  private state: BridgeConnectionState = 'idle'
  private client: GatewayClient | null = null
  private desktop: DesktopRuntime | null = null
  private readonly directory: string
  private readonly liveSettings: LiveSettingsStore
  private readonly traceGateway?: HermesBridgeOptions['traceGateway']
  private grantUrl?: string
  private remoteAuth?: RemoteCookieSession
  private connectParams: ConnectParams | null = null
  private attachMeta: { profileId?: string; instanceId?: string } = {}
  private pendingServerRequests = new Map<string, ServerRequest>()
  private readonly phone = new RemotePhone()
  private readonly requestDispatchers: ServerRequestDispatchChain
  private connectWaiter: ConnectWaiter | null = null
  private intentionalDisconnect = false
  private shuttingDown = false

  constructor(options: HermesBridgeOptions) {
    this.write = options.write
    this.directory = options.dataDirectory ?? join(homedir(), '.hermes-go', 'desktop')
    this.liveSettings = new LiveSettingsStore(this.directory)
    this.traceGateway = options.traceGateway
    this.log = options.log ?? (() => {})
    this.version = options.version ?? HEADLESS_RUNTIME_MANIFEST.hostVersion
    this.clientName = options.clientName ?? 'hermes-go'
    this.defaultConnectTimeoutMs = options.connectTimeoutMs ?? DEFAULT_CONNECT_TIMEOUT_MS
    this.defaultRequestTimeoutMs = options.requestTimeoutMs ?? DEFAULT_REQUEST_TIMEOUT_MS
    this.attachProviderFactory = options.attachProviderFactory
    this.requestDispatchers = new ServerRequestDispatchChain((error, request) => {
      this.log(
        `server request dispatcher failed (${request.method}): ${
          error instanceof Error ? error.message : String(error)
        }`,
      )
    })
    this.requestDispatchers.use((request) => this.phone.handleRequest(request, {
      direct: this.connectParams?.mode === 'direct',
      connected: this.state === 'connected',
      holdsSession: (params) => this.desktop?.holdsSession(params) === true,
    }))
  }

  // ---------------------------------------------------------------- transport

  /** Handle one JSON Lines frame from the parent (stdin). Never throws. */
  async handleLine(raw: string): Promise<void> {
    const line = raw.trim()
    if (!line) return

    let parsed: unknown
    try {
      parsed = JSON.parse(line)
    } catch {
      this.write({
        type: 'error',
        error: toBridgeErrorPayload(new BridgeError('INVALID_JSON', 'Bridge input is not valid JSON')),
      })
      return
    }

    if (!isBridgeCall(parsed)) {
      this.write({
        type: 'error',
        id: extractRequestId(parsed),
        error: toBridgeErrorPayload(
          new BridgeError(
            'INVALID_REQUEST',
            'Expected { type: "call", id: string|number, method: string, params?: object }',
          ),
        ),
      })
      return
    }

    const afterReply: Array<() => void> = []
    try {
      const result = await this.dispatch(parsed.method, parsed.params, afterReply)
      this.write({ type: 'result', id: parsed.id, result: result ?? null })
    } catch (error) {
      this.write({ type: 'error', id: parsed.id, error: toBridgeErrorPayload(error) })
    } finally {
      for (const release of afterReply) release()
    }
  }

  private async dispatch(method: string, rawParams: unknown, afterReply: Array<() => void>): Promise<unknown> {
    const params = rawParams === undefined ? {} : rawParams
    if (!isRecord(params)) {
      throw new BridgeError('INVALID_PARAMS', 'params must be a JSON object')
    }

    switch (method) {
      case 'ping':
        return {
          pong: true,
          protocolVersion: HEADLESS_RUNTIME_MANIFEST.protocolVersion,
          state: this.state,
          version: this.version,
          runtime: HEADLESS_RUNTIME_MANIFEST.runtime,
        }
      case 'runtime.describe':
        return this.runtimeDescribe()
      case 'status':
        return this.status()
      case 'connect':
        return this.connect(params)
      case 'disconnect':
        return this.disconnect()
      case 'desktop.request':
        return this.desktopRequest(params, afterReply)
      case 'desktop.live.settings.get':
        return this.liveSettings.get()
      case 'desktop.live.settings.set':
        return this.liveSettings.set(params)
      case 'desktop.state':
      case 'desktop.live.start':
      case 'desktop.live.signal':
      case 'desktop.live.end':
      case 'desktop.live.mute':
      case 'desktop.live.watch':
      case 'desktop.live.stopTurn':
      case 'desktop.history':
      case 'desktop.pending':
      case 'desktop.answer':
      case 'desktop.subscribe':
      case 'desktop.unsubscribe':
        if (!this.desktop) throw new BridgeError('NOT_CONNECTED', 'Desktop 连接未就绪')
        return this.desktop.control(method, params)
      case 'desktop.respond':
        return this.gatewayRespond(params)
      case 'logs':
        return this.logs(params)
      default:
        throw new BridgeError('UNKNOWN_METHOD', `Unknown bridge method: ${method}`)
    }
  }

  private emitEvent(event: string, data?: unknown): void {
    this.write(data === undefined ? { type: 'event', event } : { type: 'event', event, data })
  }

  private emitError(id: BridgeRequestId | undefined, error: unknown): void {
    this.write({
      type: 'error',
      ...(id === undefined ? {} : { id }),
      error: toBridgeErrorPayload(error),
    })
  }

  private setState(state: BridgeConnectionState, detail: Record<string, unknown> = {}): void {
    if (state !== 'connected') this.phone.close()
    if (state === 'reconnecting') {
      this.desktop?.suspend()
      this.pendingServerRequests.clear()
    } else if (state !== 'connected') {
      this.desktop?.close()
      this.desktop = null
    }
    if (state !== this.state) this.log(`state ${this.state} -> ${state}`)
    this.state = state
    this.emitEvent('connection.state', { state, ...detail })
  }

  private status(): Record<string, unknown> {
    return {
      state: this.state,
      connected: this.state === 'connected',
      epoch: this.desktop?.connectionEpoch ?? null,
      canonical: this.client?.isCanonical ?? false,
      profileId: this.attachMeta.profileId ?? null,
      instanceId: this.attachMeta.instanceId ?? null,
      pendingServerRequests: [...this.pendingServerRequests.keys()],
      mode: this.connectParams?.mode ?? null,
      runtime: HEADLESS_RUNTIME_MANIFEST.runtime,
      runtimeVersion: HEADLESS_RUNTIME_MANIFEST.hostVersion,
    }
  }

  private runtimeDescribe(): Record<string, unknown> {
    return {
      ...runtimeManifestJson(),
      process: {
        pid: process.pid,
        node: process.version,
        platform: process.platform,
        arch: process.arch,
      },
    }
  }

  // ------------------------------------------------------------------- client

  private createAttachProvider(params: ConnectParams, remoteAuth?: RemoteCookieSession): GatewayAttachProvider {
    if (this.attachProviderFactory) return this.attachProviderFactory(params)
    if (params.mode === 'direct') {
      if (!params.url) throw new BridgeError('INVALID_PARAMS', 'direct mode requires params.url')
      return new DirectAttachProvider({
        url: params.url,
        protocols: params.protocols,
        profileId: params.profileId,
        instanceId: params.instanceId,
        ...(params.cookie !== undefined ? { cookie: params.cookie } : {}),
        ...(remoteAuth ? { auth: remoteAuth } : {}),
      })
    }
    return new LocalCliAttachProvider({ hermesBin: params.hermesBin, profile: params.profile })
  }

  private async connect(raw: Record<string, unknown>): Promise<ConnectResult> {
    if (this.shuttingDown) {
      throw new BridgeError('BRIDGE_SHUTTING_DOWN', 'Bridge is shutting down')
    }
    if (this.connectWaiter) {
      throw new BridgeError('ALREADY_CONNECTING', 'A connect attempt is already in progress')
    }
    if (this.client) {
      throw new BridgeError('ALREADY_CONNECTED', 'Bridge is already connected; disconnect first')
    }

    const params = normalizeConnectParams(raw)
    const timeoutMs = positiveNumber(params.timeoutMs, this.defaultConnectTimeoutMs)
    const requestTimeoutMs = positiveNumber(params.requestTimeoutMs, this.defaultRequestTimeoutMs)

    this.connectParams = params
    this.attachMeta = {}
    this.grantUrl = undefined
    this.remoteAuth = undefined
    this.intentionalDisconnect = false
    this.pendingServerRequests.clear()
    this.setState('connecting', { mode: params.mode, profile: params.profile ?? null })

    let provider: GatewayAttachProvider
    try {
      if (params.mode === 'direct' && params.cookie !== undefined && params.url) {
        this.remoteAuth = new RemoteCookieSession({ url: params.url, cookie: params.cookie })
      }
      provider = this.createAttachProvider(params, this.remoteAuth)
    } catch (error) {
      this.connectParams = null
      this.remoteAuth = undefined
      this.setState('error', { message: error instanceof Error ? error.message : String(error) })
      throw error
    }

    const clientOptions: GatewayClientOptions = {
      connect: async (start: boolean, recover: boolean): Promise<GatewayConnection> => {
        try {
          const grant = await provider.attach({
            start,
            recover,
            timeoutMs: Math.max(1, timeoutMs),
            profile: params.profile,
          })
          if (this.client !== client) throw new BridgeError('DISCONNECTED', '连接已切换')
          this.grantUrl = grant.url
          this.attachMeta = { profileId: grant.profile_id, instanceId: grant.instance_id }
          return grant
        } catch (error) {
          this.log(
            `attach failed (start=${start}, recover=${recover}): ${
              error instanceof Error ? error.message : String(error)
            }`,
          )
          throw error
        }
      },
      source: params.source,
      client: {
        name: params.clientName ?? this.clientName,
        version: params.clientVersion ?? this.version,
      },
      startupTimeoutMs: positiveNumber(params.startupTimeoutMs, timeoutMs),
      requestTimeoutMs,
      onLifecycle: (line: string) => this.log(`[lifecycle] ${line}`),
    }

    let client: GatewayClient
    try {
      client = new GatewayClient(clientOptions)
    } catch (error) {
      this.connectParams = null
      this.setState('error', { message: error instanceof Error ? error.message : String(error) })
      throw error
    }

    this.client = client
    this.attachClientListeners(client)

    const wait = new Promise<ConnectResult>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.settleConnectWaiter(
          new BridgeError('CONNECT_TIMEOUT', `Timed out after ${timeoutMs}ms waiting for gateway.ready`),
        )
      }, timeoutMs)
      timer.unref?.()
      this.connectWaiter = { resolve, reject, timer, settled: false }
    })

    try {
      client.start()
      client.drain()
      return await wait
    } catch (error) {
      if (this.client === client) {
        this.intentionalDisconnect = true
        try {
          client.kill('connect-failed')
        } catch {
          // best effort
        }
        this.client = null
        this.connectParams = null
        this.grantUrl = undefined
        this.remoteAuth = undefined
        this.pendingServerRequests.clear()
        this.attachMeta = {}
        this.setState('error', {
          message: error instanceof Error ? error.message : String(error),
          code: error instanceof BridgeError ? error.code : undefined,
        })
      }
      throw error
    }
  }

  private settleConnectWaiter(value: ConnectResult | Error): void {
    const waiter = this.connectWaiter
    if (!waiter || waiter.settled) return
    waiter.settled = true
    clearTimeout(waiter.timer)
    this.connectWaiter = null
    if (value instanceof Error) waiter.reject(value)
    else waiter.resolve(value)
  }

  private attachClientListeners(client: GatewayClient): void {
    client.on('event', (event: AnyGatewayEvent) => {
      if (this.client !== client) return
      this.handleGatewayEvent(client, event)
    })
    client.on('request', (request: ServerRequest) => {
      if (this.client !== client) return
      if (this.requestDispatchers.dispatch(request)) return
      this.handleServerRequest(request)
    })
    client.on('exit', (code: number | null) => {
      if (this.client !== client) return
      this.handleClientExit(code)
    })
  }

  private handleGatewayEvent(client: GatewayClient, event: AnyGatewayEvent): void {
    const type = typeof (event as { type?: unknown }).type === 'string'
      ? ((event as { type: string }).type)
      : 'unknown'
    const payload = (event as { payload?: unknown }).payload
    const payloadRecord = isRecord(payload) ? payload : {}

    if (type === 'gateway.ready') {
      if (this.state === 'connected') return
      const params = this.connectParams
      if (!params || !client.isCanonical || !this.grantUrl) {
        this.settleConnectWaiter(new BridgeError('CONNECT_FAILED', '需要 canonical Gateway'))
        return
      }
      this.desktop ??= new DesktopRuntime(this.directory, (name, data) => this.emitEvent(name, data),
        data => this.gatewayRespond(data), this.traceGateway, this.liveSettings)
      let epoch: string
      try {
        epoch = this.desktop.attach(client, {
          ...params,
          ...this.attachMeta,
          url: this.grantUrl,
          ...(this.remoteAuth ? { auth: this.remoteAuth } : {}),
        })
      } catch (error) {
        const failure = new BridgeError('CONNECT_FAILED', 'Desktop 初始化失败')
        this.settleConnectWaiter(failure)
        this.setState('error', { message: failure.message })
        return
      }
      const info = {
        epoch,
        canonical: client.isCanonical,
        profileId: this.attachMeta.profileId,
        instanceId: this.attachMeta.instanceId,
      }
      this.setState('connected', info)
      this.settleConnectWaiter({
        epoch,
        connected: true,
        state: 'connected',
        canonical: client.isCanonical,
        ...(this.attachMeta.profileId ? { profileId: this.attachMeta.profileId } : {}),
        ...(this.attachMeta.instanceId ? { instanceId: this.attachMeta.instanceId } : {}),
      })
      return
    }

    if (this.desktop && isRecord(event)) this.desktop.event(event)
    if (isRecord(event) && typeof event.session_id === 'string' &&
        ['message.complete', 'message.error', 'turn.complete', 'error'].includes(type)) {
      this.phone.end(event.session_id)
    }

    if (type === 'gateway.reconnecting') {
      this.setState('reconnecting', {
        attempt: payloadRecord.attempt ?? null,
        delayMs: payloadRecord.delay_ms ?? null,
      })
      return
    }

    if (type === 'gateway.start_timeout') {
      const rawMessage = payloadRecord.stderr_tail
      const message =
        typeof rawMessage === 'string' && rawMessage.trim()
          ? rawMessage.trim()
          : `Gateway did not become ready (${String(payloadRecord.python ?? 'gateway')})`
      if (this.connectWaiter) {
        this.setState('error', { message })
        this.settleConnectWaiter(new BridgeError('CONNECT_FAILED', message))
      } else {
        this.setState('reconnecting', { message })
      }
    }
  }

  private handleServerRequest(request: ServerRequest): void {
    this.pendingServerRequests.set(request.id, request)
    const frame = {
      epoch: this.desktop?.connectionEpoch,
      requestId: request.id,
      method: request.method,
      params: request.params ?? {},
      replayed: request.replayed === true,
    }
    this.desktop?.server(frame)
    this.emitEvent('desktop.server_request', frame)
  }

  private handleClientExit(code: number | null): void {
    if (this.intentionalDisconnect || this.shuttingDown) return

    if (this.connectWaiter) {
      const message = `Gateway transport exited before ready (code ${code ?? 'null'})`
      this.setState('error', { message })
      this.settleConnectWaiter(new BridgeError('CONNECT_FAILED', message))
      return
    }

    // GatewayClient schedules its own reconnect (bounded owner recovery).
    this.setState('reconnecting', { exitCode: code })
  }

  private async disconnect(): Promise<{ state: 'disconnected' }> {
    this.intentionalDisconnect = true

    const client = this.client
    this.client = null
    this.connectParams = null
    this.grantUrl = undefined
    this.remoteAuth = undefined
    this.attachMeta = {}
    this.pendingServerRequests.clear()
    this.settleConnectWaiter(new BridgeError('DISCONNECTED', 'Disconnected before gateway.ready'))

    if (client) {
      try {
        client.kill('requested')
      } catch (error) {
        this.log(`kill failed: ${error instanceof Error ? error.message : String(error)}`)
      }
    }

    this.setState('disconnected')
    return { state: 'disconnected' }
  }

  // ------------------------------------------------------------------ gateway

  private async desktopRequest(raw: Record<string, unknown>, afterReply: Array<() => void>): Promise<unknown> {
    const method = raw.method
    if (typeof method !== 'string' || method.trim().length === 0) {
      throw new BridgeError('INVALID_PARAMS', 'desktop.request 需要方法名')
    }

    const params = raw.params === undefined ? {} : raw.params
    if (!isRecord(params)) {
      throw new BridgeError('INVALID_PARAMS', 'desktop.request 的参数必须为对象')
    }

    const timeoutMs = optionalPositiveNumber(raw.timeoutMs, 'timeoutMs')

    const client = this.client
    if (!client || this.state === 'idle' || this.state === 'disconnected' || this.state === 'error') {
      throw new BridgeError('NOT_CONNECTED', 'Bridge is not connected; call connect first')
    }

    try {
      if (!this.desktop) throw new BridgeError('NOT_CONNECTED', 'Desktop 请求需要已就绪的 canonical 连接')
      return await this.desktop.request(method, params, timeoutMs, afterReply, raw)
    } catch (error) {
      if (error instanceof BridgeError) throw error
      const payload = toBridgeErrorPayload(error)
      throw new BridgeError(payload.code, payload.message, payload.data)
    }
  }

  private async gatewayRespond(raw: Record<string, unknown>): Promise<{ delivered: true }> {
    if (raw.epoch !== undefined && raw.epoch !== this.desktop?.connectionEpoch) {
      throw new BridgeError('STALE_CONNECTION', '连接已切换')
    }
    const requestId = raw.requestId
    if (typeof requestId !== 'string' || requestId.length === 0) {
      throw new BridgeError('INVALID_PARAMS', 'desktop.respond 需要 requestId')
    }

    const pending = this.pendingServerRequests.get(requestId)
    if (!pending) {
      throw new BridgeError('UNKNOWN_SERVER_REQUEST', `No pending server request: ${requestId}`)
    }

    let delivered: boolean | void
    if (raw.error !== undefined) {
      if (!isRecord(raw.error) || typeof raw.error.message !== 'string') {
        throw new BridgeError('INVALID_PARAMS', 'error must be { code?: number, message: string }')
      }
      const code =
        typeof raw.error.code === 'number' && Number.isFinite(raw.error.code)
          ? raw.error.code
          : -32000
      delivered = pending.fail(code, raw.error.message)
    } else {
      const result = raw.result === undefined ? {} : raw.result
      if (!isRecord(result)) {
        throw new BridgeError('INVALID_PARAMS', 'result must be a JSON object')
      }
      delivered = pending.respond(result)
    }

    if (delivered === false) {
      throw new BridgeError(
        'RESPONSE_NOT_DELIVERED',
        'Gateway transport is not available; the server request stays pending',
      )
    }

    this.pendingServerRequests.delete(requestId)
    return { delivered: true }
  }

  private logs(raw: Record<string, unknown>): { lines: string[] } {
    const requested = optionalPositiveNumber(raw.limit, 'limit')
    const limit = Math.min(MAX_LOG_TAIL, Math.max(1, Math.floor(requested ?? 50)))
    const tail = this.client?.getLogTail(limit) ?? ''
    return { lines: tail ? tail.split('\n') : [] }
  }

  async shutdown(): Promise<void> {
    if (this.shuttingDown) return
    this.phone.close()
    this.desktop?.close()
    this.desktop = null
    this.shuttingDown = true
    this.intentionalDisconnect = true

    const client = this.client
    this.client = null
    this.connectParams = null
    this.grantUrl = undefined
    this.remoteAuth = undefined
    this.pendingServerRequests.clear()
    this.settleConnectWaiter(new BridgeError('BRIDGE_SHUTTING_DOWN', 'Bridge is shutting down'))

    if (client) {
      try {
        client.kill('shutdown')
      } catch {
        // best effort
      }
    }
  }
}

/** Compatibility alias for existing embedders and tests. */
export { HeadlessRuntimeHost as HermesBridge }
