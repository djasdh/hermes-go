// Android 多消费者共享同一 Gateway viewer 的移动端宿主层。
// 只管理生命周期（消费者计数、恢复、释放、断线意图与 replay gap），
// 真正的 RPC、并发合并和协议状态缓存仍由调用方注入的官方 DesktopCore 完成。
import { canonicalProfile } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { BridgeError, isRecord } from './protocol.ts'

type Fields = Record<string, unknown>
type Requester = (method: string, params: Fields) => Promise<unknown>
type OperationMode = 'attach' | 'refresh' | 'reconnect'

type Holder = {
  state: 'pending' | 'active'
  promise?: Promise<unknown>
  resolve?: (value: unknown) => void
  reject?: (reason: unknown) => void
  settled?: boolean
}

type Operation = {
  epoch: number
  mode: OperationMode
  promise: Promise<Fields>
  resolve: (value: Fields) => void
  reject: (reason: unknown) => void
  settled: boolean
}

type Entry = {
  profile: string
  requestedId: string
  storedId: string
  runtimeId?: string
  resumeParams: Fields
  snapshot?: Fields
  subscriptionId?: string
  attached: boolean
  holders: Map<string, Holder>
  epoch: number
  op: Operation | null
  detaching: Promise<unknown> | null
  pendingEndReason?: string | null
  aliases: Set<string>
}

const RESUME_FIELDS = [
  'profile',
  'cols',
  'source',
  'lazy',
  'defer_history',
  'omit_messages',
  'eager_build',
  'close_on_disconnect',
  'inline_images',
] as const

const DEFAULT_RELEASE_END_REASON = 'tui_close'

function aliasKey(profile: string, id: string): string {
  return JSON.stringify([profile, id])
}

function requireConsumer(consumer: unknown): string {
  if (typeof consumer !== 'string' || !consumer) {
    throw new BridgeError('LEASE_INVALID_PARAMS', 'consumer 必须是非空字符串')
  }
  return consumer
}

function requireSessionId(params: Fields): string {
  const id = params.session_id
  if (typeof id !== 'string' || !id) {
    throw new BridgeError('LEASE_INVALID_PARAMS', 'params.session_id 必须是非空字符串')
  }
  return id
}

function releaseEndReason(params: Fields): string | null {
  if (!Object.prototype.hasOwnProperty.call(params, 'end_reason')) return DEFAULT_RELEASE_END_REASON
  const value = params.end_reason
  if (value === null || value === undefined) return null
  if (typeof value === 'string' && value.length > 0) return value
  throw new BridgeError('LEASE_INVALID_PARAMS', 'end_reason 必须是字符串或 null')
}

function isStaleLeaseError(error: unknown): boolean {
  return error instanceof BridgeError
    && (error.code === 'LEASE_STALE' || error.code === 'LEASE_SUSPENDED' || error.code === 'LEASE_CLOSED')
}

function cloneResumeParams(params: Fields): Fields {
  const copy: Fields = { ...params }
  delete copy.end_reason
  return copy
}

function adoptResumeParams(params: Fields, storedId: string): Fields {
  const copy: Fields = { session_id: storedId }
  for (const key of RESUME_FIELDS) {
    if (params[key] !== undefined) copy[key] = params[key]
  }
  return copy
}

/**
 * 一个实例对应一条 Bridge 连接；所有索引都是实例私有的，同 sid 在其他连接/后端互不影响。
 * 消费者以字符串标识，可以同时持有多个会话；同一消费者对同一会话重复注册只计一次。
 */
export class DesktopLeases {
  private readonly entries = new Set<Entry>()
  private readonly aliases = new Map<string, Entry>()
  private readonly request: Requester
  private closed = false
  private reconnectRun: Promise<void> | null = null

  constructor(request: Requester) {
    this.request = request
  }

  /** 获取共享 viewer；首个消费者触发 session.resume，其余复用同一快照。 */
  async acquire(consumer: string, params: Record<string, unknown>): Promise<unknown> {
    this.assertOpen()
    requireConsumer(consumer)
    const sessionId = requireSessionId(params)
    const profile = canonicalProfile(params.profile)
    let entry = this.find(profile, sessionId)
    if (!entry) entry = this.createEntry(profile, sessionId, cloneResumeParams(params))

    const existing = entry.holders.get(consumer)
    if (existing) {
      if (existing.state === 'pending' && existing.promise) return existing.promise
      if (entry.attached && entry.snapshot && !entry.op && !entry.detaching) return entry.snapshot
      return this.ensureAttached(entry, 'attach')
    }

    if (entry.attached && entry.snapshot && !entry.op && !entry.detaching) {
      entry.holders.set(consumer, { state: 'active' })
      return entry.snapshot
    }

    let resolveHolder!: (value: unknown) => void
    let rejectHolder!: (reason: unknown) => void
    const promise = new Promise<unknown>((resolve, reject) => {
      resolveHolder = resolve
      rejectHolder = reject
    })
    const holder: Holder = {
      state: 'pending',
      promise,
      resolve: resolveHolder,
      reject: rejectHolder,
      settled: false,
    }
    entry.holders.set(consumer, holder)
    void this.completeAcquire(entry, consumer, holder)
    return promise
  }

  /** 接管外部已经完成的 create/resume 快照，不再重复发 RPC。 */
  adopt(consumer: string, params: Record<string, unknown>, snapshot: Record<string, unknown>): void {
    if (this.closed) return
    requireConsumer(consumer)
    if (!isRecord(snapshot)) {
      throw new BridgeError('LEASE_INVALID_SNAPSHOT', 'adopt 需要对象快照')
    }
    const profile = canonicalProfile(params.profile)
    const paramsId = typeof params.session_id === 'string' && params.session_id ? params.session_id : undefined
    const normalized = this.normalizeSnapshot(snapshot, paramsId)
    const storedId = normalized.storedId ?? paramsId ?? normalized.runtimeId

    const candidates: Entry[] = []
    for (const id of [paramsId, storedId, normalized.runtimeId]) {
      if (!id) continue
      const found = this.find(profile, id)
      if (found && !candidates.includes(found)) candidates.push(found)
    }
    let entry = candidates[0]
    if (!entry) {
      entry = this.createEntry(profile, paramsId ?? storedId, adoptResumeParams(params, storedId))
      entry.storedId = storedId
      this.addAlias(entry, profile, storedId)
      this.addAlias(entry, profile, normalized.runtimeId)
      if (paramsId) this.addAlias(entry, profile, paramsId)
    } else {
      if (paramsId) this.addAlias(entry, profile, paramsId)
      this.addAlias(entry, profile, storedId)
      this.addAlias(entry, profile, normalized.runtimeId)
    }

    // 新到的外部快照覆盖旧订阅；旧的暂停/重连结果不得再写回这个条目。
    entry.epoch += 1
    const oldOp = entry.op
    entry.op = null
    this.applySnapshot(entry, snapshot, storedId)
    entry.detaching = null
    entry.pendingEndReason = undefined

    const existing = entry.holders.get(consumer)
    if (existing) {
      if (existing.state === 'pending') {
        existing.state = 'active'
        this.settleHolder(existing, true, entry.snapshot)
      }
    } else {
      entry.holders.set(consumer, { state: 'active' })
    }
    if (oldOp) this.resolveOperation(oldOp, entry.snapshot ?? snapshot)
  }

  /** 消费者释放；仅最后一个消费者离开时发送 session.detach。 */
  async release(consumer: string, params: Record<string, unknown>): Promise<unknown> {
    if (this.closed) return undefined
    requireConsumer(consumer)
    const sessionId = requireSessionId(params)
    const profile = canonicalProfile(params.profile)
    const entry = this.find(profile, sessionId)
    if (!entry) return undefined
    const holder = entry.holders.get(consumer)
    if (!holder) return undefined

    const endReason = releaseEndReason(params)
    entry.holders.delete(consumer)
    if (entry.holders.size > 0) return undefined
    entry.pendingEndReason = endReason

    if (entry.op) {
      try {
        await entry.op.promise
      } catch {
        // 恢复失败时没有留下可用的 viewer；后续清理仍按空状态处理。
      }
    }
    if (this.closed || !this.entries.has(entry)) return undefined
    if (entry.holders.size > 0) return undefined
    if (entry.detaching) return await entry.detaching
    return await this.detachEntry(entry, entry.pendingEndReason ?? null)
  }

  /** 该 Profile 下是否存在已获得（含断线保留意图）的租约；stored/runtime ID 均可。 */
  has(profile: string, id: string): boolean {
    if (this.closed || typeof id !== 'string' || !id) return false
    const entry = this.find(canonicalProfile(profile), id)
    if (!entry) return false
    for (const holder of entry.holders.values()) {
      if (holder.state === 'active') return true
    }
    return false
  }

  /** 断线：保留消费者意图，丢弃当前连接上已经失效的订阅与快照。 */
  suspend(): void {
    if (this.closed) return
    this.reconnectRun = null
    for (const entry of [...this.entries]) {
      entry.epoch += 1
      entry.attached = false
      entry.subscriptionId = undefined
      entry.snapshot = undefined
      entry.pendingEndReason = undefined
      const op = entry.op
      entry.op = null
      if (op) this.rejectOperation(op, new BridgeError('LEASE_SUSPENDED', '连接已断开，恢复已取消'))
      // 旧连接上的 detach 不再阻塞新连接；其迟到结果也不能修改条目状态。
      entry.detaching = null
      for (const [consumer, holder] of [...entry.holders]) {
        if (holder.state !== 'pending') continue
        entry.holders.delete(consumer)
        this.settleHolder(holder, false, new BridgeError('LEASE_SUSPENDED', '连接已断开，获取已取消'))
      }
      this.cleanupEntryIfEmpty(entry)
    }
  }

  /** 重连后按持久 stored ID 自动恢复仍有消费者意图的会话。 */
  async reconnect(): Promise<void> {
    if (this.closed) return
    if (this.reconnectRun) return this.reconnectRun
    const run = this.runReconnect()
    this.reconnectRun = run
    try {
      await run
    } finally {
      if (this.reconnectRun === run) this.reconnectRun = null
    }
  }

  /** session.replay_gap：对匹配会话重新获取权威快照，不改动消费者计数。 */
  async gap(profile: string, id: string): Promise<void> {
    if (this.closed || typeof id !== 'string' || !id) return
    const entry = this.find(canonicalProfile(profile), id)
    if (!entry || entry.holders.size === 0) return
    try {
      await this.ensureAttached(entry, 'refresh')
    } catch (error) {
      if (this.closed || isStaleLeaseError(error)) return
      throw error
    }
  }

  /** 关闭宿主：只清本地状态，不再进行任何网络调用。 */
  close(): void {
    if (this.closed) return
    this.closed = true
    this.reconnectRun = null
    for (const entry of [...this.entries]) {
      entry.epoch += 1
      const op = entry.op
      entry.op = null
      if (op) this.rejectOperation(op, new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭'))
      for (const holder of entry.holders.values()) {
        if (holder.state === 'pending') {
          this.settleHolder(holder, false, new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭'))
        }
      }
      entry.holders.clear()
      entry.attached = false
      entry.subscriptionId = undefined
      entry.snapshot = undefined
      entry.detaching = null
      entry.pendingEndReason = undefined
      entry.aliases.clear()
    }
    this.entries.clear()
    this.aliases.clear()
  }

  private assertOpen(): void {
    if (this.closed) throw new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭')
  }

  private createEntry(profile: string, requestedId: string, resumeParams: Fields): Entry {
    const entry: Entry = {
      profile,
      requestedId,
      storedId: requestedId,
      resumeParams,
      attached: false,
      holders: new Map(),
      epoch: 0,
      op: null,
      detaching: null,
      aliases: new Set(),
    }
    this.entries.add(entry)
    this.addAlias(entry, profile, requestedId)
    return entry
  }

  private find(profile: string, id: string): Entry | undefined {
    const entry = this.aliases.get(aliasKey(profile, id))
    return entry && this.entries.has(entry) ? entry : undefined
  }

  private addAlias(entry: Entry, profile: string, id: string): void {
    if (!id) return
    const key = aliasKey(profile, id)
    entry.aliases.add(key)
    this.aliases.set(key, entry)
  }

  private removeAlias(entry: Entry, profile: string, id: string): void {
    const key = aliasKey(profile, id)
    if (this.aliases.get(key) !== entry) return
    this.aliases.delete(key)
    entry.aliases.delete(key)
  }

  private removeEntry(entry: Entry): void {
    if (!this.entries.delete(entry)) return
    for (const key of [...entry.aliases]) {
      if (this.aliases.get(key) === entry) this.aliases.delete(key)
    }
    entry.aliases.clear()
  }

  private cleanupEntryIfEmpty(entry: Entry): void {
    if (!this.entries.has(entry)) return
    if (entry.holders.size > 0 || entry.op || entry.detaching) return
    // 刚恢复成功但消费者已在等待期间释放：保留别名占位到 release 完成 detach，
    // 避免同一订阅 ID 被复用时新的 resume 抢在旧 detach 之前发出。
    if (entry.attached && entry.subscriptionId) return
    this.removeEntry(entry)
  }

  private normalizeSnapshot(
    raw: unknown,
    fallbackStoredId: string | undefined,
  ): { snapshot: Fields; runtimeId: string; storedId?: string; subscriptionId?: string } {
    if (!isRecord(raw)) {
      throw new BridgeError('LEASE_INVALID_SNAPSHOT', 'session.resume 未返回对象快照')
    }
    const runtimeId = raw.session_id
    if (typeof runtimeId !== 'string' || !runtimeId) {
      throw new BridgeError('LEASE_INVALID_SNAPSHOT', 'session.resume 快照缺少 session_id')
    }
    const storedRaw = raw.stored_session_id
    const storedId = typeof storedRaw === 'string' && storedRaw
      ? storedRaw
      : fallbackStoredId
    const subRaw = raw.subscription_id
    const subscriptionId = typeof subRaw === 'string' && subRaw ? subRaw : undefined
    return { snapshot: raw, runtimeId, storedId, subscriptionId }
  }

  private applySnapshot(entry: Entry, raw: Fields, fallbackStoredId = entry.storedId): Fields {
    const normalized = this.normalizeSnapshot(raw, fallbackStoredId)
    const oldRuntime = entry.runtimeId
    const oldStored = entry.storedId
    entry.storedId = normalized.storedId ?? oldStored
    if (entry.storedId !== oldStored) this.addAlias(entry, entry.profile, entry.storedId)

    if (oldRuntime && oldRuntime !== normalized.runtimeId) {
      if (oldRuntime !== entry.requestedId && oldRuntime !== entry.storedId && oldRuntime !== oldStored) {
        this.removeAlias(entry, entry.profile, oldRuntime)
      }
    }
    entry.runtimeId = normalized.runtimeId
    this.addAlias(entry, entry.profile, normalized.runtimeId)

    const nextSubscription = normalized.subscriptionId
      ?? (oldRuntime === normalized.runtimeId ? entry.subscriptionId : undefined)
    entry.snapshot = normalized.snapshot
    entry.subscriptionId = nextSubscription
    entry.attached = true
    return normalized.snapshot
  }

  private resumeParamsFor(entry: Entry): Fields {
    const params = cloneResumeParams(entry.resumeParams)
    params.session_id = entry.storedId || entry.requestedId
    return params
  }

  private ensureAttached(entry: Entry, mode: OperationMode): Promise<Fields> {
    if (mode === 'attach' && entry.attached && entry.snapshot && !entry.op && !entry.detaching) {
      return Promise.resolve(entry.snapshot)
    }
    if (entry.op) return entry.op.promise
    return this.startOperation(entry, mode)
  }

  private startOperation(entry: Entry, mode: OperationMode): Promise<Fields> {
    let resolve!: (value: Fields) => void
    let reject!: (reason: unknown) => void
    const promise = new Promise<Fields>((res, rej) => {
      resolve = res
      reject = rej
    })
    const operation: Operation = {
      epoch: entry.epoch,
      mode,
      promise,
      resolve,
      reject,
      settled: false,
    }
    entry.op = operation
    const detaching = entry.detaching
    void this.runOperation(entry, operation, detaching)
    return promise
  }

  private async runOperation(entry: Entry, operation: Operation, detaching: Promise<unknown> | null): Promise<void> {
    try {
      if (detaching) {
        try {
          await detaching
        } catch {
          // 旧 detach 失败不阻挡重新恢复；订阅若仍在服务端会被本次 resume 复用/接管。
        }
      }
      if (this.closed) throw new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭')
      if (entry.epoch !== operation.epoch || !this.entries.has(entry)) {
        if (this.entries.has(entry) && entry.attached && entry.snapshot) {
          this.resolveOperation(operation, entry.snapshot)
          return
        }
        throw new BridgeError('LEASE_STALE', '租约已被暂停或替换')
      }
      if (operation.mode === 'attach' && entry.attached && entry.snapshot) {
        this.resolveOperation(operation, entry.snapshot)
        return
      }

      const raw = await this.request('session.resume', this.resumeParamsFor(entry))
      if (this.closed) throw new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭')
      if (entry.epoch !== operation.epoch || !this.entries.has(entry)) {
        if (this.entries.has(entry) && entry.attached && entry.snapshot) {
          this.resolveOperation(operation, entry.snapshot)
          return
        }
        throw new BridgeError('LEASE_STALE', '租约已被暂停或替换')
      }
      const snapshot = this.applySnapshot(entry, raw as Fields)
      this.resolveOperation(operation, snapshot)
    } catch (error) {
      this.rejectOperation(operation, error)
    } finally {
      if (entry.op === operation) entry.op = null
      this.cleanupEntryIfEmpty(entry)
    }
  }

  private async completeAcquire(entry: Entry, consumer: string, holder: Holder): Promise<void> {
    try {
      const snapshot = await this.ensureAttached(entry, 'attach')
      if (this.closed) {
        this.settleHolder(holder, false, new BridgeError('LEASE_CLOSED', 'DesktopLeases 已关闭'))
        return
      }
      if (entry.holders.get(consumer) === holder) holder.state = 'active'
      this.settleHolder(holder, true, snapshot)
    } catch (error) {
      if (entry.holders.get(consumer) === holder) entry.holders.delete(consumer)
      this.settleHolder(holder, false, error)
      this.cleanupEntryIfEmpty(entry)
    }
  }

  private detachEntry(entry: Entry, endReason: string | null): Promise<unknown> {
    if (entry.detaching) return entry.detaching
    const runtimeId = entry.runtimeId
    const subscriptionId = entry.subscriptionId
    const canDetach = entry.attached && Boolean(runtimeId) && Boolean(subscriptionId)

    entry.epoch += 1
    entry.attached = false
    entry.subscriptionId = undefined
    entry.snapshot = undefined
    entry.pendingEndReason = undefined
    if (!canDetach) {
      this.cleanupEntryIfEmpty(entry)
      return Promise.resolve(undefined)
    }

    const params: Fields = {
      session_id: runtimeId as string,
      subscription_id: subscriptionId as string,
    }
    if (endReason !== null) params.end_reason = endReason

    let resolve!: (value: unknown) => void
    let reject!: (reason: unknown) => void
    const promise = new Promise<unknown>((res, rej) => {
      resolve = res
      reject = rej
    })
    entry.detaching = promise
    void (async () => {
      try {
        const result = await this.request('session.detach', params)
        resolve(result)
      } catch (error) {
        reject(error)
      } finally {
        if (entry.detaching === promise) entry.detaching = null
        this.cleanupEntryIfEmpty(entry)
      }
    })()
    return promise
  }

  private async runReconnect(): Promise<void> {
    const targets = [...this.entries].filter(
      (entry) => entry.holders.size > 0 && (!entry.attached || !entry.snapshot),
    )
    const errors: unknown[] = []
    await Promise.all(targets.map(async (entry) => {
      try {
        if (this.closed || entry.holders.size === 0) return
        if (entry.attached && entry.snapshot && !entry.op) return
        await this.ensureAttached(entry, 'reconnect')
      } catch (error) {
        if (this.closed || isStaleLeaseError(error)) return
        errors.push(error)
      }
    }))
    if (errors.length > 0) throw errors[0]
  }

  private settleHolder(holder: Holder, ok: boolean, value: unknown): void {
    if (holder.settled) return
    holder.settled = true
    if (ok) holder.resolve?.(value)
    else holder.reject?.(value)
  }

  private settleOperation(operation: Operation, ok: boolean, value: unknown): void {
    if (operation.settled) return
    operation.settled = true
    if (ok) operation.resolve(value as Fields)
    else operation.reject(value)
  }

  private resolveOperation(operation: Operation, snapshot: Fields): void {
    this.settleOperation(operation, true, snapshot)
  }

  private rejectOperation(operation: Operation, error: unknown): void {
    this.settleOperation(operation, false, error)
  }
}
