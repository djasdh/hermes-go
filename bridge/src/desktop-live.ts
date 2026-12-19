import { randomUUID } from 'node:crypto'
import { chatMessageText, collectUnspokenTurnSpeech } from '../../third_party/hermes-desktop/src/lib/chat-messages/parts.ts'
import { toLiveHistory } from '../../third_party/hermes-desktop/src/lib/voice-live.ts'
import { createLiveHook } from './live-hook.ts'
import { withLiveMedia, type LiveMedia } from './live-media.ts'
import { OpenAIRealtimeWire } from './live-openai-wire.ts'
import { realtimeTarget } from './live-openai.ts'
import type { LiveSettings } from './live-settings.ts'
import type { LivePolicy } from './live/policy.ts'
import { LivePhone } from './live/phone.ts'
import { LiveFrames } from './live/vision.ts'
import { BridgeError, isRecord } from './protocol.ts'

type Fields = Record<string, unknown>
type Message = Parameters<typeof chatMessageText>[0]
type Signal = Parameters<Parameters<LiveMedia['listen']>[0]>[0]

interface Host {
  profile: string
  session_id: string
  epoch: string
  settings: LiveSettings
  policy?: LivePolicy
  emit(event: string, data: Fields): void
  state(): { messages: Message[]; busy: boolean; executionGeneration?: number }
  request(method: string, params: Fields): Promise<unknown>
  http: LiveMedia['http']
  release(): void
}

/** 一个前台通话独占一个媒体句柄。只有媒体指令和回执跨进程，语音协议在官方会话里解析。 */
export class DesktopLive implements LiveMedia {
  readonly callId = randomUUID()
  readonly host: Host
  readonly http: LiveMedia['http']
  private hook?: ReturnType<typeof createLiveHook>
  private wire?: OpenAIRealtimeWire
  private phone?: LivePhone
  private frames?: LiveFrames
  private watching = false
  private videoReady = false
  private videoPending = false
  private forward?: (event: Signal) => void
  private waiting?: { type: string; resolve(value: string): void; reject(error: Error): void }
  private timeout?: NodeJS.Timeout
  private ended = false
  private mediaClosed = false
  private opened = false
  private spoken: string | null = null
  private speaker = ''
  private view = { status: 'connecting', muted: false, caption: '', error: '' }

  constructor(host: Host) {
    this.host = host
    this.http = host.http
  }

  start() {
    const { profile, state } = this.host
    const messages = () => state().messages
    const last = () => messages().findLast(m => m.role === 'assistant' && !m.hidden)
    const seedHistory = () => toLiveHistory(messages()
      .filter(m => !m.hidden && (m.role === 'user' || m.role === 'assistant'))
      .map(m => ({ role: m.role as 'assistant' | 'user', text: chatMessageText(m) })))
    const consume = () => { this.spoken = last()?.id ?? null }
    consume()
    this.publish()
    withLiveMedia(this, () => {
      if (this.host.settings.provider !== 'gateway') {
        const target = realtimeTarget(this.host.settings)
        const policy = this.host.policy
        if (policy?.tools.some(t => t.name.startsWith('phone_'))) {
          this.phone = new LivePhone(this.host.session_id, policy, () => !this.ended && !this.mediaClosed && !state().busy)
        }
        this.wire = new OpenAIRealtimeWire(
          frame => this.media('send', { text: frame }),
          frame => this.forward?.({ type: 'message', text: frame }),
          { dialect: target.dialect, voice: target.voice, policy, phone: this.phone },
        )
        this.wire.seed(seedHistory())
        if (policy?.images && this.phone) {
          this.frames = new LiveFrames(this.phone, image => this.wire?.observe(image), () => {
            this.watching = false
            this.publish({ error: '连续截图已停止，请检查手机操控权限和任务状态' })
          })
        }
      }
      this.hook = createLiveHook({
        profile, busy: state().busy,
        seedHistory,
        pendingResponse: () => collectUnspokenTurnSpeech(messages(), this.spoken,
          m => m.voiceAside === true, { turnRunning: state().busy }),
        consumePendingResponse: consume,
        activeToolLabel: () => {
          const tool = last()?.parts.findLast(p => p.type === 'tool-call' && p.result === undefined)
          return tool?.type === 'tool-call' ? tool.toolName : null
        },
        onSubmit: async (text, context) => {
          if (this.ended) return
          this.phone?.release()
          const result = await this.host.request('prompt.submit', { text, surface: 'voice-live', voice_context: context })
          if (this.ended) return
          if (!isRecord(result) || result.ok === false || !['started', 'queued'].includes(String(result.status))) {
            throw new Error('后台代理未确认接收任务')
          }
          this.send(JSON.stringify({ type: 'session.instructions.append', content:
            'Tell the user now in their language: 已经委派给后台代理处理了，完成后我会告诉你。 This confirms admission only, not completion.' }))
        },
        onAside: text => this.correct('session.steer', text.replace(/\s+/g, ' ').trim()),
        onSteer: text => this.correct('session.redirect', text),
        onInterrupt: async () => {
          if (this.ended || !state().busy) return
          const generation = state().executionGeneration
          if (generation == null) return
          try { await this.host.request('session.interrupt', { execution_generation: generation }) }
          catch { this.publish({ error: '未能中断上一轮任务' }) }
        },
        onState: ({ status, muted }) => {
          if (status !== 'idle') this.publish({ status, muted })
        },
        onError: error => this.publish({ error }),
        onEnded: () => this.end(),
      })
      this.hook.start()
    })
  }

  private async correct(method: 'session.steer' | 'session.redirect', text: string) {
    if (this.ended || !text || !this.host.state().busy) return false
    const result = await this.host.request(method, { text, voice_aside: { mode: 'live', spoken: true } })
    return isRecord(result) && (result.status === 'queued' || result.status === 'redirected' || result.voice_stopped === true)
  }

  private publish(patch: Partial<typeof this.view> = {}) {
    if (this.ended) return
    Object.assign(this.view, patch)
    const { profile, session_id, epoch } = this.host
    this.host.emit('desktop.live.changed', {
      epoch, profile, session_id, callId: this.callId, ...this.view,
      screenMode: this.videoReady ? 'video' : this.frames ? 'frames' : 'off', watching: this.watching,
      videoPending: this.videoPending,
      status: this.opened || this.view.status === 'idle' ? this.view.status : 'connecting',
    })
  }

  update(busy: boolean) {
    if (busy) {
      if (this.frames && this.watching) this.watch(false)
      this.phone?.release()
    }
    this.hook?.update(busy)
  }
  watch(enabled: boolean) {
    if (!this.opened || this.mediaClosed || this.ended || this.videoPending) return false
    if (this.videoReady) {
      this.videoPending = true
      this.publish({ error: '' })
      this.media('screen', { enabled })
      return true
    }
    if (!this.frames) return false
    if (enabled === this.watching) return true
    this.watching = enabled
    if (enabled) this.frames.start()
    else this.frames.stop()
    this.publish({ error: '' })
    return true
  }
  toggleMute() { this.hook?.toggleMute() }
  stopTurn() { this.hook?.stopTurn() }

  transcript(speaker: string, text: string) {
    const previous = speaker === this.speaker ? this.view.caption : ''
    this.speaker = speaker
    this.publish({ caption: (previous + text).slice(-2000) })
  }

  private media(op: string, fields: Fields = {}) {
    if (!this.mediaClosed) this.host.emit('desktop.live.media', { callId: this.callId, op, ...fields })
  }

  private deadline(ms: number) {
    clearTimeout(this.timeout)
    this.timeout = setTimeout(() => this.end('Live 媒体连接超时'), ms)
    this.timeout.unref()
  }

  private exchange(op: 'open' | 'answer', fields: Fields) {
    if (this.mediaClosed || this.waiting) throw new Error('Live 媒体不可用')
    this.deadline(op === 'open' ? 60_000 : 15_000)
    return new Promise<string>((resolve, reject) => {
      this.waiting = { type: op === 'open' ? 'offer' : 'answered', resolve, reject }
      this.media(op, fields)
    })
  }

  open() { return this.exchange('open', this.host.settings.screenVideo ? { screenVideo: true } : {}) }
  async answer(sdp: string) { await this.exchange('answer', { sdp }) }
  listen(callback: (event: Signal) => void) { this.forward = callback }
  send(text: string) {
    if (this.wire) this.wire.outbound(text)
    else this.media('send', { text })
  }
  mute(muted: boolean) { this.media('mute', { muted }) }
  silence(muted: boolean) { this.media('silence', { muted }) }

  signal(data: Fields) {
    if (data.callId !== this.callId || this.ended || this.mediaClosed) return false
    const { type, text, level, sdp } = data
    if (type === 'videoReady' && this.host.settings.screenVideo) {
      this.videoReady = data.enabled === true
      this.publish({ error: this.videoReady ? '' : '此模型未协商屏幕视频轨道，语音仍可使用' })
    } else if (type === 'screen' && this.videoReady) {
      this.videoPending = false
      this.watching = data.enabled === true
      this.publish({ error: typeof text === 'string' ? text : '' })
      this.send(JSON.stringify({ type: 'session.instructions.append', content: this.watching ?
        'Screen sharing started. Use only actual received video frames.' : 'Screen sharing stopped. You cannot see the current screen.' }))
    } else if (type === 'error') {
      this.end(typeof text === 'string' && text ? text : 'Live 媒体连接失败')
    } else if (type === 'offer' || type === 'answered') {
      if (this.waiting?.type !== type) return false
      if (type === 'offer' && (typeof sdp !== 'string' || !sdp)) return false
      clearTimeout(this.timeout)
      this.waiting.resolve(typeof sdp === 'string' ? sdp : '')
      this.waiting = undefined
      if (type === 'answered' && !this.opened) this.deadline(20_000)
    } else if (type === 'open') {
      this.opened = true
      if (!this.waiting) clearTimeout(this.timeout)
      this.forward?.({ type })
      this.publish()
    } else if (type === 'closed') {
      this.forward?.({ type })
      this.end('Live 媒体连接已关闭')
    } else if (type === 'message' && typeof text === 'string') {
      if (this.wire) this.wire.inbound(text)
      else this.forward?.({ type, text })
    } else if ((type === 'level' || type === 'speaking') && typeof level === 'number') {
      this.forward?.({ type, level })
    } else return false
    return true
  }

  close() {
    if (this.mediaClosed) return
    this.frames?.stop()
    this.phone?.close()
    clearTimeout(this.timeout)
    this.waiting?.reject(new BridgeError('CLOSED', 'Live 已挂断'))
    this.waiting = undefined
    this.media('close')
    this.mediaClosed = true
  }

  end(error = this.view.error) {
    if (this.ended) return
    this.watching = false
    this.publish({ status: 'idle', muted: false, error })
    this.ended = true
    try {
      this.hook?.end()
      this.forward?.({ type: 'closed' })
      this.hook?.dispose()
    } finally {
      this.wire = undefined
      this.close()
      this.host.release()
    }
  }
}
