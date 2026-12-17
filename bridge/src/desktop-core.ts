import { randomUUID } from 'node:crypto'
import { canonicalProfile, canonicalSessionKey } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { DesktopSession } from './desktop-session.ts'
import { DesktopStream } from './desktop-stream.ts'
import { BridgeError, isRecord } from './protocol.ts'
import type { GatewayClient } from './official.ts'

type Fields = Record<string, unknown>
type Barrier = {
  frames: Array<{ event: Fields; profile: string | undefined }>
  bytes: number
  readers: number
  epoch?: string
  sequence?: number
}

const isResume = (method: string) => method === 'session.resume' || method === 'session.activate'

/** 一个连接拥有一个实例。客户端的 instanceId 可能在两次连接间复用，不能作为并发请求的隔离键。 */
export class DesktopCore {
  private readonly sessions = new DesktopSession(randomUUID())
  private readonly stream = new DesktopStream()
  private readonly barriers = new Map<string, Barrier>()
  /** 仅成功结算的快照写入归属；同 sid 可有多个 Profile，失败/被拒请求不得污染。 */
  private readonly sessionProfiles = new Map<string, Set<string>>()
  /** replay_epoch 精确归属：同 sid 多 Profile 时据此消歧，不按最近请求猜测。 */
  private readonly replayProfiles = new Map<string, { sessionId: string; profile: string }>()
  private closed = false

  constructor(private readonly client: GatewayClient, private readonly publish: (event: Fields, profile?: string) => void,
    private readonly snapshot?: (profile: string, raw: Fields, page?: Fields | null) => void,
    private readonly prefetch?: (params: Fields) => Promise<Fields | null>) {}

  close(): void {
    this.closed = true
    this.barriers.clear()
    this.sessionProfiles.clear()
    this.replayProfiles.clear()
  }

  /** 唯一候选返回归属；无候选 null；多候选 undefined（歧义，不猜测）。 */
  private barrierProfile(sessionId: string): string | null | undefined {
    let found: string | undefined
    for (const key of this.barriers.keys()) {
      try {
        const [profile, sid] = JSON.parse(key) as [unknown, unknown]
        if (sid !== sessionId || typeof profile !== 'string') continue
        if (found !== undefined && found !== profile) return undefined
        found = profile
      } catch {
        // 非法键不参与路由
      }
    }
    return found ?? null
  }

  /**
   * 对齐官方 normalizeCanonicalEvent：事件自带 profile 优先，已知 replay_epoch
   * 精确归属。无唯一候选时返回 undefined，不能写入任何 Profile 的协议状态。
   */
  routeProfile(event: Fields): string | undefined {
    if (typeof event.profile === 'string' && event.profile) return canonicalProfile(event.profile)
    const sessionId = event.session_id
    if (typeof sessionId !== 'string' || !sessionId) return 'default'
    const epoch = event.replay_epoch
    if (typeof epoch === 'string' && epoch) {
      const owner = this.replayProfiles.get(epoch)
      if (owner && owner.sessionId === sessionId) return owner.profile
    }
    const barrier = this.barrierProfile(sessionId)
    if (barrier === undefined) return undefined
    if (barrier !== null) return barrier
    const profiles = this.sessionProfiles.get(sessionId)
    if (profiles === undefined || profiles.size === 0) return 'default'
    return profiles.size === 1 ? [...profiles][0] : undefined
  }

  event(event: Fields): void {
    if (this.closed) return
    const profile = this.routeProfile(event)
    const key = canonicalSessionKey(event.session_id, profile)
    const barrier = this.barriers.get(key)
    if (barrier) {
      barrier.bytes += Buffer.byteLength(JSON.stringify(event))
      if (barrier.frames.length < 1024 && barrier.bytes <= 2 ** 20) {
        // 归属在缓存时固定，释放时不再重新解析全局映射。
        barrier.frames.push({ event, profile })
        return
      }
      // 极慢的恢复不能无限缓存。继续发布实时帧，让迟到的快照失效。
      this.release(key, barrier)
    }
    this.forward(event, profile)
  }

  private forward(event: Fields, profile: string | undefined): void {
    if (profile === undefined) return this.publish(event, undefined)
    // 控制帧不属于文本流，尤其不能让终态过滤丢失授权结算和重放缺口通知。
    const type = String(event.type)
    const filtered = type.startsWith('message.') || type.startsWith('tool.') || type.startsWith('reasoning.') || type === 'session.info'
      || type === 'approval.request' || type === 'clarify.request'
      ? this.stream.accept(event, profile) : event
    if (!filtered) return
    if (typeof filtered.session_id === 'string' && isRecord(filtered.payload)) {
      // 非法 pending 元素不能进入 Desktop 的 pending 投影。
      if (!Array.isArray(filtered.payload.pending) || filtered.payload.pending.every(isRecord)) {
        this.sessions.event(filtered, profile)
      }
    }
    this.publish(filtered, profile)
  }

  private release(key: string, barrier: Barrier): void {
    this.barriers.delete(key)
    for (const frame of barrier.frames) {
      const { event, profile } = frame
      if (barrier.epoch && event.replay_epoch === barrier.epoch && typeof event.seq === 'number'
        && event.seq <= (barrier.sequence ?? -1)) continue
      this.forward(event, profile)
    }
  }

  /** 官方 holdAttach 只有一个槽，且只比较 sid；移动端多个 Profile/通知可并发恢复。 */
  private hold(key: string, afterReply: Array<() => void>): Barrier {
    const barrier = this.barriers.get(key) ?? { frames: [], bytes: 0, readers: 0 }
    this.barriers.set(key, barrier)
    barrier.readers++
    afterReply.push(() => {
      if (--barrier.readers === 0 && this.barriers.get(key) === barrier) this.release(key, barrier)
    })
    return barrier
  }

  holdViewer(params: Fields, afterReply: Array<() => void>) {
    if (typeof params.session_id === 'string') {
      this.hold(canonicalSessionKey(params.session_id, params.profile), afterReply)
    }
  }

  async request(method: string, params: Fields, timeout: number | undefined,
    afterReply: Array<() => void>): Promise<unknown> {
    const initial = isResume(method) && typeof params.session_id === 'string'
      ? this.hold(canonicalSessionKey(params.session_id, params.profile), afterReply) : undefined
    const send = async (wire: string, prepared: Fields) => {
      if (this.closed) throw new BridgeError('DISCONNECTED', '连接已关闭')
      const profile = canonicalProfile(prepared.profile)
      const key = canonicalSessionKey(prepared.session_id, profile)
      const barrier = isResume(wire) && typeof prepared.session_id === 'string'
        ? initial ?? this.hold(key, afterReply) : undefined
      const page = barrier && this.prefetch?.(prepared).catch(() => null)
      const result = await this.client.request(wire, prepared, timeout)
      const prefetched = page && await page
      if (this.closed) throw new BridgeError('DISCONNECTED', '连接已切换')
      if (barrier && this.barriers.get(key) !== barrier) {
        throw new BridgeError('STALE_SNAPSHOT', '恢复期间事件缓存已满，请重新加载会话')
      }
      if ((isResume(wire) || wire === 'session.create') && isRecord(result) && typeof result.session_id === 'string') {
        if (!this.stream.restore(result, profile)) {
          throw new BridgeError('STALE_SNAPSHOT', '会话已有更新，请重新加载')
        }
        // 仅成功结算的快照建立归属；失败/被拒请求不得污染后续事件路由。
        const profiles = this.sessionProfiles.get(result.session_id) ?? new Set<string>()
        profiles.add(profile)
        this.sessionProfiles.set(result.session_id, profiles)
        if (typeof result.replay_epoch === 'string' && result.replay_epoch) {
          this.replayProfiles.set(result.replay_epoch, { sessionId: result.session_id, profile })
        }
        if (barrier && result.session_id === prepared.session_id && typeof result.replay_epoch === 'string'
          && typeof result.last_sequence === 'number') {
          barrier.epoch = result.replay_epoch
          barrier.sequence = result.last_sequence
        }
        // JsonRpcChannel 已在结果回调前投递 open_requests；这里只恢复协议状态，避免二次投递。
        this.snapshot?.(profile, result, prefetched)
      }
      return result
    }
    return this.sessions.request(method, params, send)
  }
}
