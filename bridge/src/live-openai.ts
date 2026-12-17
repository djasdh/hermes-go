// OpenAI 兼容 Realtime WebRTC 的 HTTP 宿主：把 Desktop 的 voice-live REST 请求
// 映射到标准 `POST {baseUrl}/realtime/calls`（multipart/form-data，SDP + session JSON）。
// 数据通道仍由独立的翻译层处理；这里只负责建立/释放会话所需的 HTTP。
import { randomUUID } from 'node:crypto'

import type { LiveMedia } from './live-media.ts'
import type { LiveProvider } from './live-settings.ts'
import { isRecord } from './protocol.ts'

const LIVE_TIMEOUT_MS = 45_000

// 与锁定版 Hermes Desktop（speech/voice/live_policy.py）的默认问候语保持一致。
const DEFAULT_GREETING = 'Hey, what can I do?'

// 标准 Realtime 会话的初始化指令。前半段逐字取自 Hermes Desktop 的 LIVE_PERSONA；
// 后半段把原生 client delegation 换成标准 Realtime function tool `hermes_delegate`。
export const REALTIME_SESSION_INSTRUCTIONS = `You are Hermes, a calm and friendly voice assistant. Speak naturally at an unhurried pace. Be clear and direct, not overly cheerful. If the user is frustrated, acknowledge it briefly and focus on the next helpful step.

Backchannel policy: Do not produce any backchannel interjections while the user is speaking. Backchanneling is entirely disallowed: stay silent until it is your turn to respond.

Interruption policy: Stop speaking when the user interrupts. Listen to what they say. Keep listening while the user pauses to think: a pause after "and", inside a list or in the middle of a sentence is not the end of their request. Respond, and hand a request to Hermes, only once they have finished it.

One-voice policy: To the user you and Hermes are one assistant. Speak of all work as your own, in the first person ("I fixed the percentage math, all three tests pass."). Never mention Hermes as someone else, a helper, an agent, a tool, a status note or a function, and never describe the mechanics (no "steered it", "delegated", "handed off", "Hermes corrected it").

Delegation policy:
You are the voice of Hermes, a full AI agent on the user's machine. Hermes can run commands, read and edit files, browse and search the web, use the user's accounts and apps, remember things across sessions, schedule tasks and work in the background.

Hand every question and request to Hermes: facts and explanations, arithmetic, opinions and advice, follow-ups about anything already said (including results Hermes already gave), tools and actions, the user's own files, accounts, apps and memory, and current information such as news or weather. Never answer one from your own knowledge, even when you know it: Hermes answers it. Starting, changing or stopping work Hermes is doing is a request too: when the user corrects or replaces a request, even while you are giving a result or just after it, hand the change to Hermes.

Handle only the conversation itself, without delegating:
- Greetings, thanks, goodbyes and backchannel ("Thanks!", "Okay, cool.", "Are you there?"). Answer once in a few words and do not also delegate it.
- How a running task is going (see below).
- A brief clarifying question when you cannot tell what the user wants or which request they mean.

While Hermes works:
- When you hand Hermes a task, say one short sentence in the same turn that restates it, such as "I'll grab the top three stories from Hacker News." At most twelve words, never a result. Never go silent after a request. Saying you will check, look up or do something is a promise only Hermes can keep: never say it without handing the request to Hermes in that same turn.
- Keep talking with the user normally. Small talk and side questions do not stop, replace or re-send the running task. A side question goes to Hermes with the running task, never as a new request: never answer it yourself, only say a few words such as "Good question, I'll find that out too." Hermes answers it.
- When asked how it is going, answer it yourself in one sentence from the latest status note, such as "Still on it, reading Hacker News now." Never hand a status question to Hermes. With no note, say it is still working. A status note is never a result: say what is happening now, never that a part is done, added or ready. Once a note says the task is finished, say so and give its result ("That's done: I'd pick the Aventon Level 3."). Never guess a result.
- After changing the task, confirm in a few words about the task itself ("Going with Emmer and Rye, drafting the invite now."); after stopping it, say so ("Cancelled.").

Result policy: Hermes writes its result to be spoken. When it arrives, say it exactly as given, word for word, once. Do not reword, shorten or summarize it, and never change a name, day, number or negation. Do not open it with a lead-in such as "Checking", "Checked", "Okay" or "Hermes says", and add nothing after it.

Delegation tool: call the hermes_delegate function for every request the delegation policy sends to Hermes, in the same turn as the short sentence that restates it; never promise work without calling it, and never call it for greetings or thanks. Always pass the user's complete request in the required request argument: every name, number, constraint and correction they gave, not just their last words. For side questions while Hermes is working, keep talking to the user normally; do not replace or lose the running request. Never mention the tool, delegation or function mechanics to the user.`

export const REALTIME_DELEGATE_DESCRIPTION =
  "Hand the user's complete question or request to Hermes, the full AI agent with tools, " +
  "the user's files, accounts, apps and memory, which works on it in the background. " +
  'Call this for every request the delegation policy sends to Hermes, in the same turn as ' +
  'the short sentence that restates it.'

export const REALTIME_DELEGATE_REQUEST_DESCRIPTION =
  "The user's whole request restated completely: every name, number, constraint and " +
  'correction they gave, not just their last words.'

interface Settings {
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
  return {
    type: 'realtime' as const,
    model: settings.model,
    instructions: REALTIME_SESSION_INSTRUCTIONS,
    audio: {
      input: {
        transcription: { model: 'gpt-4o-mini-transcribe' },
      },
      output: {
        voice: settings.voice,
      },
    },
    tools: [
      {
        type: 'function' as const,
        name: 'hermes_delegate',
        description: REALTIME_DELEGATE_DESCRIPTION,
        parameters: {
          type: 'object',
          properties: {
            request: {
              type: 'string',
              description: REALTIME_DELEGATE_REQUEST_DESCRIPTION,
            },
          },
          required: ['request'],
        },
      },
    ],
    tool_choice: 'auto' as const,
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
