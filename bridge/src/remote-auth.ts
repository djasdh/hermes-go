// 远端 Webapp 的会话 Cookie 适配：Flutter 完成用户名密码登录后把 Cookie 交给
// Bridge；Bridge 每次连接/重连用它在同源 POST /api/auth/ws-ticket 换取一次性
// WS 票据，并把同一份可更新的 Cookie 用于 DesktopHistory/Live REST。
import { isIP } from 'node:net'

export const GATEWAY_PROTOCOL = 'hermes-gateway-v1'
export const GATEWAY_TICKET_PROTOCOL_PREFIX = 'hermes-gateway-ticket.'
const WS_PATH_SUFFIX = '/api/ws'
const TICKET_PATH_SUFFIX = '/api/auth/ws-ticket'
const HEADER_CONTROL_RE = /[\x00-\x1f\x7f]/
const COOKIE_NAME_RE = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/
const TOKEN_RE = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/

export type RemoteAuthErrorCode =
  | 'INVALID_PARAMS'
  | 'TICKET_FAILED'
  | 'TICKET_TIMEOUT'
  | 'TICKET_REDIRECT'
  | 'TICKET_HTTP_ERROR'
  | 'TICKET_INVALID_RESPONSE'

export class RemoteAuthError extends Error {
  readonly code: RemoteAuthErrorCode

  constructor(code: RemoteAuthErrorCode, message: string) {
    super(message)
    this.name = 'RemoteAuthError'
    this.code = code
  }
}

export interface RemoteGatewayTarget {
  /** 规范化的无 query WebSocket URL。 */
  url: string
  /** http(s) 同源 origin，没有 path/query。 */
  origin: string
  /** /api/ws 之前的路径前缀；无前缀为空串。 */
  basePath: string
  /** 对应的 http(s) 票据端点。 */
  ticketUrl: URL
  secure: boolean
}

export interface RemoteCookieSessionOptions {
  url: string
  cookie: string
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/** 校验并规范化 Cookie 请求头值；不记录原始值到错误。 */
export function validateCookieHeader(raw: unknown): string {
  if (typeof raw !== 'string') {
    throw new RemoteAuthError('INVALID_PARAMS', 'cookie must be a non-empty string')
  }
  if (HEADER_CONTROL_RE.test(raw)) {
    throw new RemoteAuthError('INVALID_PARAMS', 'cookie contains invalid control characters')
  }
  const cookie = raw.trim()
  if (!cookie) {
    throw new RemoteAuthError('INVALID_PARAMS', 'cookie must be a non-empty string')
  }
  return cookie
}

/** 解析规范的 ws(s)://host/prefix/api/ws（无 query/fragment）目标。 */
export function parseRemoteCookieUrl(raw: unknown): RemoteGatewayTarget {
  if (typeof raw !== 'string' || !raw.trim()) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must be a non-empty string')
  }
  const input = raw.trim()
  if (input.includes('?') || input.includes('#')) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must not contain a query or fragment')
  }

  let url: URL
  try {
    url = new URL(input)
  } catch {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must be a valid URL')
  }
  if (url.protocol !== 'ws:' && url.protocol !== 'wss:') {
    throw new RemoteAuthError('INVALID_PARAMS', 'cookie mode requires a ws or wss gateway URL')
  }
  if (!url.hostname || url.username || url.password) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must be a gateway URL without credentials')
  }
  if (url.search || url.hash) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must not contain a query or fragment')
  }
  if (!url.pathname.endsWith(WS_PATH_SUFFIX)) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url must end with /api/ws')
  }

  const basePath = url.pathname.slice(0, -WS_PATH_SUFFIX.length)
  if (basePath && !basePath.startsWith('/')) {
    throw new RemoteAuthError('INVALID_PARAMS', 'url path prefix is invalid')
  }

  const scheme = url.protocol === 'wss:' ? 'https:' : 'http:'
  const origin = new URL(`${scheme}//${url.host}`).origin
  const ticketUrl = new URL(`${basePath}${TICKET_PATH_SUFFIX}`, `${origin}/`)
  if (ticketUrl.origin !== origin || ticketUrl.pathname !== `${basePath}${TICKET_PATH_SUFFIX}`) {
    throw new RemoteAuthError('INVALID_PARAMS', 'gateway ticket URL left the gateway origin')
  }

  return {
    url: url.href,
    origin,
    basePath,
    ticketUrl,
    secure: url.protocol === 'wss:',
  }
}

/** 返回每次连接使用的唯一票据子协议集合。 */
export function gatewayTicketProtocols(ticket: string): string[] {
  if (typeof ticket !== 'string' || !TOKEN_RE.test(ticket)) {
    throw new RemoteAuthError('TICKET_INVALID_RESPONSE', 'Gateway did not return a valid WebSocket ticket')
  }
  return [GATEWAY_PROTOCOL, `${GATEWAY_TICKET_PROTOCOL_PREFIX}${ticket}`]
}

function parseCookieEntries(cookie: string): Map<string, string | null> {
  const entries = new Map<string, string | null>()
  for (const part of cookie.split(';')) {
    const piece = part.trim()
    if (!piece) continue
    const equals = piece.indexOf('=')
    if (equals < 0) {
      // 非标准/无等号 Cookie 片段保留原样，更新其他 Cookie 时不能悄悄丢失。
      entries.set(piece, null)
      continue
    }
    const name = piece.slice(0, equals).trim()
    if (!name) continue
    entries.set(name, piece.slice(equals + 1).trim())
  }
  return entries
}

function serializeCookieEntries(entries: Map<string, string | null>): string {
  const parts: string[] = []
  for (const [name, value] of entries) {
    parts.push(value === null ? name : `${name}=${value}`)
  }
  return parts.join('; ')
}

function setCookieHeaders(headers: Headers): string[] {
  const candidate = headers as Headers & { getSetCookie?: () => string[] }
  if (typeof candidate.getSetCookie === 'function') return candidate.getSetCookie()
  const raw = headers.get('set-cookie')
  return raw ? [raw] : []
}

function hostMatchesDomain(hostname: string, domain: string): boolean {
  const host = hostname.toLowerCase().replace(/^\[|\]$/g, '')
  const target = domain.toLowerCase().replace(/^\./, '')
  if (!target) return false
  if (host === target) return true
  if (isIP(host) !== 0) return false
  return host.endsWith(`.${target}`)
}

async function discardBody(response: Response): Promise<void> {
  try {
    await response.body?.cancel()
  } catch {
    // best effort
  }
}

/**
 * 一个远端连接的 Cookie 会话。只向构造时的同源 origin 发请求；读取响应
 * Set-Cookie 并更新内存 Cookie，后续 REST/重连票据请求复用新值。
 */
export class RemoteCookieSession {
  readonly target: RemoteGatewayTarget
  readonly #hostname: string
  #cookies: Map<string, string | null>

  constructor(options: RemoteCookieSessionOptions) {
    if (!isRecord(options)) {
      throw new RemoteAuthError('INVALID_PARAMS', 'options must be an object')
    }
    this.target = parseRemoteCookieUrl(options.url)
    this.#hostname = new URL(this.target.url).hostname.toLowerCase()
    this.#cookies = parseCookieEntries(validateCookieHeader(options.cookie))
  }

  get cookie(): string {
    return serializeCookieEntries(this.#cookies)
  }

  get origin(): string {
    return this.target.origin
  }

  /** 显式替换整个 Cookie（连接/登录更新时使用）。 */
  updateCookie(raw: unknown): void {
    this.#cookies = parseCookieEntries(validateCookieHeader(raw))
  }

  /** 当前 REST/票据请求所需的同源请求头。 */
  requestHeaders(extra: Record<string, string> = {}): Record<string, string> {
    const headers: Record<string, string> = { Origin: this.target.origin, ...extra }
    const cookie = this.cookie
    if (cookie) headers.Cookie = cookie
    return headers
  }

  /** 仅接受同源响应中的 Set-Cookie，避免跨主机或重定向污染 Cookie。 */
  applyResponse(response: Response): void {
    if (response.url) {
      try {
        if (new URL(response.url).origin !== this.target.origin) return
      } catch {
        return
      }
    }
    this.applyResponseHeaders(response.headers)
  }

  applyResponseHeaders(headers: Headers): void {
    for (const raw of setCookieHeaders(headers)) this.#applySetCookie(raw)
  }

  #applySetCookie(raw: string): void {
    const parts = raw.split(';')
    const pair = parts[0]?.trim()
    if (!pair) return
    const equals = pair.indexOf('=')
    if (equals <= 0) return
    const name = pair.slice(0, equals).trim()
    const value = pair.slice(equals + 1).trim()
    if (!COOKIE_NAME_RE.test(name) || HEADER_CONTROL_RE.test(value)) return

    let deleteCookie = false
    let ignoreCookie = false
    for (const part of parts.slice(1)) {
      const attribute = part.trim()
      if (!attribute) continue
      const attrEquals = attribute.indexOf('=')
      const key = (attrEquals < 0 ? attribute : attribute.slice(0, attrEquals)).trim().toLowerCase()
      const attrValue = attrEquals < 0 ? '' : attribute.slice(attrEquals + 1).trim()
      if (key === 'max-age') {
        if (/^-?\d+$/.test(attrValue) && Number(attrValue) <= 0) deleteCookie = true
      } else if (key === 'expires') {
        const expiresAt = Date.parse(attrValue)
        if (Number.isFinite(expiresAt) && expiresAt <= Date.now()) deleteCookie = true
      } else if (key === 'domain') {
        if (!attrValue || !hostMatchesDomain(this.#hostname, attrValue)) ignoreCookie = true
      } else if (key === 'secure') {
        if (!this.target.secure) ignoreCookie = true
      }
    }

    if (ignoreCookie) return
    if (deleteCookie) {
      this.#cookies.delete(name)
      return
    }
    this.#cookies.set(name, value)
  }

  /** POST 同源 /api/auth/ws-ticket，严格禁止重定向并验证 JSON.ticket。 */
  async mintWsTicket(timeoutMs: number): Promise<string> {
    const timeout = typeof timeoutMs === 'number' && Number.isFinite(timeoutMs) && timeoutMs > 0
      ? Math.max(1, Math.floor(timeoutMs))
      : 30_000
    const controller = new AbortController()
    let timedOut = false
    const timer = setTimeout(() => {
      timedOut = true
      controller.abort()
    }, timeout)

    try {
      let response: Response
      try {
        response = await fetch(this.target.ticketUrl, {
          method: 'POST',
          headers: this.requestHeaders({
            Accept: 'application/json',
            'Content-Type': 'application/json',
          }),
          body: '{}',
          redirect: 'manual',
          signal: controller.signal,
        })
      } catch {
        if (timedOut) {
          throw new RemoteAuthError('TICKET_TIMEOUT', `Gateway ticket request timed out after ${timeout}ms`)
        }
        throw new RemoteAuthError('TICKET_FAILED', 'Could not request gateway WebSocket ticket')
      }

      this.applyResponse(response)

      if (response.status >= 300 && response.status < 400) {
        await discardBody(response)
        throw new RemoteAuthError('TICKET_REDIRECT', 'Gateway ticket request was redirected')
      }
      if (response.status < 200 || response.status >= 300) {
        const status = response.status
        await discardBody(response)
        throw new RemoteAuthError('TICKET_HTTP_ERROR', `Gateway ticket request failed (HTTP ${status})`)
      }

      let text: string
      try {
        text = await response.text()
      } catch {
        if (timedOut) {
          throw new RemoteAuthError('TICKET_TIMEOUT', `Gateway ticket request timed out after ${timeout}ms`)
        }
        throw new RemoteAuthError('TICKET_FAILED', 'Could not read gateway ticket response')
      }

      let payload: unknown
      try {
        payload = JSON.parse(text) as unknown
      } catch {
        throw new RemoteAuthError('TICKET_INVALID_RESPONSE', 'Gateway ticket response was not valid JSON')
      }
      if (!isRecord(payload) || typeof payload.ticket !== 'string' || !TOKEN_RE.test(payload.ticket)) {
        throw new RemoteAuthError('TICKET_INVALID_RESPONSE', 'Gateway did not return a valid WebSocket ticket')
      }
      return payload.ticket
    } finally {
      clearTimeout(timer)
    }
  }
}
