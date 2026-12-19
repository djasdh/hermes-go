// OpenAI 兼容 Realtime WebRTC 的 HTTP 宿主：把 Desktop 的 voice-live REST 请求
// 映射到标准 `POST {baseUrl}/realtime/calls`（multipart/form-data，SDP + session JSON）。
// 数据通道仍由独立的翻译层处理；这里只负责建立/释放会话所需的 HTTP。
import { randomUUID } from 'node:crypto'

import { livePolicy, type LivePolicy } from './live/policy.ts'
import type { LiveMedia } from './live-media.ts'
import type { LiveProvider } from './live-settings.ts'
import { isRecord } from './protocol.ts'

const LIVE_TIMEOUT_MS = 45_000

// 与锁定版 Hermes Desktop（speech/voice/live_policy.py）的默认问候语保持一致。
const DEFAULT_GREETING = 'Hey, what can I do?'

interface Settings {
  policy?: LivePolicy
  provider: LiveProvider
  baseUrl: string
  apiKey: string
  model: string
  voice: string
}

interface RequestInitLike {
  method: string
  headers: Record<string, string>
  body?: string
}

interface HttpResult {
  response: Response
  text: string
}

function abortError(): Error {
  const error = new Error('Live 请求已取消')
  error.name = 'AbortError'
  return error
}

function checkAborted(signal: AbortSignal): void {
  if (signal.aborted) throw abortError()
}

function ensureCrlfEnding(sdp: string): string {
  if (sdp.endsWith('\r\n')) return sdp
  if (sdp.endsWith('\n')) return `${sdp.slice(0, -1)}\r\n`
  if (sdp.endsWith('\r')) return `${sdp}\n`
  return `${sdp}\r\n`
}

function endpointUrl(baseUrl: string, suffix: string): URL {
  const url = new URL(baseUrl)
  const prefix = url.pathname.replace(/\/+$/, '')
  url.pathname = `${prefix}${suffix}`
  url.search = ''
  url.hash = ''
  return url
}

function callIdFromLocation(location: string | null): string | null {
  if (!location) return null
  try {
    const pathname = new URL(location, 'http://live.invalid').pathname
    const segment = pathname.split('/').filter(Boolean).at(-1)
    return segment ? decodeURIComponent(segment) : null
  } catch {
    return null
  }
}

export function realtimeTarget(settings: Pick<Settings, 'provider' | 'model' | 'voice'>) {
  return {
    dialect: settings.provider === 'aliyun' ? 'aliyun' as const : 'openai' as const,
    model: settings.model,
    voice: settings.voice,
  }
}

function sessionConfig(settings: Settings) {
  const policy = settings.policy ?? livePolicy()
  return {
    type: 'realtime' as const,
    model: settings.model,
    instructions: policy.instructions,
    audio: {
      input: {
        transcription: { model: 'gpt-4o-mini-transcribe' },
      },
      output: {
        voice: settings.voice,
      },
    },
    ...(policy.tools.length && { tools: policy.tools.map(tool => ({ type: 'function', ...tool })), tool_choice: 'auto' as const }),
  }
}

function encodeMultipart(boundary: string, sdp: string, session: unknown): string {
  const sessionJson = JSON.stringify(session)
  return [
    `--${boundary}\r\n`,
    'Content-Disposition: form-data; name="sdp"\r\n',
    'Content-Type: application/sdp\r\n\r\n',
    sdp,
    `\r\n--${boundary}\r\n`,
    'Content-Disposition: form-data; name="session"\r\n',
    'Content-Type: application/json\r\n\r\n',
    sessionJson,
    `\r\n--${boundary}--\r\n`,
  ].join('')
}

function scrubSecret(text: string, apiKey: string): string {
  let out = text
  if (apiKey) {
    out = out.split(apiKey).join('[REDACTED]')
    const encoded = encodeURIComponent(apiKey)
    if (encoded !== apiKey) out = out.split(encoded).join('[REDACTED]')
  }
  return out.replace(/\s+/g, ' ').trim().slice(0, 500)
}

function upstreamDetail(text: string): string {
  const trimmed = text.trim()
  if (!trimmed) return ''
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (isRecord(parsed)) {
      const error = parsed.error
      if (isRecord(error) && typeof error.message === 'string') return error.message
      if (typeof error === 'string') return error
      if (typeof parsed.message === 'string') return parsed.message
      const detail = parsed.detail
      if (typeof detail === 'string') return detail
      if (isRecord(detail) && typeof detail.message === 'string') return detail.message
    }
  } catch {
    // 非 JSON 错误体直接保留为一段已脱敏的文本。
  }
  return trimmed
}

function responseError(status: number, text: string, apiKey: string): Error {
  const detail = scrubSecret(upstreamDetail(text), apiKey)
  return new Error(`Live 服务请求失败 (HTTP ${status})${detail ? `: ${detail}` : ''}`)
}

async function sendRequest(
  url: URL,
  init: RequestInitLike,
  signal: AbortSignal,
  apiKey: string,
): Promise<HttpResult> {
  checkAborted(signal)

  const controller = new AbortController()
  let timedOut = false
  const onAbort = () => controller.abort()
  signal.addEventListener('abort', onAbort, { once: true })
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, LIVE_TIMEOUT_MS)
  timer.unref?.()

  try {
    let response: Response
    try {
      response = await fetch(url, {
        method: init.method,
        headers: init.headers,
        body: init.body,
        redirect: 'manual',
        signal: controller.signal,
      })
    } catch (error) {
      if (signal.aborted) throw abortError()
      if (timedOut) throw new Error('Live 连接超时')
      throw new Error('无法连接 Live 服务')
    }

    if (response.status >= 300 && response.status < 400) {
      try {
        await response.body?.cancel()
      } catch {
        // 忽略取消响应体的错误，保持重定向拒绝结果。
      }
      throw new Error('Live 服务返回了重定向')
    }

    let text = ''
    try {
      text = await response.text()
    } catch (error) {
      if (signal.aborted) throw abortError()
      if (timedOut) throw new Error('Live 连接超时')
      throw new Error('无法读取 Live 服务响应')
    }

    return { response, text }
  } finally {
    clearTimeout(timer)
    signal.removeEventListener('abort', onAbort)
  }
}

function statusPayload(settings: Settings, dialect: 'openai' | 'aliyun') {
  const engine = {
    available: true,
    reason: null,
    source: dialect === 'aliyun' ? 'Aliyun Bailian API key' : 'OpenAI API key',
    model: settings.model,
    voice: settings.voice,
    auth: 'api_key',
    credentials: { subscription: false, api_key: true, nous: false },
  }
  return {
    ok: true,
    selected: 'gpt-live',
    mode: 'gpt-live',
    greeting: true,
    ...engine,
    engines: { 'gpt-live': { ...engine } },
  }
}

function validateEngine(body: Record<string, unknown>): void {
  if (body.engine !== undefined && body.engine !== 'gpt-live') {
    throw new Error('不支持的 Live 引擎')
  }
}

async function openSession(
  settings: Settings,
  body: unknown,
  signal: AbortSignal,
): Promise<unknown> {
  if (!isRecord(body)) throw new Error('Live 会话请求无效')
  validateEngine(body)

  const rawSdp = body.sdp
  if (typeof rawSdp !== 'string' || !rawSdp.trim()) {
    throw new Error('Live 会话缺少 SDP offer')
  }

  const offer = ensureCrlfEnding(rawSdp)
  const boundary = `----hermes-live-${randomUUID()}`
  const payload = encodeMultipart(boundary, offer, sessionConfig(settings))
  const { response, text } = await sendRequest(
    endpointUrl(settings.baseUrl, '/realtime/calls'),
    {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${settings.apiKey}`,
        Accept: 'application/sdp',
        'Content-Type': `multipart/form-data; boundary=${boundary}`,
      },
      body: payload,
    },
    signal,
    settings.apiKey,
  )

  if (response.status < 200 || response.status >= 300) {
    throw responseError(response.status, text, settings.apiKey)
  }
  if (!text.trimStart().startsWith('v=0')) {
    throw new Error('Live 服务未返回有效的 SDP')
  }

  const callId = callIdFromLocation(response.headers.get('location'))
  return {
    ok: true,
    engine: 'gpt-live',
    session: { id: callId },
    transport: {
      type: 'webrtc',
      sdp: ensureCrlfEnding(text),
    },
    greeting: DEFAULT_GREETING,
    ...(callId ? { release_id: callId } : {}),
  }
}

/** 阿里云百炼的 Realtime WebRTC 使用原始 SDP，模型通过查询参数指定。 */
async function openAliyunSession(
  settings: Settings,
  body: unknown,
  signal: AbortSignal,
): Promise<unknown> {
  if (!isRecord(body)) throw new Error('Live 会话请求无效')
  validateEngine(body)

  const rawSdp = body.sdp
  if (typeof rawSdp !== 'string' || !rawSdp.trim()) {
    throw new Error('Live 会话缺少 SDP offer')
  }

  const url = new URL('/api/v1/webrtc/realtime', new URL(settings.baseUrl).origin)
  url.searchParams.set('model', settings.model)
  const headers: Record<string, string> = {
    Accept: 'application/sdp',
    'Content-Type': 'application/sdp',
  }
  if (settings.apiKey) headers.Authorization = `Bearer ${settings.apiKey}`
  const { response, text } = await sendRequest(
    url,
    { method: 'POST', headers, body: ensureCrlfEnding(rawSdp) },
    signal,
    settings.apiKey,
  )

  if (response.status < 200 || response.status >= 300) {
    throw responseError(response.status, text, settings.apiKey)
  }
  if (!text.trimStart().startsWith('v=0')) {
    throw new Error('Live 服务未返回有效的 SDP')
  }

  return {
    ok: true,
    engine: 'gpt-live',
    session: {},
    transport: {
      type: 'webrtc',
      sdp: ensureCrlfEnding(text),
    },
    greeting: DEFAULT_GREETING,
  }
}

async function releaseSession(
  settings: Settings,
  body: unknown,
  signal: AbortSignal,
): Promise<unknown> {
  if (body !== undefined && !isRecord(body)) throw new Error('Live 释放请求无效')
  const record = isRecord(body) ? body : {}
  validateEngine(record)

  const releaseId = typeof record.release_id === 'string' ? record.release_id.trim() : ''
  if (!releaseId) return { ok: true, outcome: 'unknown', usage: null }

  const { response, text } = await sendRequest(
    endpointUrl(settings.baseUrl, `/realtime/calls/${encodeURIComponent(releaseId)}/hangup`),
    {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${settings.apiKey}`,
        Accept: '*/*',
      },
    },
    signal,
    settings.apiKey,
  )

  if (response.status < 200 || response.status >= 300) {
    throw responseError(response.status, text, settings.apiKey)
  }
  return { ok: true, outcome: 'confirmed', usage: null }
}

/**
 * 构造 DesktopLive 使用的 LiveMedia.http：状态/建连/挂断都直接对上游 Realtime
 * 接口完成，apiKey 只留在 Node 内存请求头中，不进入事件、日志或错误文本。
 */
export function openAIRealtimeHttp(
  settings: Settings,
  signal: AbortSignal,
): LiveMedia['http'] {
  const target = realtimeTarget(settings)
  const captured: Settings = {
    policy: settings.policy,
    provider: settings.provider,
    baseUrl: settings.baseUrl,
    apiKey: settings.apiKey,
    model: target.model,
    voice: target.voice,
  }

  return async (path, body) => {
    checkAborted(signal)
    switch (path) {
      case '/api/audio/voice-live/status':
        return statusPayload(captured, target.dialect)
      case '/api/audio/voice-live/session':
        return target.dialect === 'aliyun'
          ? openAliyunSession(captured, body, signal)
          : openSession(captured, body, signal)
      case '/api/audio/voice-live/release':
        return target.dialect === 'aliyun'
          ? { ok: true, outcome: 'client_closed', usage: null }
          : releaseSession(captured, body, signal)
      default:
        throw new Error('未知的 Live 请求')
    }
  }
}
