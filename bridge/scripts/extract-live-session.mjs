#!/usr/bin/env node
// 从锁定的 Hermes Desktop 446e305fe5508432c6980f06e43d92dab74d0ba0 提取 GPT-Live
// 官方会话及其纯逻辑依赖（wire / commentary / utterance / talk-over / PCM）。
// 用法：node bridge/scripts/extract-live-session.mjs /绝对路径/apps/desktop
//
// 原始字节先按 SHA-256 校验，再写入 third_party/hermes-desktop/src/（保留上游目录结构）。
// wire / commentary / PCM 原样保留；utterance-hold / talk-over 只改写模块说明符并把
// window 计时器还原为 Node 全局计时器；voice-live.ts 仅把浏览器媒体与 HTTP 原语
// 替换为 bridge/src/live-media.ts 的注入接口，其余业务函数体保持原样。
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const targetRoot = path.join(repoRoot, 'third_party/hermes-desktop')
const srcOutRoot = path.join(targetRoot, 'src')

const FILES = {
  'lib/voice-live.ts': '1f3fa4931eacea526af5b4dc7b19fb503b8a5967721252343f93f72b318d86ec',
  'lib/voice-live-wire.ts': 'a65229a64141ba143ebd2b8ae1eaadc88144a7b159d8ea0d52623c8c5e38d05f',
  'lib/voice-live-commentary.ts': '1622a48b1bcd530c8f29ca32deb11f9db2e50753edfecede3a8c77bcf91a6543',
  'lib/voice-live-utterance-hold.ts': 'c4f7d20b6821cd7a1159b91f7ed082bf33e9dc72995e55f53673d2844ffb417c',
  'lib/voice-talk-over.ts': '692a7883fe2ef32697618c4d8f47e5314b90eff24f46356d65d3abf444f3e167',
  'lib/live-pcm.ts': 'f9230ebb6e4b9552d0d97aa145642535d191074f3a0722322547e600fc1e316b'
}

const args = process.argv.slice(2)
if (args.length !== 1) {
  throw new Error('用法：node bridge/scripts/extract-live-session.mjs <绝对路径 apps/desktop>')
}
if (!path.isAbsolute(args[0])) throw new Error('apps/desktop 路径必须是绝对路径')
const desktopRoot = path.resolve(args[0])
const upstreamRoot = path.join(desktopRoot, 'src')
if (!existsSync(upstreamRoot) || !statSync(upstreamRoot).isDirectory()) {
  throw new Error(`找不到上游源码目录：${upstreamRoot}`)
}

function outputPath(rel) {
  return path.join(srcOutRoot, rel)
}

function relativeTo(outRel, targetAbs) {
  let rel = path.relative(path.dirname(outputPath(outRel)), targetAbs).split(path.sep).join('/')
  if (!rel.startsWith('.')) rel = './' + rel
  return rel
}

function rewriteSpecifiers(outRel, text) {
  return text.replace(
    /((?:\bfrom|\bimport)\s*)(['"])([^'"]+)\2/g,
    (match, lead, quote, spec) => {
      const mapped = spec.startsWith('@/')
        ? spec.slice(2)
        : spec.startsWith('.')
          ? path.posix.normalize(path.posix.join(path.posix.dirname(outRel), spec))
          : null
      if (mapped === null) return match
      const target = mapped.endsWith('.ts') ? mapped : `${mapped}.ts`
      return `${lead}${quote}${relativeTo(outRel, outputPath(target))}${quote}`
    }
  )
}

function header(rel, sha, note) {
  return `// @ts-nocheck\n// MIT · NousResearch/hermes-agent · apps/desktop/${rel} · SHA-256 ${sha}${note ? `\n// ${note}` : ''}\n`
}

function readVerified(rel, expected) {
  const upstream = path.join(upstreamRoot, rel)
  if (!existsSync(upstream)) throw new Error(`上游文件缺失：${rel}`)
  const raw = readFileSync(upstream)
  const digest = createHash('sha256').update(raw).digest('hex')
  if (digest !== expected) {
    throw new Error(`SHA-256 不一致：${rel}\n期望 ${expected}\n实际 ${digest}`)
  }
  return raw.toString('utf8')
}

function replaceOnce(text, before, after, label) {
  const count = text.split(before).length - 1
  if (count !== 1) throw new Error(`适配点已变化：${label}（命中 ${count} 次）`)
  return text.replace(before, after)
}

function replaceRange(text, startMarker, endMarker, replacement, label) {
  const start = text.indexOf(startMarker)
  const end = text.indexOf(endMarker, start)
  if (start < 0 || end <= start) throw new Error(`适配区间不存在：${label}`)
  if (text.indexOf(startMarker, start + 1) >= 0) throw new Error(`适配起点不唯一：${label}`)
  return text.slice(0, start) + replacement + text.slice(end)
}

function nodeTimers(text) {
  return text.replace(/\bwindow\.(setTimeout|clearTimeout|setInterval|clearInterval)\b/g, '$1')
}

const sources = Object.fromEntries(
  Object.entries(FILES).map(([rel, sha]) => [rel, readVerified(rel, sha)])
)

// --- 依赖模块：只做最小的 Node 适配 -----------------------------------------

// wire / commentary / live-pcm 完全不依赖浏览器或界面。
for (const rel of ['lib/voice-live-wire.ts', 'lib/voice-live-commentary.ts', 'lib/live-pcm.ts']) {
  const out = outputPath(rel)
  mkdirSync(path.dirname(out), { recursive: true })
  writeFileSync(out, header(rel, FILES[rel]) + sources[rel])
}

// 话语归属与委托保持：只改说明符并移除 window 前缀。
{
  const rel = 'lib/voice-live-utterance-hold.ts'
  const body = nodeTimers(rewriteSpecifiers(rel, sources[rel]))
  writeFileSync(outputPath(rel), header(rel, FILES[rel]) + body)
}

// talk-over 的 TalkOverHold 与回声路由保持原样；浏览器采集函数保留供宿主同源复用。
{
  const rel = 'lib/voice-talk-over.ts'
  const body = rewriteSpecifiers(rel, sources[rel])
  writeFileSync(outputPath(rel), header(rel, FILES[rel]) + body)
}

// --- 官方 VoiceLiveSession --------------------------------------------------

let live = sources['lib/voice-live.ts']

live = replaceOnce(
  live,
  `import {
  capabilityScoped,
  hermesApiAs,
  type OwnerScope,
  type ProfileScope,
  profileScoped,
  type ResolvedOwner,
  resolveOwnerNow
} from '@/api/client'
import { hermesApi } from '@/hermes'
import { LiveCommentaryQueue } from '@/lib/voice-live-commentary'
import { LiveUtteranceHold } from '@/lib/voice-live-utterance-hold'
import { decodeServerEvent, encodeClientEvent, type LiveWireProtocol, parseWireProtocol } from '@/lib/voice-live-wire'
import { openTalkOverTap, TalkOverHold, type TalkOverTap } from '@/lib/voice-talk-over'`,
  `import {
  currentLiveMedia,
  type LiveMedia
} from '${relativeTo('lib/voice-live.ts', path.join(repoRoot, 'bridge/src/live-media.ts'))}'
import { LiveCommentaryQueue } from './voice-live-commentary.ts'
import { LiveUtteranceHold } from './voice-live-utterance-hold.ts'
import { decodeServerEvent, encodeClientEvent, type LiveWireProtocol, parseWireProtocol } from './voice-live-wire.ts'
import { TalkOverHold } from './voice-talk-over.ts'

/** 与官方 @/api/client 同形的宿主要求的类型：Node 宿主只保留构造签名，路由由 LiveMedia.http 承担。 */
export interface OwnerScope {
  connectionId?: null | string
  profile?: null | string
}

export interface ResolvedOwner {
  connectionId: null | string
  profile: null | string
}

export type ProfileScope =
  | undefined
  | null
  | string
  | { authHost?: true; connectionId?: null | string; profile?: null | string }`,
  'imports'
)

live = replaceOnce(
  live,
  `// How much conversation the backend receives per delegation.
const CONTEXT_WINDOW_MS = 5 * 60_000`,
  `// Local mic level (0..1) at which the user counts as talking over the playing voice.
const TALK_OVER_LEVEL = 0.015
// How much conversation the backend receives per delegation.
const CONTEXT_WINDOW_MS = 5 * 60_000`,
  'talk-over threshold'
)

live = replaceOnce(
  live,
  `/** The talked-to profile's status, or \`scope\`'s (a Settings page editing another agent). */
export async function fetchVoiceLiveStatus(scope?: ProfileScope): Promise<null | VoiceLiveStatus> {
  try {
    const response = await hermesApi<{ ok: boolean } & Record<string, unknown>>({
      ...(scope === undefined ? profileScoped() : capabilityScoped(scope)),
      path: '/api/audio/voice-live/status'
    })

    return response?.ok ? parseVoiceLiveStatus(response) : null
  } catch {
    // Older backend without the endpoint → chained.
    return null
  }
}`,
  `/** 状态探针保留导出；无界面宿主不主动查询状态，仅在调用方显式要求时走注入的媒体 HTTP。 */
export async function fetchVoiceLiveStatus(_scope?: ProfileScope): Promise<null | VoiceLiveStatus> {
  try {
    const response = await currentLiveMedia().http('/api/audio/voice-live/status') as
      | ({ ok: boolean } & Record<string, unknown>)
      | null

    return response?.ok ? parseVoiceLiveStatus(response) : null
  } catch {
    // Older backend without the endpoint → chained.
    return null
  }
}`,
  'fetchVoiceLiveStatus'
)

live = nodeTimers(live)

// 媒体协商由 LiveMedia.open 负责，Node 宿主不再保留浏览器 WebRTC 采集函数。
live = replaceRange(
  live,
  `async function waitForIceGathering(connection: RTCPeerConnection): Promise<void> {`,
  `export class VoiceLiveSession implements VoiceLiveTransport {`,
  ``,
  'waitForIceGathering'
)

live = replaceRange(
  live,
  `export class VoiceLiveSession implements VoiceLiveTransport {`,
  `  get connected(): boolean {`,
  `export class VoiceLiveSession implements VoiceLiveTransport {
  /** 兼容官方只读字段；Node 宿主真正的声音控制走 LiveMedia.silence / mute。 */
  readonly audio = {
    autoplay: true,
    muted: false,
    pause: () => undefined,
    play: async () => undefined,
    srcObject: null as unknown
  }
  /** 构造 VoiceLiveSession 时从 AsyncLocalStorage 固定下来的这一通媒体。 */
  private readonly media: LiveMedia
  /** 官方 owner 构造参数保留以兼容 Hook 调用；具体连接与 profile 路由由 LiveMedia.http 实现。 */
  private readonly owner: null | OwnerScope
  private readonly handlers: VoiceLiveHandlers
  private opened = false
  private channelOpen = false
  private closeTimer: null | number = null
  private finalized = false
  private started = false
  /** \`voice.greeting\` from the session response; said once on the first \`session.started\`. */
  private greeting = ''
  /** The call's data-channel dialect, named by the backend when it opened the call. */
  private wireProtocol: LiveWireProtocol = 'live'
  private eventCounter = 0
  private transcript: LiveTranscriptFragment[] = []
  private lastSpeaking = false
  private micMuted = false
  /** The voice muted in place (locally: GPT-Live's own cut still truncates its reply) the moment
   *  the user talks over it. Their words transcribed confirm it; it lifts once the remote track
   *  goes quiet, after TALK_OVER_CONFIRM_MS with no words (a cough), or at the latest 3 s after
   *  words GPT-Live kept talking through (a backchannel). */
  private readonly talkOver = new TalkOverHold(silenced => {
    // Hung up: the voice stays silent whatever the hold says.
    const muted = silenced || this.hangingUp
    this.audio.muted = muted
    this.media.silence(muted)
  })
  /** The user hung up: terminal for media. Set before any release starts; every unmute path and
   *  every late capture checks it. */
  private hangingUp = false
  /** The newest task note, held until the user next speaks (see \`think\`). */
  private heldNote: null | { delegationId: null | string; text: string } = null
  /** Utterance tracking and the delegation hold (\`voice-live-utterance-hold.ts\`). */
  private readonly utterances: LiveUtteranceHold
  /** What the voice says now is text it was handed to read (\`speak\`): from that hand-off until the
   *  user next speaks or the voice is asked for words of its own (\`progress\`). */
  private relaying = false
  /** Where on the call's clock the latest hand-off was made: user words that started before it
   *  were said before the voice began reading (their transcript lands late), so they end nothing. */
  private relayFromMs = 0
  /** How far the call's clock runs behind wall time, from the least-delayed event seen so far. */
  private clockLagMs: null | number = null
  /** Results wait here while the voice is still voicing the previous one (voice-live-commentary.ts). */
  private readonly commentary = new LiveCommentaryQueue(
    (delegationId, content) => {
      this.relaying = true
      this.relayFromMs = this.callClockNow()
      this.appendCommentary(delegationId, content)
    },
    () => this.utterances.pending
  )
  sessionId: null | string = null
  /** A call on Nous credits: the gateway session the backend ends at hang-up (\`release_id\` in the
   *  session answer; \`handleStarted\` replaces \`sessionId\` with the vendor's own id). Cleared once
   *  the release is asked for, so it is asked for once. */
  private releaseId: null | string = null
  /** The delegation currently being answered by Hermes; late results for an
   *  older id are dropped by the conversation hook. */
  activeDelegationId: null | string = null

  constructor(handlers: VoiceLiveHandlers, owner: null | OwnerScope = null) {
    this.handlers = handlers
    this.owner = owner
    this.media = currentLiveMedia()
    this.utterances = new LiveUtteranceHold({
      activeDelegationId: () => this.activeDelegationId,
      asideExpired: () => this.commentary.clear(),
      contextWindow: () => this.contextWindow(),
      delegationRecovered: id => this.delegationOpened(id),
      finalized: () => this.finalized,
      onDelegation: (id, context, options) => handlers.onDelegation(id, context, options)
    })
    this.media.listen(event => this.handleMediaEvent(event))
  }

`,
  'class header/constructor'
)

live = replaceOnce(
  live,
  `  get connected(): boolean {
    return this.started && this.events?.readyState === 'open'
  }`,
  `  get connected(): boolean {
    return this.started && this.channelOpen
  }`,
  'connected getter'
)

live = replaceOnce(
  live,
  `  private send(event: Record<string, unknown>): boolean {
    if (!this.events || this.events.readyState !== 'open') {
      return false
    }

    for (const frame of encodeClientEvent(this.wireProtocol, event)) {
      this.events.send(JSON.stringify(frame))
    }

    return true
  }`,
  `  private send(event: Record<string, unknown>): boolean {
    if (!this.channelOpen) {
      return false
    }

    for (const frame of encodeClientEvent(this.wireProtocol, event)) {
      this.media.send(JSON.stringify(frame))
    }

    return true
  }`,
  'send'
)

live = replaceRange(
  live,
  `  async start(history: LiveHistoryMessage[]): Promise<void> {`,
  `  /** The call is connected: say the configured greeting once, then record the session. */`,
  `  async start(history: LiveHistoryMessage[]): Promise<void> {
    if (this.opened) {
      throw new Error('GPT-Live session already started')
    }

    this.opened = true
    const sdp = await this.media.open()

    // A hangup during the offer already ran finish(): close what arrived late, go no further.
    if (this.finalized || this.hangingUp) {
      return
    }

    if (!sdp) {
      throw new Error('Missing local SDP offer')
    }

    const response = await this.media.http('/api/audio/voice-live/session', {
      engine: 'gpt-live',
      history,
      sdp
    })

    // A session the backend opened on Nous credits is billed until it is released, also when
    // the hangup landed during the request.
    this.releaseId = typeof response?.release_id === 'string' && response.release_id ? response.release_id : null

    if (this.finalized) {
      this.release()

      return
    }

    if (!response?.ok || !response.transport?.sdp) {
      throw new Error('GPT-Live session creation failed')
    }

    this.sessionId = response.session?.id ?? null
    this.wireProtocol = parseWireProtocol(response.protocol)
    this.greeting = response.greeting?.trim() ?? ''
    const fallback = parseAuthFallback(response.auth_fallback)

    if (fallback) {
      this.handlers.onAuthFallback?.(fallback)
    }
    await this.media.answer(response.transport.sdp)
  }

`,
  'start'
)

live = replaceRange(
  live,
  `  private armSpeakingProbe(stream: MediaStream): void {`,
  `  private handleEvent(raw: string): void {`,
  `  /** 注入媒体的事件入口：通道、远端说话探测与本地麦克风电平。 */
  private handleMediaEvent(event: { type: string; text?: string; level?: number }): void {
    switch (event.type) {
      case 'open':
        this.channelOpen = true

        return

      case 'message':
        if (typeof event.text === 'string') {
          this.handleEvent(event.text)
        }

        return

      case 'closed':
        this.channelOpen = false

        if (!this.finalized) {
          this.finish('connection_lost', null)
        }

        return

      case 'speaking': {
        const speaking = Boolean(event.level)

        if (speaking) {
          this.commentary.voiceHeard()
        }

        if (speaking !== this.lastSpeaking) {
          this.lastSpeaking = speaking
          this.handlers.onSpeakingChange?.(speaking)
        }

        // The reply the user talked over was cut (or ended): what comes next is heard.
        if (!speaking) {
          this.talkOver.release()
        }

        return
      }

      case 'level':
        // Local mic level (0..1): talking over the audible voice silences it locally at once.
        if (this.lastSpeaking && typeof event.level === 'number' && event.level >= TALK_OVER_LEVEL) {
          this.talkOver.heard()
        }

        return

      default:
        return
    }
  }

`,
  'armSpeakingProbe'
)

live = replaceOnce(
  live,
  `    this.handlers.onTranscript?.(fragment)

    if (fragment.speaker === 'user') {`,
  `    this.handlers.onTranscript?.(fragment)
    this.media.transcript?.(fragment.speaker, fragment.text)

    if (fragment.speaker === 'user') {`,
  'onTranscript'
)

live = replaceOnce(
  live,
  `  setMuted(muted: boolean): void {
    this.micMuted = muted

    for (const track of this.microphone?.getAudioTracks() ?? []) {
      track.enabled = !muted
    }

    this.send({`,
  `  setMuted(muted: boolean): void {
    this.micMuted = muted
    this.media.mute(muted)

    this.send({`,
  'setMuted'
)

live = replaceOnce(
  live,
  `  /** Terminal for what the user hears and what the call hears; safe to repeat. */
  private stopMedia(): void {
    this.hangingUp = true
    this.microphone?.getTracks().forEach(track => track.stop())
    this.talkOverTap?.close()
    this.talkOverTap = null
    this.talkOver.release()

    if (this.speakingProbe) {
      clearInterval(this.speakingProbe)
      this.speakingProbe = null
    }

    this.analyser?.disconnect()
    this.audio.muted = true
    this.audio.pause()
  }`,
  `  /** Terminal for what the user hears and what the call hears; safe to repeat. */
  private stopMedia(): void {
    if (this.hangingUp) {
      return
    }

    this.hangingUp = true
    this.media.mute(true)
    const held = this.talkOver.silenced
    this.talkOver.release()
    if (!held) {
      this.media.silence(true)
    }
    this.audio.muted = true
    this.audio.pause()
  }`,
  'stopMedia'
)

live = replaceOnce(
  live,
  `    this.closeTimer = setTimeout(() => this.finish('close_requested', null), CLOSE_TIMEOUT_MS)`,
  `    const timer = setTimeout(() => this.finish('close_requested', null), CLOSE_TIMEOUT_MS)
    if (typeof timer === 'object' && timer && 'unref' in timer) {
      timer.unref()
    }
    this.closeTimer = timer as unknown as number`,
  'close timer'
)

live = replaceOnce(
  live,
  `    this.releaseId = null
    void hermesApiAs(this.releaseOwner ?? resolveOwnerNow(), {
      body: { engine: 'gpt-live', release_id: releaseId },
      method: 'POST',
      path: '/api/audio/voice-live/release',
      timeoutMs: 25_000
    }).catch(() => undefined)`,
  `    this.releaseId = null
    void this.media.http('/api/audio/voice-live/release', {
      engine: 'gpt-live',
      release_id: releaseId
    }).catch(() => undefined)`,
  'release'
)

live = replaceOnce(
  live,
  `    this.finalized = true

    if (this.closeTimer) {
      clearTimeout(this.closeTimer)
      this.closeTimer = null
    }

    this.utterances.dispose()
    this.commentary.dispose()
    this.stopMedia()
    void this.audioContext?.close().catch(() => undefined)
    this.events?.close()
    this.peer?.close()
    this.audio.srcObject = null
    // A call that dropped on Nous credits is still released.
    this.release()
    this.handlers.onClosed(reason, usageSeconds)`,
  `    this.finalized = true
    this.channelOpen = false

    if (this.closeTimer) {
      clearTimeout(this.closeTimer)
      this.closeTimer = null
    }

    this.utterances.dispose()
    this.commentary.dispose()
    this.stopMedia()
    this.media.close()
    this.audio.srcObject = null
    // A call that dropped on Nous credits is still released.
    this.release()
    this.handlers.onClosed(reason, usageSeconds)`,
  'finish'
)

const out = outputPath('lib/voice-live.ts')
mkdirSync(path.dirname(out), { recursive: true })
writeFileSync(
  out,
  header('lib/voice-live.ts', FILES['lib/voice-live.ts'], `无界面适配：媒体与 HTTP 由 bridge/src/live-media.ts 注入；上游 ${UPSTREAM_COMMIT}`) + live
)

console.log(`已提取 ${Object.keys(FILES).length} 个官方 GPT-Live 会话模块至 third_party/hermes-desktop/src/`)
