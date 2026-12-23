// 历史消息读取：复用官方 Desktop 的 REST 分页与游标记录。
// 本地连接走官方 native-http 一次性 ticket（`hermes gateway tickets --serve`），
// 远端 webapp 使用官方 `X-Hermes-Session-Token` 令牌请求头；凭据只进请求头。
import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import {
  createSessionsApi,
  LATEST_SESSION_MESSAGES_LIMIT,
  TOOL_OUTPUT_PREVIEW_CHARS,
  type ProfileScope,
  type SessionMessage,
  type SessionMessagesResponse,
  type SessionsHostRequest,
} from '../../third_party/hermes-desktop/src/api/sessions.ts'
import {
  parseRemoteCookieUrl,
  RemoteAuthError,
  RemoteCookieSession,
} from './remote-auth.ts'
import {
  clearTranscriptTail,
  pageHonorsLatestOrder,
  recordTranscriptBackfillPage,
  recordTranscriptTail,
  transcriptTailState,
  type TranscriptTailState,
} from '../../third_party/hermes-desktop/src/store/transcript-tail.ts'

export interface DesktopHistoryOptions {
  mode: 'local' | 'direct'
  /** 本次连接 grant.url（WebSocket URL；远端 token 从 query 提取后不进入 HTTP URL）。 */
  url: string
  /** 远端 Webapp 登录 Cookie（direct 模式；与 url 同源使用，不进入 URL）。 */
  cookie?: string
  username?: string
  /** Bridge 共享的 Cookie 会话，用于连接重连/REST 间同步 Set-Cookie 更新。 */
  auth?: RemoteCookieSession
  profileId?: string
  instanceId?: string
  hermesBin?: string
  profile?: string
}

export type HistoryErrorCode =
  | 'INVALID_PARAMS'
  | 'CLOSED'
  | 'HTTP_ERROR'
  | 'INVALID_RESPONSE'
  | 'NO_TAIL'
  | 'REDIRECT'
  | 'TICKET_FAILED'
  | 'TIMEOUT'

export class HistoryError extends Error {
  readonly code: HistoryErrorCode
  readonly status?: number

  constructor(code: HistoryErrorCode, message: string, options?: { status?: number }) {
    super(message)
    this.name = 'HistoryError'
    this.code = code
    if (options?.status !== undefined) this.status = options.status
  }
}

export interface HistoryMessagesResult {
  session_id?: string
  messages: SessionMessage[]
  pagination?: SessionMessagesResponse['pagination']
  tail: TranscriptTailState | undefined
}

interface ParsedGrantUrl {
  origin: string
  basePath: string
  token?: string
}

interface LocalTicketEndpoint {
  instance_id: string
  profile_id: string
  api_origin: string
}

interface PendingTicket {
  resolve: (ticket: string) => void
  reject: (error: Error) => void
  timer: NodeJS.Timeout
}

interface TicketChannel {
  child: ChildProcessWithoutNullStreams
  buffer: string
  closed: boolean
  endpoint?: LocalTicketEndpoint
  helloError?: Error
  helloTimer?: NodeJS.Timeout
  nextId: number
  pending: Map<number, PendingTicket>
  ready: Promise<LocalTicketEndpoint>
  rejectReady?: (error: Error) => void
  resolveReady?: (endpoint: LocalTicketEndpoint) => void
}

const DEFAULT_HERMES_BIN = 'hermes'
const DEFAULT_TICKET_HELLO_TIMEOUT_MS = 5_000
const DEFAULT_TICKET_REPLY_TIMEOUT_MS = 5_000
const DEFAULT_HTTP_TIMEOUT_MS = 30_000
const MAX_TICKET_LINE_BUFFER = 1024 * 1024
const PROFILE_NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function closedError(): HistoryError {
  return new HistoryError('CLOSED', 'History reader is closed')
}

function timeoutFromEnv(name: string, fallback: number): number {
  const raw = process.env[name]
  if (raw === undefined || raw.trim() === '') return fallback
  const value = Number(raw)
  return Number.isFinite(value) && value > 0 ? value : fallback
}

function parseGrantUrl(raw: string, mode: 'local' | 'direct'): ParsedGrantUrl {
  if (typeof raw !== 'string' || !raw.trim()) {
    throw new HistoryError('INVALID_PARAMS', 'url must be a non-empty string')
  }

  let url: URL
  try {
    url = new URL(raw)
  } catch {
    throw new HistoryError('INVALID_PARAMS', 'url must be a valid URL')
  }

  if (!['ws:', 'wss:', 'http:', 'https:'].includes(url.protocol)) {
    throw new HistoryError('INVALID_PARAMS', 'url must use ws, wss, http or https')
  }
  if (!url.hostname || url.username || url.password) {
    throw new HistoryError('INVALID_PARAMS', 'url must be a gateway URL without credentials')
  }
  if (url.hash) {
    throw new HistoryError('INVALID_PARAMS', 'url must not contain a fragment')
  }

  const httpProtocol = url.protocol === 'ws:' || url.protocol === 'http:' ? 'http:' : 'https:'
  const originUrl = new URL(url.href)
  originUrl.protocol = httpProtocol
  originUrl.pathname = '/'
  originUrl.search = ''
  originUrl.hash = ''
  const origin = originUrl.origin

  let basePath = url.pathname.replace(/\/+$/, '')
  if (basePath.endsWith('/api/ws')) {
    basePath = basePath.slice(0, -'/api/ws'.length)
  }
  if (basePath === '/') basePath = ''
  if (basePath && !basePath.startsWith('/')) basePath = `/${basePath}`

  if (mode === 'local' && basePath) {
    throw new HistoryError('INVALID_PARAMS', 'local grant url must name the gateway origin root')
  }

  const rawToken = url.searchParams.get('token')
  const token = rawToken && rawToken.length > 0 ? rawToken : undefined

  return { origin, basePath, ...(token ? { token } : {}) }
}

function normalizeProfile(value: unknown): string | undefined {  if (value === undefined || value === null) return undefined
  if (typeof value !== 'string') {
    throw new HistoryError('INVALID_PARAMS', 'profile must be a string')
  }
  return value.length > 0 ? value : undefined
}

function normalizeLimit(value: unknown): number {
  if (value === undefined || value === null) return LATEST_SESSION_MESSAGES_LIMIT
  if (typeof value !== 'number' || !Number.isInteger(value) || value <= 0) {
    throw new HistoryError('INVALID_PARAMS', 'limit must be a positive integer')
  }
  return value
}

function ticketProfileFor(value: string | null | undefined): string | undefined {
  const trimmed = (value ?? '').trim()
  if (!trimmed || trimmed === 'current') return undefined
  if (!PROFILE_NAME_RE.test(trimmed)) {
    throw new HistoryError('INVALID_PARAMS', 'Invalid profile route')
  }
  return trimmed
}

function historyErrorFromRemoteAuth(error: unknown): HistoryError {
  if (error instanceof RemoteAuthError) {
    return error.code === 'INVALID_PARAMS'
      ? new HistoryError('INVALID_PARAMS', error.message)
      : new HistoryError('TICKET_FAILED', error.message)
  }
  return new HistoryError('INVALID_PARAMS', 'Invalid remote cookie configuration')
}

function publicTail(state: TranscriptTailState | undefined): TranscriptTailState | undefined {
  if (state && 'profile' in state && state.profile === undefined) {
    const { profile: _unused, ...rest } = state
    return rest
  }
  return state
}

/**
 * 读取一个连接的会话历史。实例对应一次已授权的网关连接；`close()` 后不可复用。
 */
export class DesktopHistory {
  readonly #mode: 'local' | 'direct'
  readonly #origin: string
  readonly #basePath: string
  readonly #token?: string
  readonly #auth?: RemoteCookieSession
  readonly #profileId?: string
  readonly #instanceId?: string
  readonly #hermesBin: string
  readonly #profile?: string
  readonly #helloTimeoutMs: number
  readonly #ticketTimeoutMs: number
  readonly #httpTimeoutMs: number
  readonly #closeController = new AbortController()
  readonly #sessionsApi: ReturnType<typeof createSessionsApi>
  readonly #channels = new Set<TicketChannel>()
  #channel: TicketChannel | null = null
  #channelStarting: Promise<TicketChannel> | null = null
  #closed = false
  readonly #connectionId = randomUUID()
  readonly #tails = new Map<string, { id: string; profile?: string }>()

  #owner(profile?: string) {
    return { connectionId: this.#connectionId, profile }
  }

  constructor(options: DesktopHistoryOptions) {
    if (!isRecord(options)) {
      throw new HistoryError('INVALID_PARAMS', 'options must be an object')
    }
    if (options.mode !== 'local' && options.mode !== 'direct') {
      throw new HistoryError('INVALID_PARAMS', 'mode must be "local" or "direct"')
    }
    if (options.mode === 'local' && (options.cookie !== undefined || options.auth !== undefined)) {
      throw new HistoryError('INVALID_PARAMS', 'cookie is only supported in direct mode')
    }

    let parsed: ParsedGrantUrl
    let auth: RemoteCookieSession | undefined
    if (options.mode === 'direct' && options.auth !== undefined) {
      if (!(options.auth instanceof RemoteCookieSession)) {
        throw new HistoryError('INVALID_PARAMS', 'auth must be a RemoteCookieSession')
      }
      let strict: ReturnType<typeof parseRemoteCookieUrl>
      try {
        strict = parseRemoteCookieUrl(options.url)
      } catch (error) {
        throw historyErrorFromRemoteAuth(error)
      }
      if (
        options.auth.target.origin !== strict.origin ||
        options.auth.target.basePath !== strict.basePath
      ) {
        throw new HistoryError('INVALID_PARAMS', 'auth does not match the gateway URL')
      }
      auth = options.auth
      parsed = { origin: auth.target.origin, basePath: auth.target.basePath }
    } else if (options.mode === 'direct' && options.cookie !== undefined) {
      try {
        auth = new RemoteCookieSession({ url: options.url, cookie: options.cookie })
      } catch (error) {
        throw historyErrorFromRemoteAuth(error)
      }
      parsed = { origin: auth.target.origin, basePath: auth.target.basePath }
    } else {
      parsed = parseGrantUrl(options.url, options.mode)
    }

    this.#mode = options.mode
    this.#origin = parsed.origin
    this.#basePath = parsed.basePath
    this.#token = parsed.token
    this.#auth = auth
    this.#profileId = options.profileId
    this.#instanceId = options.instanceId
    this.#hermesBin = options.hermesBin || process.env.HERMES_BIN || DEFAULT_HERMES_BIN
    this.#profile = options.profile
    this.#helloTimeoutMs = timeoutFromEnv('HERMES_GO_HISTORY_HELLO_TIMEOUT_MS', DEFAULT_TICKET_HELLO_TIMEOUT_MS)
    this.#ticketTimeoutMs = timeoutFromEnv('HERMES_GO_HISTORY_TICKET_TIMEOUT_MS', DEFAULT_TICKET_REPLY_TIMEOUT_MS)
    this.#httpTimeoutMs = timeoutFromEnv('HERMES_GO_HISTORY_HTTP_TIMEOUT_MS', DEFAULT_HTTP_TIMEOUT_MS)
    this.#sessionsApi = createSessionsApi({
      request: <T>(request: SessionsHostRequest) => this.#httpRequest(request) as Promise<T>,
    })
  }

  async messages(params: Record<string, unknown>): Promise<HistoryMessagesResult> {
    if (this.#closed) throw closedError()
    if (!isRecord(params)) {
      throw new HistoryError('INVALID_PARAMS', 'params must be an object')
    }
    const sessionId = params.session_id
    if (typeof sessionId !== 'string' || !sessionId) {
      throw new HistoryError('INVALID_PARAMS', 'session_id must be a non-empty string')
    }
    const profile = normalizeProfile(params.profile)
    const limit = normalizeLimit(params.limit)
    const older = params.older
    if (older !== undefined && typeof older !== 'boolean') {
      throw new HistoryError('INVALID_PARAMS', 'older must be a boolean')
    }

    if (older === true) {
      return this.#olderMessages(sessionId, profile, limit)
    }
    return this.#tailMessages(sessionId, profile, limit)
  }

  async #tailMessages(
    sessionId: string,
    profile: string | undefined,
    limit: number,
  ): Promise<HistoryMessagesResult> {
    const rawPage = await this.#sessionsApi.getSessionMessages(sessionId, profile, {
      includeCompacted: true,
      limit,
      order: 'latest',
      toolPreviewChars: TOOL_OUTPUT_PREVIEW_CHARS,
    })
    if (this.#closed) throw closedError()
    if (!isRecord(rawPage) || !Array.isArray(rawPage.messages)) {
      throw new HistoryError('INVALID_RESPONSE', 'History response is missing messages')
    }

    const page = pageHonorsLatestOrder(rawPage)
      ? rawPage
      : await this.#sessionsApi.completeTranscriptForOrderlessBackend(sessionId, profile, rawPage, {})
    if (this.#closed) throw closedError()
    if (!isRecord(page) || !Array.isArray(page.messages)) {
      throw new HistoryError('INVALID_RESPONSE', 'History response is missing messages')
    }

    const owner = this.#owner(profile)
    for (const id of new Set([sessionId, page.session_id])) {
      if (typeof id !== 'string' || !id) continue
      recordTranscriptTail(id, page, profile, owner)
      this.#tails.set(JSON.stringify([profile, id]), { id, profile })
    }
    const tail = transcriptTailState(sessionId, owner)
    return { session_id: page.session_id, messages: page.messages, pagination: page.pagination, tail: publicTail(tail) }
  }

  async #olderMessages(
    sessionId: string,
    profile: string | undefined,
    limit: number,
  ): Promise<HistoryMessagesResult> {
    const owner = this.#owner(profile)
    const tailBefore = transcriptTailState(sessionId, owner)
    if (!tailBefore) {
      throw new HistoryError('NO_TAIL', 'No cached tail for session; load the newest page first')
    }

    const storedScope = (tailBefore.profile ?? undefined) as ProfileScope | undefined
    const requestProfile: ProfileScope | undefined = storedScope ?? profile
    const usedCursor = Boolean(tailBefore.nextCursor)
    const page = usedCursor
      ? await this.#sessionsApi.getOlderSessionMessages(
          sessionId,
          requestProfile as ProfileScope,
          tailBefore.nextOffset,
          limit,
          tailBefore.nextCursor,
        )
      : await this.#sessionsApi.getOlderSessionMessages(
          sessionId,
          requestProfile as ProfileScope,
          tailBefore.nextOffset,
          limit,
        )
    if (this.#closed) throw closedError()
    if (!isRecord(page) || !Array.isArray(page.messages)) {
      throw new HistoryError('INVALID_RESPONSE', 'History response is missing messages')
    }

    if (transcriptTailState(sessionId, owner) !== tailBefore) {
      throw new HistoryError('NO_TAIL', '历史游标已更新，请重新读取')
    }
    recordTranscriptBackfillPage(sessionId, page, owner, { usedCursor })
    const tail = transcriptTailState(sessionId, owner)
    return { messages: page.messages, pagination: page.pagination, tail: publicTail(tail) }
  }

  /** 替换当前连接的 Cookie；后续 REST/重连票据请求使用新值。 */
  updateCookie(cookie: string): void {
    if (this.#closed) throw closedError()
    if (!this.#auth) throw new HistoryError('INVALID_PARAMS', 'Cookie mode is not enabled')
    try {
      this.#auth.updateCookie(cookie)
    } catch (error) {
      throw historyErrorFromRemoteAuth(error)
    }
  }

  #buildUrl(path: string): URL {
    if (typeof path !== 'string' || !path.startsWith('/')) {
      throw new HistoryError('INVALID_RESPONSE', 'History request path is invalid')
    }
    const url = new URL(`${this.#basePath}${path}`, `${this.#origin}/`)
    if (url.origin !== this.#origin) {
      throw new HistoryError('INVALID_RESPONSE', 'History request left the gateway origin')
    }
    if (
      this.#basePath &&
      url.pathname !== this.#basePath &&
      !url.pathname.startsWith(`${this.#basePath}/`)
    ) {
      throw new HistoryError('INVALID_RESPONSE', 'History request left the gateway base path')
    }
    return url
  }

  // 与历史共用当前连接的鉴权和路由。仅允许 Desktop Live 所用的固定端点。
  async liveRequest(profile: string, path: string, body?: unknown) {
    if (!/^\/api\/audio\/voice-live\/(status|session|release)$/.test(path)) {
      throw new HistoryError('INVALID_PARAMS', '未知的 Live 请求')
    }
    const query = new URLSearchParams({ profile })
    return this.#httpRequest({ path: `${path}?${query}`, profile, body, live: true })
  }

  async #httpRequest(request: SessionsHostRequest & { body?: unknown; live?: boolean }): Promise<unknown> {
    if (this.#closed) throw closedError()
    const url = this.#buildUrl(request.path)

    let ticket: string | undefined
    if (this.#mode === 'local') {
      const selector = url.searchParams.get('profile') ?? request.profile
      ticket = await this.#mintNativeTicket(selector)
    }
    if (this.#closed) throw closedError()

    const controller = new AbortController()
    const abortOnClose = () => controller.abort()
    this.#closeController.signal.addEventListener('abort', abortOnClose, { once: true })
    if (this.#closeController.signal.aborted) abortOnClose()
    let timedOut = false
    const timer = setTimeout(() => {
      timedOut = true
      controller.abort()
    }, request.live ? 45_000 : this.#httpTimeoutMs)

    try {
      const headers: Record<string, string> = {}
      if (this.#mode === 'local' && ticket) {
        headers['X-Hermes-Gateway-Ticket'] = ticket
      }
      if (this.#mode === 'direct' && this.#token) {
        headers['X-Hermes-Session-Token'] = this.#token
      }
      if (this.#auth) {
        for (const [key, value] of Object.entries(this.#auth.requestHeaders())) {
          if (headers[key] === undefined) headers[key] = value
        }
      }
      if (request.passive) {
        headers['X-Hermes-Background'] = '1'
      }

      const body = request.body === undefined ? undefined : JSON.stringify(request.body)
      if (body !== undefined) headers['Content-Type'] = 'application/json'
      let response: Response
      try {
        response = await fetch(url, {
          headers,
          method: body === undefined ? 'GET' : 'POST',
          body,
          redirect: 'manual',
          signal: controller.signal,
        })
      } catch {
        if (this.#closed) throw closedError()
        if (timedOut) throw new HistoryError('TIMEOUT', request.live ? 'Live 连接超时' : 'History request timed out')
        throw new HistoryError('HTTP_ERROR', request.live ? '无法连接 Live 服务' : 'History request failed (network error)')
      }

      // 仅更新来自同一目标的 Cookie；重定向不会跟随，跨主机响应不会进入会话。
      if (this.#auth) this.#auth.applyResponse(response)

      if (response.status >= 300 && response.status < 400) {
        try {
          await response.body?.cancel()
        } catch {
          // ignore cancelled body
        }
        throw new HistoryError('REDIRECT', 'History request was redirected')
      }
      if (response.status < 200 || response.status >= 300) {
        const status = response.status
        try {
          await response.body?.cancel()
        } catch {
          // ignore cancelled body
        }
        if (request.live) {
          const message = status === 503 ? '当前配置没有可用的 GPT-Live 凭据' : `Live 请求失败 (HTTP ${status})`
          throw new HistoryError('HTTP_ERROR', message, { status })
        }
        throw new HistoryError('HTTP_ERROR', `History request failed (HTTP ${status})`, { status })
      }

      let text: string
      try {
        text = await response.text()
      } catch {
        if (this.#closed) throw closedError()
        if (timedOut) throw new HistoryError('TIMEOUT', 'History request timed out')
        throw new HistoryError('HTTP_ERROR', 'History request failed (network error)')
      }
      if (this.#closed) throw closedError()
      if (!text) return null
      try {
        return JSON.parse(text) as unknown
      } catch {
        throw new HistoryError('INVALID_RESPONSE', 'History response was not valid JSON')
      }
    } finally {
      clearTimeout(timer)
      this.#closeController.signal.removeEventListener('abort', abortOnClose)
    }
  }

  async #getTicketChannel(): Promise<TicketChannel> {
    if (this.#closed) throw closedError()
    const current = this.#channel
    if (current && !current.closed) {
      if (current.endpoint) return current
      return current.ready.then(() => current)
    }
    if (this.#channelStarting) return this.#channelStarting
    if (current?.closed && this.#channel === current) this.#channel = null

    const starting = this.#spawnTicketChannel()
    this.#channelStarting = starting
    try {
      const channel = await starting
      if (this.#closed) throw closedError()
      return channel
    } finally {
      if (this.#channelStarting === starting) this.#channelStarting = null
    }
  }

  #spawnTicketChannel(): Promise<TicketChannel> {
    const args: string[] = []
    if (this.#profile) args.push('--profile', this.#profile)
    args.push('gateway', 'tickets', '--serve')

    let child: ChildProcessWithoutNullStreams
    try {
      child = spawn(this.#hermesBin, args, {
        env: process.env,
        stdio: ['pipe', 'pipe', 'pipe'],
        windowsHide: true,
      })
    } catch {
      return Promise.reject(new HistoryError('TICKET_FAILED', 'Could not start hermes gateway tickets'))
    }

    let resolveReady!: (endpoint: LocalTicketEndpoint) => void
    let rejectReady!: (error: Error) => void
    const ready = new Promise<LocalTicketEndpoint>((resolve, reject) => {
      resolveReady = resolve
      rejectReady = reject
    })
    void ready.catch(() => undefined)

    const channel: TicketChannel = {
      child,
      buffer: '',
      closed: false,
      nextId: 1,
      pending: new Map(),
      ready,
      rejectReady,
      resolveReady,
    }
    this.#channel = channel
    this.#channels.add(channel)

    child.stdout.setEncoding('utf8')
    child.stderr.setEncoding('utf8')
    child.stderr.on('data', () => undefined)
    child.stdin.on('error', () => undefined)
    child.stdout.on('data', (chunk: string) => this.#onTicketData(channel, chunk))
    child.stdout.on('end', () => {
      if (!channel.closed && !channel.endpoint) {
        this.#failChannel(channel, new HistoryError('TICKET_FAILED', 'Gateway ticket channel closed'), false)
      }
    })
    child.on('error', () => {
      this.#failChannel(channel, new HistoryError('TICKET_FAILED', 'Could not start hermes gateway tickets'), false)
    })
    child.on('close', () => {
      if (!channel.closed) {
        const error = this.#closed
          ? closedError()
          : new HistoryError('TICKET_FAILED', 'Gateway ticket channel closed')
        this.#failChannel(channel, error, false)
      }
    })

    channel.helloTimer = setTimeout(() => {
      this.#failChannel(channel, new HistoryError('TIMEOUT', 'Gateway ticket hello timed out'), true)
    }, this.#helloTimeoutMs)
    channel.helloTimer.unref?.()

    return ready.then(() => channel)
  }

  #onTicketData(channel: TicketChannel, chunk: string): void {
    if (channel.closed) return
    channel.buffer += chunk
    if (channel.buffer.length > MAX_TICKET_LINE_BUFFER) {
      this.#failChannel(channel, new HistoryError('INVALID_RESPONSE', 'Gateway ticket output too large'), true)
      return
    }
    for (;;) {
      const newline = channel.buffer.indexOf('\n')
      if (newline < 0) break
      const line = channel.buffer.slice(0, newline).replace(/\r$/, '')
      channel.buffer = channel.buffer.slice(newline + 1)
      if (!line.trim()) continue
      if (!this.#handleTicketLine(channel, line)) return
      if (channel.closed) return
    }
  }

  #handleTicketLine(channel: TicketChannel, line: string): boolean {
    let payload: unknown
    try {
      payload = JSON.parse(line) as unknown
    } catch {
      this.#failChannel(channel, new HistoryError('INVALID_RESPONSE', 'Invalid gateway ticket response'), true)
      return false
    }
    if (!isRecord(payload)) {
      this.#failChannel(channel, new HistoryError('INVALID_RESPONSE', 'Invalid gateway ticket response'), true)
      return false
    }

    if (!channel.endpoint) {
      const endpoint = this.#validateHello(payload)
      if (!endpoint) {
        this.#failChannel(
          channel,
          new HistoryError('TICKET_FAILED', 'Gateway ticket hello does not match this connection'),
          true,
        )
        return false
      }
      channel.endpoint = endpoint
      if (channel.helloTimer) {
        clearTimeout(channel.helloTimer)
        channel.helloTimer = undefined
      }
      channel.resolveReady?.(endpoint)
      channel.resolveReady = undefined
      channel.rejectReady = undefined
      return true
    }

    const id = payload.id
    if (typeof id !== 'number') {
      this.#failChannel(channel, new HistoryError('INVALID_RESPONSE', 'Unexpected gateway ticket response'), true)
      return false
    }
    if (!channel.pending.has(id)) {
      // A late answer to a request that already timed out must not poison the channel.
      return true
    }
    const pending = channel.pending.get(id)!
    channel.pending.delete(id)
    clearTimeout(pending.timer)

    if (payload.ok === true) {
      if (typeof payload.ticket !== 'string' || !payload.ticket) {
        pending.reject(new HistoryError('INVALID_RESPONSE', 'Gateway did not return a ticket'))
        return true
      }
      pending.resolve(payload.ticket)
      return true
    }

    const errorRecord = isRecord(payload.error) ? payload.error : {}
    const rawCode = typeof errorRecord.code === 'string' ? errorRecord.code : ''
    const code = /^[a-z0-9_]+$/i.test(rawCode) ? rawCode : 'unknown'
    pending.reject(new HistoryError('TICKET_FAILED', `Gateway refused the history ticket (${code})`))
    return true
  }

  #validateHello(payload: Record<string, unknown>): LocalTicketEndpoint | null {
    if (payload.type !== 'hello' || payload.protocol !== 1) return null
    const endpoint = payload.endpoint
    if (!isRecord(endpoint)) return null
    if (
      typeof endpoint.instance_id !== 'string' ||
      !endpoint.instance_id ||
      typeof endpoint.profile_id !== 'string' ||
      !endpoint.profile_id ||
      typeof endpoint.api_origin !== 'string' ||
      !endpoint.api_origin
    ) {
      return null
    }
    if (this.#instanceId !== undefined && endpoint.instance_id !== this.#instanceId) return null
    if (this.#profileId !== undefined && endpoint.profile_id !== this.#profileId) return null

    let apiOrigin: URL
    try {
      apiOrigin = new URL(endpoint.api_origin)
    } catch {
      return null
    }
    if (
      !['http:', 'https:'].includes(apiOrigin.protocol) ||
      apiOrigin.username ||
      apiOrigin.password ||
      apiOrigin.pathname !== '/' ||
      apiOrigin.search ||
      apiOrigin.hash ||
      !apiOrigin.port ||
      !['127.0.0.1', '[::1]'].includes(apiOrigin.hostname) ||
      apiOrigin.origin !== this.#origin
    ) {
      return null
    }
    return {
      instance_id: endpoint.instance_id,
      profile_id: endpoint.profile_id,
      api_origin: endpoint.api_origin,
    }
  }

  #failChannel(channel: TicketChannel, error: Error, kill: boolean): void {
    if (channel.closed) return
    channel.closed = true
    if (channel.helloTimer) {
      clearTimeout(channel.helloTimer)
      channel.helloTimer = undefined
    }
    for (const pending of channel.pending.values()) {
      clearTimeout(pending.timer)
      pending.reject(error)
    }
    channel.pending.clear()
    if (channel.rejectReady) {
      channel.rejectReady(error)
      channel.rejectReady = undefined
      channel.resolveReady = undefined
    }
    this.#channels.delete(channel)
    if (this.#channel === channel) this.#channel = null
    if (kill) {
      try {
        channel.child.stdin.end()
      } catch {
        // ignore
      }
      try {
        channel.child.kill()
      } catch {
        // ignore
      }
      const timer = setTimeout(() => {
        if (channel.child.exitCode === null && channel.child.signalCode === null) {
          try {
            channel.child.kill('SIGKILL')
          } catch {
            // ignore
          }
        }
      }, 200)
      timer.unref?.()
    }
  }

  async #mintNativeTicket(profileName: string | null | undefined): Promise<string> {
    const profile = ticketProfileFor(profileName)
    const channel = await this.#getTicketChannel()
    if (this.#closed) throw closedError()
    if (channel.closed) {
      throw new HistoryError('TICKET_FAILED', 'Gateway ticket channel closed')
    }

    return new Promise<string>((resolve, reject) => {
      const id = channel.nextId++
      const timer = setTimeout(() => {
        const pending = channel.pending.get(id)
        if (!pending) return
        channel.pending.delete(id)
        pending.reject(new HistoryError('TIMEOUT', 'Gateway ticket request timed out'))
      }, this.#ticketTimeoutMs)
      channel.pending.set(id, {
        resolve: (ticket) => {
          clearTimeout(timer)
          resolve(ticket)
        },
        reject: (error) => {
          clearTimeout(timer)
          reject(error)
        },
        timer,
      })
      const line = `${JSON.stringify({
        id,
        purpose: 'native-http',
        ...(profile ? { profile } : {}),
      })}\n`
      try {
        channel.child.stdin.write(line, (error) => {
          if (!error) return
          const pending = channel.pending.get(id)
          if (!pending) return
          channel.pending.delete(id)
          clearTimeout(pending.timer)
          pending.reject(new HistoryError('TICKET_FAILED', 'Gateway ticket request failed'))
        })
      } catch {
        const pending = channel.pending.get(id)
        if (pending) {
          channel.pending.delete(id)
          clearTimeout(pending.timer)
          pending.reject(new HistoryError('TICKET_FAILED', 'Gateway ticket request failed'))
        }
      }
    })
  }

  close(): void {
    if (this.#closed) return
    this.#closed = true
    this.#closeController.abort()
    for (const channel of [...this.#channels]) {
      this.#failChannel(channel, closedError(), true)
    }
    this.#channel = null
    this.#channelStarting = null
    for (const { id, profile } of this.#tails.values()) clearTranscriptTail(id, this.#owner(profile))
    this.#tails.clear()
  }
}
