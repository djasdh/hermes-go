import { randomUUID } from 'node:crypto'
import { canonicalProfile } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { createSessionMutationClient } from '../../third_party/hermes-shared/src/session-http-mutations.ts'
import { DesktopCore } from './desktop-core.ts'
import { DesktopHistory, HistoryError, type DesktopHistoryOptions } from './desktop-history.ts'
import { DesktopInteractions, type DesktopServerRequest } from './desktop-interactions.ts'
import { DesktopJournal } from './desktop-journal.ts'
import { DesktopLeases } from './desktop-leases.ts'
import { DesktopLive } from './desktop-live.ts'
import { phonePolicy } from './live/phone.ts'
import { openAIRealtimeHttp } from './live-openai.ts'
import { LiveSettingsStore } from './live-settings.ts'
import { DesktopState } from './desktop-state.ts'
import { DesktopTranscript } from './desktop-transcript.ts'
import { applyStream, createClientSessionState, inheritStream, releaseStream } from './message-stream.ts'
import type { GatewayClient } from './official.ts'
import { BridgeError, isRecord } from './protocol.ts'
import { RemotePhone } from './remote-phone.ts'

type Fields = Record<string, unknown>
type Emit = (event: string, data: Fields) => void
const sessionId = (params: Fields) => {
  if (typeof params.session_id !== 'string' || !params.session_id) {
    throw new BridgeError('INVALID_PARAMS', '需要 session_id')
  }
  return params.session_id
}

/** 连接重拨只保留订阅意图和本地记录。协议围栏、交互授权和发布版本均属于一次连接。 */
export class DesktopRuntime {
  private readonly leases = new DesktopLeases((method, params) => this.internal(method, params))
  private core?: DesktopCore
  private state?: DesktopState
  private history?: DesktopHistory
  private live?: DesktopLive
  private interactions?: DesktopInteractions
  private transcript!: DesktopTranscript
  private journal!: DesktopJournal
  private epoch = ''
  private backend?: string
  private readonly mutate = createSessionMutationClient()

  get connectionEpoch() { return this.epoch || undefined }

  constructor(private readonly directory: string, private readonly emit: Emit,
    private readonly respond: (params: Fields) => Promise<unknown>, private readonly trace?: (event: Fields) => void,
    private readonly liveSettings = new LiveSettingsStore(directory)) {}

  private direct = false
  private phoneReady = Promise.resolve()

  private async registerPhone(client: GatewayClient, epoch: string) {
    let reason = 'catalog_load_failed'
    try {
      const { tools, sdk } = await new RemotePhone().catalog()
      if (epoch !== this.epoch) return
      if (!Array.isArray(tools) || !tools.length) throw new Error('手机工具清单为空')
      const catalog = sdk === undefined ? { tools } : { tools, sdk }
      reason = 'registration_failed'
      const reply = await client.request<Fields>('plugin.hermes-phone.catalog', catalog, 5000)
      if (epoch !== this.epoch) return
      if (reply?.count !== tools.length) throw new Error('手机清单未完整注册')
      this.emit('desktop.notice', { epoch, type: 'phone.catalog.registered', count: tools.length })
    } catch (error) {
      if (epoch !== this.epoch) return
      // 不回显远端错误正文或工具参数；插件不可用时仍允许普通聊天。
      if (reason === 'registration_failed' && isRecord(error)) {
        if (error.code === -32601) reason = 'plugin_unavailable'
        else if (isRecord(error.data) && error.data.reason === 'permission_denied') reason = 'permission_denied'
      }
      this.emit('desktop.notice', { epoch, type: 'phone.catalog.unavailable', reason })
    }
  }

  attach(client: GatewayClient, grant: DesktopHistoryOptions) {
    this.direct = grant.mode === 'direct'
    const url = new URL(grant.url)
    // 同一服务器的不同账户不能共用未完成的消息和恢复日志。会话轮换不改变账户标识。
    const backend = JSON.stringify([
      grant.mode, grant.mode === 'direct' ? url.origin + url.pathname : '', grant.profileId,
      ...(grant.auth || grant.cookie ? [grant.username ?? ''] : []),
    ])
    if (this.backend && this.backend !== backend) throw new BridgeError('PROFILE_CHANGED', '恢复目标与原后端不一致')
    this.backend = backend
    const epoch = this.epoch = randomUUID()
    const transcript = this.transcript = new DesktopTranscript(this.directory, backend)
    this.journal = new DesktopJournal(this.directory, backend)
    const history = this.history = new DesktopHistory(grant)
    const state = this.state = new DesktopState({
      create: stored => ({ ...createClientSessionState(stored), prompts: [], queue: [] }),
      apply: applyStream,
      referenced: (profile, id) => this.leases.has(profile, id),
      publish: change => this.emit('desktop.changed', { ...change, epoch }),
      committed: (profile, id, previous, next) => {
        inheritStream(previous, next)
        if (this.live?.host.profile === profile && this.live.host.session_id === id && previous.busy !== next.busy) {
          this.live.update(!!next.busy)
        }
        if (next.busy || previous.busy || previous.messages !== next.messages) transcript.persist(profile, id, next)
      },
      evicted: (_, __, old) => releaseStream(old),
    })
    this.interactions = new DesktopInteractions({
      request: (method, params) => this.internal(method, params), respond: this.respond,
      publish: (profile, id, prompts) => {
        if (this.state !== state) return
        state.update(profile, id, { prompts, needsInput: prompts.length > 0 })
        if (!prompts.length && !state.peek(profile, id)?.busy) this.releaseBackground(profile, id)
      },
    })
    this.core = new DesktopCore(client, (event, profile) => {
      this.trace?.(event)
      if (profile === undefined || this.state !== state) return
      if (typeof event.session_id !== 'string' || !event.session_id) {
        this.emit('desktop.notice', { ...event, epoch, profile })
        return
      }
      const id = event.session_id
      if (event.type === 'session.replay_gap') {
        void this.leases.gap(profile, id).catch(() => this.recoveryFailed(epoch, profile, id))
        return
      }
      const payload = isRecord(event.payload) ? event.payload : {}
      if (payload.session_id && payload.session_id !== id) return
      const before = state.peek(profile, id)
      state.event(profile, { ...event, profile, payload })
      const current = state.peek(profile, id)
      const generation = event.execution_generation ?? payload.execution_generation
      const revision = event.revision ?? payload.revision
      const patch: Fields = {}
      if (typeof generation === 'number' && generation > (current?.executionGeneration ?? -1)) patch.executionGeneration = generation
      if (typeof revision === 'number' && revision > (current?.revision ?? -1)) patch.revision = revision
      if (typeof payload.title === 'string' && payload.title !== current?.title) patch.title = payload.title
      if (Array.isArray(payload.pending) || Array.isArray(payload.pending_submissions)) {
        Object.assign(patch, transcript.queue(profile, id, current, { ...payload, seq: event.seq, replay_epoch: event.replay_epoch }))
      }
      if (Object.keys(patch).length) state.update(profile, id, patch)
      // 官方 runningEdge 已判定为上一轮迟到的 running=false 时，不能清除当前轮的审批。
      if (!(event.type === 'session.info' && payload.running === false && current?.busy)) {
        this.interactions?.event(profile, event)
      }
      if (before?.busy && !current?.busy) this.releaseBackground(profile, id)
    }, (profile, raw, page) => {
      const id = sessionId(raw)
      const next = transcript.hydrate(profile, raw, state.peek(profile, id), page)
      state.snapshot(profile, next)
      // 此处仍是官方 GatewayClient 的原始结果，尚未追加合成 open_requests。
      this.interactions?.snapshot(profile, raw)
      if (!state.peek(profile, id)?.busy) this.releaseBackground(profile, id)
    }, async params => {
      if (grant.mode === 'direct' && !url.searchParams.has('token') && !grant.cookie && !grant.auth) return null
      if (params.omit_messages === false || state.peek(canonicalProfile(params.profile), sessionId(params))) return null
      return { ...await history.messages({ session_id: params.session_id, profile: params.profile }) }
    })
    this.phoneReady = this.direct ? this.registerPhone(client, epoch) : Promise.resolve()
    void this.phoneReady.then(() => {
      if (epoch === this.epoch) return this.leases.reconnect()
    }).catch(() => this.recoveryFailed(epoch))
    return epoch
  }

  private recoveryFailed(epoch: string, profile?: string, id?: string) {
    if (epoch === this.epoch) this.emit('desktop.recoveryFailed', { epoch, profile, session_id: id })
  }

  private releaseBackground(profile: string, id: string) {
    const epoch = this.epoch
    if (this.state?.peek(profile, id)?.needsInput) return
    void this.leases.release('background', { profile, session_id: id, end_reason: null })
      .catch(() => this.recoveryFailed(epoch, profile, id))
  }

  holdsSession(params: Fields): boolean {
    const profile = this.core?.routeProfile(params)
    return profile !== undefined && typeof params.session_id === 'string' && this.leases.has(profile, params.session_id)
  }

  server(request: DesktopServerRequest) {
    const profile = this.core?.routeProfile(request.params)
    if (profile !== undefined) this.interactions?.server(profile, request)
  }

  event(event: Fields) { this.core?.event(event) }

  private async internal(method: string, params: Fields) {
    const epoch = this.epoch
    if (method === 'session.resume') await this.phoneReady
    if (epoch !== this.epoch) throw new BridgeError('STALE_CONNECTION', '连接已切换')
    if (!this.core) throw new BridgeError('NOT_CONNECTED', '连接不可用')
    const release: Array<() => void> = []
    if (method === 'session.resume') this.state?.beginResume(canonicalProfile(params.profile), sessionId(params))
    try { return await this.core.request(method, params, undefined, release) }
    finally { for (const fn of release) fn() }
  }

  private read(profile: string, id: string) {
    const snapshot = this.state?.read(profile, id)
    return snapshot ? { ...snapshot, epoch: this.epoch } : null
  }

  async control(method: string, params: Fields) {
    if (!this.core) throw new BridgeError('NOT_CONNECTED', '连接不可用')
    if (params.epoch !== undefined && params.epoch !== this.epoch) throw new BridgeError('STALE_CONNECTION', '连接已切换')
    if (method === 'desktop.live.signal') return this.live?.signal(params) ?? false
    const profile = canonicalProfile(params.profile)
    const id = sessionId(params)
    if (method === 'desktop.live.start') return this.startLive(profile, id)
    if (method.startsWith('desktop.live.')) {
      const call = this.live
      if (!call || call.host.profile !== profile || call.host.session_id !== id ||
          (params.callId !== undefined && params.callId !== call.callId)) return false
      if (method === 'desktop.live.end') call.end()
      else if (method === 'desktop.live.mute') call.toggleMute()
      else if (method === 'desktop.live.watch' && params.callId === call.callId && typeof params.enabled === 'boolean') return call.watch(params.enabled)
      else if (method === 'desktop.live.stopTurn') call.stopTurn()
      else return false
      return true
    }
    switch (method) {
      case 'desktop.state': return this.read(profile, id)
      case 'desktop.answer': {
        if (params.epoch !== this.epoch) throw new BridgeError('STALE_CONNECTION', '请使用当前连接的交互卡片')
        return this.interactions!.answer(params)
      }
      case 'desktop.pending': return this.journal.pending(profile, id)
      case 'desktop.history': {
        try {
          const state = this.state!, previous = state.peek(profile, id)
          const page = await this.history!.messages({ ...params, session_id: previous?.storedSessionId ?? id })
          if (state !== this.state) throw new BridgeError('STALE_CONNECTION', '连接已切换')
          const current = state.peek(profile, id)
          if (params.older && current && current.storedSessionId === previous?.storedSessionId) {
            state.update(profile, id, this.transcript.backfill(current, page))
          }
          return { ...page, messages: this.transcript.page(page.messages) }
        } catch (error) {
          if (error instanceof HistoryError) throw new BridgeError(error.code, error.message, { status: error.status })
          throw error
        }
      }
      case 'desktop.subscribe': {
        const epoch = this.epoch
        const consumer = this.consumer(params.consumer)
        const raw = await this.leases.acquire(consumer, { session_id: id, ...(params.profile ? { profile } : {}) })
        if (epoch !== this.epoch) throw new BridgeError('DISCONNECTED', '订阅期间连接已切换')
        return this.read(profile, sessionId(raw as Fields))
      }
      case 'desktop.unsubscribe': return this.release(this.consumer(params.consumer), params)
    }
  }

  private async startLive(profile: string, id: string) {
    if (this.live) throw new BridgeError('LIVE_BUSY', '已有进行中的 Live 通话')
    const state = this.state!, history = this.history!, epoch = this.epoch
    const session = state.read(profile, id)
    if (!session || !this.leases.has(profile, id)) throw new BridgeError('NO_SESSION', '请先打开对话')
    const session_id = session.session_id
    const target = { session_id, profile }
    const settings = this.liveSettings.runtime()
    const catalog = settings.phoneControl || settings.screenImages
      ? await new RemotePhone().catalog({ timeoutMs: 4000 }).catch(() => null) : null
    if (epoch !== this.epoch || !this.leases.has(profile, session_id)) throw new BridgeError('CLOSED', '会话已切换')
    if (this.live) throw new BridgeError('LIVE_BUSY', '已有进行中的 Live 通话')
    const policy = phonePolicy(settings, catalog?.tools)
    const call: DesktopLive = new DesktopLive({
      ...target, epoch, emit: this.emit, settings, policy,
      state: () => {
        const snapshot = state.peek(profile, session_id)
        return { messages: snapshot?.messages ?? [], busy: !!snapshot?.busy, executionGeneration: snapshot?.executionGeneration }
      },
      http: settings.provider !== 'gateway'
        ? openAIRealtimeHttp({ ...settings, policy }, new AbortController().signal)
        : (path, body) => history.liveRequest(profile, path, body),
      request: async (method, params) => {
        const releases: Array<() => void> = []
        try { return await this.request(method, { ...target, ...params }, undefined, releases, { epoch }) }
        finally { for (const release of releases) release() }
      },
      release: () => {
        if (this.live === call) this.live = undefined
        void this.release(call.callId, target).catch(() => this.recoveryFailed(epoch, profile, session_id))
      },
    })
    this.live = call
    try {
      await this.leases.acquire(call.callId, target)
      if (this.live !== call) throw new BridgeError('CLOSED', '通话已取消')
      call.start()
      return { callId: call.callId }
    } catch (error) {
      call.end()
      throw error
    }
  }

  private consumer(value: unknown) {
    if (value === undefined) return 'flutter'
    if (typeof value !== 'string' || !value || value.length > 128 || value === 'background') {
      throw new BridgeError('INVALID_PARAMS', '无效消费者')
    }
    return value
  }

  private async release(consumer: string, params: Fields) {
    const profile = canonicalProfile(params.profile)
    const id = sessionId(params)
    const state = this.state?.peek(profile, id)
    if ((state?.busy || state?.needsInput) && this.leases.has(profile, id)) {
      await this.leases.acquire('background', { profile, session_id: id })
    }
    return this.leases.release(consumer, params)
  }

  async request(method: string, params: Fields, timeout: number | undefined, afterReply: Array<() => void>, envelope: Fields) {
    const core = this.core, state = this.state
    if (!core || !state) throw new BridgeError('NOT_CONNECTED', 'Desktop 连接未就绪')
    if (envelope.epoch !== undefined && envelope.epoch !== this.epoch) throw new BridgeError('STALE_CONNECTION', '连接已切换')
    const consumer = this.consumer(envelope.consumer)
    if (this.direct && ['session.create', 'session.activate', 'session.resume', 'prompt.submit',
      'tools.list', 'tools.show', 'tools.configure'].includes(method)) {
      await this.phoneReady
      if (core !== this.core) throw new BridgeError('STALE_CONNECTION', '连接已切换')
    }
    const profile = canonicalProfile(params.profile)
    const send = (fields: Fields) => core.request(method, fields, timeout, afterReply)
    if (method === 'session.detach') return this.release(consumer, params)
    if (method === 'session.resume' || method === 'session.activate' || method === 'session.create') {
      const acquire = method === 'session.resume' && typeof params.session_id === 'string'
        && Object.keys(params).every(key => key === 'session_id' || key === 'profile')
      if (acquire) core.holdViewer(params, afterReply)
      else if (typeof params.session_id === 'string') state.beginResume(profile, params.session_id)
      const result = acquire ? await this.leases.acquire(consumer, params) : await send(params)
      if (this.core !== core) throw new BridgeError('DISCONNECTED', '恢复期间连接已切换')
      if (!isRecord(result)) throw new BridgeError('INVALID_RESPONSE', '会话快照无效')
      if (!acquire) this.leases.adopt(consumer, params, result)
      const id = sessionId(result)
      return { ...result, desktopState: this.read(profile, id) }
    }
    if (method === 'prompt.submit') {
      const id = sessionId(params)
      const display = typeof envelope.display === 'string' ? envelope.display : undefined
      return this.journal.submit(params, async input => {
        const previous = state.peek(profile, id)
        const seed = previous && !params.queued ? this.transcript.seed(previous, input, display) : undefined
        if (seed) state.update(profile, id, seed)
        try {
          const result = await send(input)
          const current = state.peek(profile, id)
          if (current && isRecord(result)) {
            const patch = this.transcript.accepted(profile, id, current, input, result, display)
            state.update(profile, id, patch)
          }
          return result
        } catch (error) {
          if (seed && state.peek(profile, id)?.messages === seed.messages) {
            state.update(profile, id, { busy: false, awaitingResponse: false, turnStartedAt: null })
          }
          throw error
        }
      })
    }
    // Webapp 的会话由 Gateway 持有，旧 tools.configure 却只认识 TUI 会话。
    // 仅在确认当前默认 profile 的已持有会话被该接口拒绝时使用 profile 级调用。
    if (this.direct && method === 'tools.configure' && profile === 'default' && this.holdsSession(params) &&
        Array.isArray(params.names) && params.names.length === 1 && params.names[0] === 'phone') {
      try { return await send(params) } catch (error) {
        if (!(error instanceof Error) || error.message !== 'session not found' || this.core !== core) throw error
        const { session_id, ...config } = params
        return send(config)
      }
    }
    const result = method === 'session.sidebar' || method === 'session.delete'
      ? await this.metadata(core, method, params, timeout, afterReply) : await send(params)
    if (typeof params.session_id === 'string' && isRecord(result)) {
      const id = params.session_id, current = state.peek(profile, id)
      if (current && (method === 'prompt.cancel' || method === 'prompt.resolve_unknown') &&
          typeof params.admission_id === 'string' && result.status !== 'refused' && result.ok !== false) {
        this.transcript.retire(profile, current.storedSessionId || id, params.admission_id)
        state.update(profile, id, { queue: current.queue.filter((row: Fields) => row.id !== params.admission_id) })
      }
      if (current && typeof result.revision === 'number' && result.revision >= (current.revision ?? 0)) {
        state.update(profile, id, { revision: result.revision,
          ...(typeof result.execution_generation === 'number' && result.execution_generation > (current.executionGeneration ?? -1)
            ? { executionGeneration: result.execution_generation } : {}),
          ...(method === 'session.title' ? { title: result.title ?? params.title } : {}) })
      }
    }
    return result
  }

  // 官方 WS 协议未映射的侧栏和删除操作，复用 shared 的写入身份保留规则。
  private metadata(core: DesktopCore, method: string, params: Fields, timeout: number | undefined, after: Array<() => void>) {
    const profile = canonicalProfile(params.profile), id = sessionId(params)
    const operation = method === 'session.sidebar' ? 'sidebar' : 'delete'
    if (operation === 'sidebar' && typeof params.pinned !== 'boolean') throw new BridgeError('INVALID_PARAMS', '需要 pinned')
    const payload = operation === 'sidebar' ? { pinned: params.pinned } : {}
    return this.mutate(JSON.stringify([profile, id, operation, payload]), async () => {
      const current = this.state?.peek(profile, id)
      return { session_id: id, exists: !!current, runtime_revision: current?.revision, runtime_generation: current?.executionGeneration }
    }, async identity => {
      const result = await core.request('session.mutate', {
        session_id: id, ...(params.profile !== undefined ? { profile } : {}), operation, payload,
        request_id: identity.request_id, expected_revision: identity.expected_revision,
        ...(operation === 'delete' ? { expected_generation: identity.expected_generation } : {}),
      }, timeout, after)
      if (!isRecord(result) || result.session_id !== id) throw new BridgeError('INVALID_RESPONSE', '元数据回执目标不符')
      return result
    })
  }

  suspend() {
    this.live?.end('Gateway 连接已断开')
    this.epoch = ''
    this.core?.close()
    this.core = undefined
    this.leases.suspend()
    this.state?.close()
    this.state = undefined
    this.interactions?.close()
    this.history?.close()
    this.transcript?.close()
  }

  close() { this.suspend(); this.leases.close() }
}
