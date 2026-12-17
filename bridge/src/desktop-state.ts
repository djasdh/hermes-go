// Desktop 会话状态缓存与版本化增量发布。
// 复用官方 SessionStateCache 的容量/LRU/淘汰规则，以及恢复忙闲判定函数。
import { canonicalProfile } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { SessionStateCache } from '../../third_party/hermes-desktop/src/app/session/session-state-cache.ts'
import {
  busyChangedDuringResume,
  resolveResumedBusy,
} from '../../third_party/hermes-desktop/src/app/session/hooks/use-session-actions/resume-verdicts.ts'

type State = Record<string, any>
type Fields = Record<string, unknown>

export interface DesktopStateOptions {
  create: (stored: string | null) => Record<string, any>
  apply: (state: Record<string, any>, event: Record<string, any>) => Record<string, any>
  publish: (change: Record<string, unknown>) => void
  referenced: (profile: string, id: string) => boolean
  committed?: (profile: string, id: string, previous: State, next: State) => void
  evicted?: (profile: string, id: string, state: State) => void
}

export interface DesktopStateRead {
  profile: string
  session_id: string
  stored_session_id: string | null
  version: number
  state: Record<string, any>
}

interface ResumeBaseline {
  busy?: boolean
  streamId?: string | null
  streamTurnId?: string | null
  turnLive?: boolean
  turnStartedAt?: number | null
}

interface Entry {
  runtimeId: string
  state: State
  published: State | null
  version: number
  pending: boolean
  timer: ReturnType<typeof setTimeout> | null
  storedId: string | null
  baseline: ResumeBaseline | null
}

interface ProfileBucket {
  profile: string
  cache: SessionStateCache
  entries: Map<string, Entry>
  stored: Map<string, string>
  // 缓存淘汰只释放内容；同一连接内重新初始化仍须超过该会话最后发布的版本。
  evictedVersions: Map<string, number>
}

type Change = {
  patch: Record<string, unknown>
  messageChanged: boolean
  messageStart: number
  messageTail: unknown[]
}

const COALESCE_MS = 30
const STREAMING_TYPES = new Set([
  'message.delta',
  'message.interim',
  'reasoning.delta',
  'thinking.delta',
  'reasoning.available',
  'tool.progress',
  'tool.generating',
  'moa.progress',
  'moa.reference',
  'moa.aggregating',
  'moa.phase',
  'agent.progress',
  'background.progress',
])
const TERMINAL_TYPES = new Set([
  'message.complete',
  'message.error',
  'error',
  'session.error',
  'session.reclaimed',
  'session.gone',
  'turn.complete',
  'turn.error',
])
const INTERACTION_TYPES = new Set([
  'approval.request',
  'approval.settled',
  'approval.cancelled',
  'clarify.request',
  'clarify.settled',
  'clarify.cancelled',
  'clarify.lock',
  'connection.request',
  'connection.settled',
  'connection.cancelled',
])

const isRecord = (value: unknown): value is Record<string, any> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)

const hasOwn = (value: object, key: string): boolean =>
  Object.prototype.hasOwnProperty.call(value, key)

function nonemptyText(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null
}

function storedFrom(value: Record<string, any>): string | null | undefined {
  for (const [key, raw] of [
    ['stored_session_id', value.stored_session_id],
    ['storedSessionId', value.storedSessionId],
    ['session_key', value.session_key],
  ] as const) {
    if (raw !== undefined) {
      if (hasOwn(value, key) || key !== 'session_key') return nonemptyText(raw)
    }
  }
  if (isRecord(value.info)) {
    const infoValue = value.info.stored_session_id ?? value.info.storedSessionId
    if (infoValue !== undefined) return nonemptyText(infoValue)
  }
  return undefined
}

function stateStoredId(state: Record<string, any>): string | null {
  return nonemptyText(state.storedSessionId)
}

function resumeFields(state: Record<string, any> | undefined): ResumeBaseline | null {
  if (!state) return null
  return {
    busy: typeof state.busy === 'boolean' ? state.busy : undefined,
    streamId: typeof state.streamId === 'string' ? state.streamId : null,
    streamTurnId: typeof state.streamTurnId === 'string' ? state.streamTurnId : null,
    turnLive: typeof state.turnLive === 'boolean' ? state.turnLive : undefined,
    turnStartedAt: typeof state.turnStartedAt === 'number' ? state.turnStartedAt : null,
  }
}

function normalizeState(state: Record<string, any>, stored?: string | null): State {
  const needsCopy = !isRecord(state) || !Array.isArray(state.messages) ||
    !hasOwn(state, 'storedSessionId') || state.storedSessionId === undefined
  const next: State = needsCopy ? { ...state } : state
  if (!Array.isArray(next.messages)) next.messages = []
  if (next.storedSessionId === undefined) next.storedSessionId = stored ?? null
  return next
}

function clonePublished(state: State): State {
  const copy: State = { ...state }
  if (Array.isArray(state.messages)) copy.messages = state.messages.slice()
  return copy
}

function isStreamingEvent(event: Fields): boolean {
  const type = typeof event.type === 'string' ? event.type : ''
  return STREAMING_TYPES.has(type) || type.endsWith('.delta')
}

function isInteractionEvent(type: string): boolean {
  return INTERACTION_TYPES.has(type) || /^(approval|clarify|connection|input)\./.test(type)
}

function isImmediateEvent(event: Fields, previous: State | undefined, next: State): boolean {
  const type = typeof event.type === 'string' ? event.type : ''
  if (isInteractionEvent(type) || TERMINAL_TYPES.has(type)) return true
  if (next.needsInput === true) return true
  if (previous?.busy === true && next.busy === false) return true
  if (previous?.busy === true && next.awaitingResponse === false && next.needsInput === false && next.busy === undefined) {
    return true
  }
  if (type === 'session.info') {
    const payload = isRecord(event.payload) ? event.payload : {}
    if (payload.running === false) return true
  }
  if (next.interimBoundaryPending === true && !next.streamId) return true
  return !isStreamingEvent(event)
}

function snapshotValues(raw: Record<string, any>, info: Record<string, any>) {
  const read = (...keys: string[]): unknown => {
    for (const source of [info, raw]) {
      for (const key of keys) {
        if (source[key] !== undefined) return source[key]
      }
    }
    return undefined
  }
  return { read }
}

/** 一个 Bridge 连接持有一个实例；profile/runtime 与外层连接生命周期绑定。 */
export class DesktopState {
  private readonly options: DesktopStateOptions
  private readonly buckets = new Map<string, ProfileBucket>()
  private closed = false

  constructor(options: DesktopStateOptions) {
    this.options = options
  }

  private bucket(profileInput: string): ProfileBucket {
    const profile = canonicalProfile(profileInput)
    const existing = this.buckets.get(profile)
    if (existing) return existing
    const bucket: ProfileBucket = {
      profile,
      cache: undefined as unknown as SessionStateCache,
      entries: new Map(),
      stored: new Map(),
      evictedVersions: new Map(),
    }
    bucket.cache = new SessionStateCache({
      isReferenced: (runtimeId, state) =>
        bucket.entries.get(runtimeId)?.pending === true ||
        this.options.referenced(profile, runtimeId) ||
        (typeof state?.storedSessionId === 'string' &&
          state.storedSessionId !== runtimeId &&
          this.options.referenced(profile, state.storedSessionId)),
      onEvict: (runtimeId, state) => this.evict(bucket, runtimeId, state),
    })
    this.buckets.set(profile, bucket)
    return bucket
  }

  private evict(bucket: ProfileBucket, runtimeId: string, state: State): void {
    this.options.evicted?.(bucket.profile, runtimeId, state)
    const entry = bucket.entries.get(runtimeId)
    if (entry) {
      if (entry.timer !== null) clearTimeout(entry.timer)
      entry.timer = null
      entry.pending = false
      if (entry.version > 0) bucket.evictedVersions.set(runtimeId, entry.version)
      bucket.entries.delete(runtimeId)
      if (entry.storedId && bucket.stored.get(entry.storedId) === runtimeId) {
        bucket.stored.delete(entry.storedId)
      }
      return
    }
    const stored = stateStoredId(state)
    if (stored && bucket.stored.get(stored) === runtimeId) bucket.stored.delete(stored)
  }

  private createState(stored: string | null): State {
    const created = this.options.create(stored)
    const base = isRecord(created) ? { ...created } : {}
    return normalizeState(base, stored)
  }

  private ensureEntry(bucket: ProfileBucket, runtimeId: string, stored: string | null): Entry {
    const existing = bucket.entries.get(runtimeId)
    if (existing) return existing
    const state = this.createState(stored)
    const entry: Entry = {
      runtimeId,
      state,
      published: null,
      version: 0,
      pending: false,
      timer: null,
      storedId: stored,
      baseline: resumeFields(state),
    }
    if (entry.storedId) bucket.stored.set(entry.storedId, runtimeId)
    bucket.entries.set(runtimeId, entry)
    bucket.cache.set(runtimeId, state as any)
    return entry
  }

  private findEntry(bucket: ProfileBucket, id: string): Entry | null {
    const direct = bucket.entries.get(id)
    if (direct) {
      const live = bucket.cache.get(direct.runtimeId)
      if (!live) {
        this.evict(bucket, direct.runtimeId, direct.state)
        return null
      }
      return direct
    }
    const runtimeId = bucket.stored.get(id)
    if (!runtimeId) return null
    const entry = bucket.entries.get(runtimeId)
    if (!entry || entry.storedId !== id) {
      bucket.stored.delete(id)
      return null
    }
    const live = bucket.cache.get(runtimeId)
    if (!live) {
      this.evict(bucket, runtimeId, entry.state)
      return null
    }
    return entry
  }

  private syncStored(bucket: ProfileBucket, entry: Entry): void {
    const nextStored = stateStoredId(entry.state)
    if (entry.storedId && entry.storedId !== nextStored && bucket.stored.get(entry.storedId) === entry.runtimeId) {
      bucket.stored.delete(entry.storedId)
    }
    entry.storedId = nextStored
    if (nextStored) bucket.stored.set(nextStored, entry.runtimeId)
  }

  private commitState(bucket: ProfileBucket, entry: Entry, state: State): void {
    const previous = entry.state
    entry.state = normalizeState(state)
    bucket.cache.set(entry.runtimeId, entry.state as any)
    this.syncStored(bucket, entry)
    this.options.committed?.(bucket.profile, entry.runtimeId, previous, entry.state)
  }

  private buildChange(entry: Entry): Change | null {
    const next = entry.state
    const previous = entry.published
    const patch: Record<string, unknown> = {}

    for (const key of Object.keys(next)) {
      if (key === 'messages') continue
      if (!previous || !Object.is(previous[key], next[key])) patch[key] = next[key] ?? null
    }
    if (previous) {
      for (const key of Object.keys(previous)) {
        if (key === 'messages') continue
        if (!hasOwn(next, key)) patch[key] = null
      }
    }

    let messageChanged = false
    let messageStart = 0
    let messageTail: unknown[] = []
    const previousMessages = previous && Array.isArray(previous.messages) ? previous.messages : null
    const nextHasMessages = hasOwn(next, 'messages')
    const nextMessages = nextHasMessages && Array.isArray(next.messages) ? next.messages : null

    if (nextMessages) {
      if (previous === null) {
        messageChanged = true
        messageStart = 0
        messageTail = nextMessages.slice()
      } else {
        const old = previousMessages ?? []
        let start = 0
        const shared = Math.min(old.length, nextMessages.length)
        while (start < shared && old[start] === nextMessages[start]) start += 1
        if (start !== old.length || start !== nextMessages.length) {
          messageChanged = true
          messageStart = start
          messageTail = nextMessages.slice(start)
        }
      }
    } else if (nextHasMessages && previous && !Array.isArray(previous.messages)) {
      if (!Object.is(previous.messages, next.messages)) {
        patch.messages = next.messages
      }
    } else if (previousMessages && previousMessages.length > 0) {
      messageChanged = true
      messageStart = 0
      messageTail = []
    } else if (nextHasMessages && !previous) {
      patch.messages = next.messages
    }

    if (!messageChanged && Object.keys(patch).length === 0) return null
    return { patch, messageChanged, messageStart, messageTail }
  }

  private flush(bucket: ProfileBucket, entry: Entry, prune: boolean): void {
    if (entry.timer !== null) {
      clearTimeout(entry.timer)
      entry.timer = null
    }
    entry.pending = false
    if (this.closed) return
    const change = this.buildChange(entry)
    if (!change) {
      if (prune && !this.closed) this.prune(bucket)
      return
    }
    const baseVersion = entry.version
    // baseVersion=0 表示完整帧，并不意味着版本从 1 重新计数。
    entry.version = (baseVersion || bucket.evictedVersions.get(entry.runtimeId) || 0) + 1
    if (baseVersion === 0) bucket.evictedVersions.delete(entry.runtimeId)
    entry.published = clonePublished(entry.state)
    const output: Record<string, unknown> = {
      profile: bucket.profile,
      session_id: entry.runtimeId,
      stored_session_id: entry.storedId,
      version: entry.version,
      baseVersion,
      patch: change.patch,
    }
    if (change.messageChanged) {
      output.messageStart = change.messageStart
      output.messageTail = change.messageTail
    }
    this.options.publish(output)
    if (!this.closed && prune) this.prune(bucket)
  }

  private schedule(bucket: ProfileBucket, entry: Entry): void {
    entry.pending = true
    if (entry.timer !== null) return
    const timer = setTimeout(() => {
      if (entry.timer === timer) entry.timer = null
      if (this.closed) return
      if (bucket.entries.get(entry.runtimeId) !== entry) return
      this.flush(bucket, entry, true)
    }, COALESCE_MS)
    entry.timer = timer
  }

  private prune(bucket: ProfileBucket): void {
    if (this.closed) return
    bucket.cache.prune()
  }

  /** 合入 Gateway 快照；raw.chatMessages 存在时替换消息，否则保留旧消息。 */
  snapshot(profileInput: string, raw: Record<string, any>): void {
    if (this.closed || !isRecord(raw)) return
    const runtimeId = nonemptyText(raw.session_id)
    if (!runtimeId) return
    const bucket = this.bucket(profileInput)
    const existing = bucket.entries.get(runtimeId)
    const previous = existing?.state
    const explicitStored = storedFrom(raw)
    const stored = explicitStored !== undefined
      ? explicitStored
      : (previous ? stateStoredId(previous) : null)

    const base = previous ?? this.createState(stored)
    const info = isRecord(raw.info) ? raw.info : {}
    const { read } = snapshotValues(raw, info)
    const next: State = { ...base }
    next.storedSessionId = stored
    if (typeof raw.execution_generation === 'number') next.executionGeneration = raw.execution_generation
    if (typeof (raw.title ?? info.title) === 'string') next.title = raw.title ?? info.title
    for (const key of ['queue', 'queueHeld', 'turnAdmissionId', 'streamId', 'sawAssistantPayload', 'historyTail']) {
      if (raw[key] !== undefined) next[key] = raw[key]
    }

    if (Array.isArray(raw.chatMessages)) {
      next.messages = raw.chatMessages.slice()
    } else if (!Array.isArray(next.messages)) {
      next.messages = []
    }

    const revisionValue = read('revision')
    const infoRevision = typeof revisionValue === 'number' ? revisionValue : undefined
    const staleSnapshot = infoRevision !== undefined && typeof base.revision === 'number' &&
      infoRevision < base.revision
    if (!staleSnapshot) {
      const model = read('model')
      const provider = read('provider')
      if (typeof model === 'string') next.model = model || ''
      if (typeof provider === 'string') next.provider = provider || ''
      if (infoRevision !== undefined) {
        next.revision = typeof base.revision === 'number' ? Math.max(base.revision, infoRevision) : infoRevision
        if (typeof model === 'string' || typeof provider === 'string') next.modelRevision = infoRevision
      }
      const reasoningEffort = read('reasoning_effort', 'reasoningEffort')
      if (typeof reasoningEffort === 'string') {
        next.reasoningEffort = reasoningEffort
        next.reasoningEffortPending = false
      } else if (hasOwn(next, 'reasoningEffortPending') && next.reasoningEffortPending !== false) {
        next.reasoningEffortPending = true
      }
      const reasoningEffortWire = read('reasoning_effort_wire', 'reasoningEffortWire')
      if (typeof reasoningEffortWire === 'string') next.reasoningEffortWire = reasoningEffortWire
      const serviceTier = read('service_tier', 'serviceTier')
      if (typeof serviceTier === 'string') next.serviceTier = serviceTier
      const fast = read('fast')
      if (typeof fast === 'boolean') next.fast = fast
      const yolo = read('yolo')
      if (typeof yolo === 'boolean') next.yolo = yolo
      const personality = read('personality')
      if (typeof personality === 'string') next.personality = personality
    }
    const cwd = read('cwd')
    if (typeof cwd === 'string') next.cwd = cwd
    const branch = read('branch')
    if (typeof branch === 'string') next.branch = branch
    const usage = read('usage')
    if (isRecord(usage)) next.usage = usage

    const latest = previous ? resumeFields(previous) : undefined
    const busyChanged = busyChangedDuringResume(latest, existing?.baseline ?? undefined)
    const rawRunning = read('running')
    const snapshotRunning = typeof rawRunning === 'boolean'
      ? rawRunning
      : typeof base.busy === 'boolean' ? base.busy : false
    const busy = resolveResumedBusy(snapshotRunning, busyChanged)
    next.busy = busy

    if (raw.pending_approval || raw.pending_clarify || raw.pending_connection) {
      next.needsInput = true
    }
    const awaiting = Boolean(busy && !next.needsInput)
    if (hasOwn(next, 'awaitingResponse') || busy) next.awaitingResponse = awaiting
    if (hasOwn(next, 'turnLive') || busy) next.turnLive = busy
    if (hasOwn(next, 'adoptedRunningTurn') || busy) {
      next.adoptedRunningTurn = busy
    }
    const turnStartedAt = read('turn_started_at')
    if (busy) {
      const started = typeof raw.turnStartedAt === 'number' && raw.turnStartedAt > 0
        ? raw.turnStartedAt : typeof turnStartedAt === 'number' && turnStartedAt > 0
        ? turnStartedAt * 1000
        : typeof next.turnStartedAt === 'number' ? next.turnStartedAt : Date.now()
      if (hasOwn(next, 'turnStartedAt') || busy || started !== undefined) next.turnStartedAt = started
    } else if (hasOwn(next, 'turnStartedAt') || turnStartedAt !== undefined) {
      next.turnStartedAt = null
    }
    if (!busy && hasOwn(next, 'streamId')) next.streamId = null

    const entry = existing ?? {
      runtimeId,
      state: next,
      published: null,
      version: 0,
      pending: false,
      timer: null,
      storedId: stored,
      baseline: null,
    }
    if (!existing) {
      bucket.entries.set(runtimeId, entry)
      if (stored) bucket.stored.set(stored, runtimeId)
    }
    entry.baseline = resumeFields(next)
    this.commitState(bucket, entry, next)
    this.flush(bucket, entry, true)
  }

  /** 调注入的消息流 apply 并写回状态。 */
  event(profileInput: string, event: Record<string, any>): void {
    if (this.closed || !isRecord(event)) return
    const runtimeId = nonemptyText(event.session_id)
    if (!runtimeId) return
    const bucket = this.bucket(profileInput)
    const found = this.findEntry(bucket, runtimeId)
    const entry = found ?? this.ensureEntry(bucket, runtimeId, null)
    const previous = entry.state
    const applied = this.options.apply(previous, event)
    if (!isRecord(applied) || applied === previous) {
      const type = typeof event.type === 'string' ? event.type : ''
      if (entry.pending && (isInteractionEvent(type) || TERMINAL_TYPES.has(type))) {
        this.flush(bucket, entry, true)
      }
      return
    }
    this.commitState(bucket, entry, applied)
    if (isImmediateEvent(event, previous, entry.state)) {
      this.flush(bucket, entry, true)
    } else {
      this.schedule(bucket, entry)
    }
  }

  /** 合并调用方顶层 patch（交互/本地更新），立即发布。 */
  update(profileInput: string, id: string, patch: Record<string, any>): void {
    if (this.closed || !isRecord(patch) || typeof id !== 'string' || !id) return
    const bucket = this.bucket(profileInput)
    const found = this.findEntry(bucket, id)
    const entry = found ?? this.ensureEntry(bucket, id, storedFrom(patch) ?? null)
    const next = { ...entry.state, ...patch }
    this.commitState(bucket, entry, next)
    this.flush(bucket, entry, true)
  }

  /** 宿主内部读取；不打断增量合并窗口。 */
  peek(profile: string, id: string): State | undefined {
    const bucket = this.buckets.get(profile)
    return bucket && this.findEntry(bucket, id)?.state
  }

  /** 恢复的比较基线必须是 RPC 发出时，而非上一次收到快照时。 */
  beginResume(profile: string, id: string): void {
    const bucket = this.buckets.get(profile)
    const entry = bucket && this.findEntry(bucket, id)
    if (entry) entry.baseline = resumeFields(entry.state)
  }

  /** 返回完整状态快照与版本水位；存在待合并流式变化时先同步发布。 */
  read(profileInput: string, id: string): DesktopStateRead | null {
    if (this.closed || typeof id !== 'string' || !id) return null
    const bucket = this.buckets.get(canonicalProfile(profileInput))
    if (!bucket) return null
    const entry = this.findEntry(bucket, id)
    if (!entry) return null
    if (entry.pending || !entry.published) this.flush(bucket, entry, false)
    if (this.closed) return null
    const current = bucket.entries.get(entry.runtimeId)
    if (!current) return null
    return {
      profile: bucket.profile,
      session_id: current.runtimeId,
      stored_session_id: current.storedId,
      version: current.version,
      state: current.state,
    }
  }

  /** 断线销毁：取消全部待发布定时器并清空缓存。 */
  close(): void {
    if (this.closed) return
    this.closed = true
    for (const bucket of this.buckets.values()) {
      for (const entry of bucket.entries.values()) {
        this.options.evicted?.(bucket.profile, entry.runtimeId, entry.state)
        if (entry.timer !== null) clearTimeout(entry.timer)
        entry.timer = null
        entry.pending = false
      }
      bucket.entries.clear()
      bucket.stored.clear()
      bucket.evictedVersions.clear()
      bucket.cache.clear()
    }
    this.buckets.clear()
  }
}
