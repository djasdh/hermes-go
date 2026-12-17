import { randomUUID } from 'node:crypto'
import { canonicalProfile, canonicalSessionKey } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { DesktopSession } from './desktop-session.ts'
import { DesktopStream } from './desktop-stream.ts'
import { BridgeError, isRecord } from './protocol.ts'
import type { GatewayClient } from './official.ts'

type Fields = Record<string, unknown>
type Barrier = { frames: Fields[]; bytes: number; readers: number; epoch?: string; sequence?: number }

const isResume = (method: string) => method === 'session.resume' || method === 'session.activate'

/** 一个连接拥有一个实例。客户端的 instanceId 可能在两次连接间复用，不能作为并发请求的隔离键。 */
export class DesktopCore {
  private readonly sessions = new DesktopSession(randomUUID())
  private readonly stream = new DesktopStream()
  private readonly barriers = new Map<string, Barrier>()
  /** 官方网关事件不带 profile；请求/快照声明的归属在此记住，供事件路由复用。 */
  private readonly sessionProfiles = new Map<string, string>()
  private closed = false

  constructor(private readonly client: GatewayClient, private readonly publish: (event: Fields) => void) {}

  close(): void {
    this.closed = true
    this.barriers.clear()
    this.sessionProfiles.clear()
  }

  /** 对齐官方 normalizeCanonicalEvent：事件自带 profile 优先，否则按会话归属解析。 */
  private routeProfile(event: Fields): string {
    if (typeof event.profile === 'string' && event.profile) return canonicalProfile(event.profile)
    const sessionId = event.session_id
    return typeof sessionId === 'string' && sessionId
      ? this.sessionProfiles.get(sessionId) ?? 'default'
      : 'default'
  }

  /** 请求与快照的 profile 声明即会话归属；恢复期的事件早于快照到达，必须提前记住。 */
  private remember(fields: Fields): void {
    const sessionId = fields.session_id
    if (typeof sessionId === 'string' && sessionId && typeof fields.profile === 'string' && fields.profile) {
      this.sessionProfiles.set(sessionId, canonicalProfile(fields.profile))
    }
  }

  event(event: Fields): void {
    if (this.closed) return
    const profile = this.routeProfile(event)
    const key = canonicalSessionKey(event.session_id, profile)
    const barrier = this.barriers.get(key)
    if (barrier) {
      barrier.bytes += Buffer.byteLength(JSON.stringify(event))
      if (barrier.frames.length < 1024 && barrier.bytes <= 2 ** 20) {
        barrier.frames.push(event)
        return
      }
      // 极慢的恢复不能无限缓存。继续发布实时帧，让迟到的快照失效。
      this.release(key, barrier)
    }
    this.forward(event, profile)
  }

  private forward(event: Fields, profile: string): void {
    // 控制帧不属于文本流，尤其不能让终态过滤丢失授权结算和重放缺口通知。
    const type = String(event.type)
    const filtered = type.startsWith('message.') || type.startsWith('tool.') || type === 'session.info'
      || type === 'approval.request' || type === 'clarify.request'
      ? this.stream.accept(event, profile) : event
    if (!filtered) return
    if (typeof filtered.session_id === 'string' && isRecord(filtered.payload)) {
      // 非法 pending 元素不能进入 Desktop 的 pending 投影。
      if (!Array.isArray(filtered.payload.pending) || filtered.payload.pending.every(isRecord)) {
        this.sessions.event(filtered, profile)
      }
    }
    this.publish(filtered)
  }

  private release(key: string, barrier: Barrier): void {
    this.barriers.delete(key)
    for (const event of barrier.frames) {
      if (barrier.epoch && event.replay_epoch === barrier.epoch && typeof event.seq === 'number'
        && event.seq <= (barrier.sequence ?? -1)) continue
      this.forward(event, this.routeProfile(event))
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

  async request(method: string, params: Fields, timeout: number | undefined, desktop: boolean,
    afterReply: Array<() => void>): Promise<unknown> {
    this.remember(params)
    const initial = isResume(method) && typeof params.session_id === 'string'
      ? this.hold(canonicalSessionKey(params.session_id, params.profile), afterReply) : undefined
    const send = async (wire: string, prepared: Fields) => {
      if (this.closed) throw new BridgeError('DISCONNECTED', '连接已关闭')
      this.remember(prepared)
      const profile = canonicalProfile(prepared.profile)
      const key = canonicalSessionKey(prepared.session_id, profile)
      const barrier = isResume(wire) && typeof prepared.session_id === 'string'
        ? initial ?? this.hold(key, afterReply) : undefined
      const result = await this.client.request(wire, prepared, timeout)
      if (this.closed) throw new BridgeError('DISCONNECTED', '连接已切换')
      if (barrier && this.barriers.get(key) !== barrier) {
        throw new BridgeError('STALE_SNAPSHOT', '恢复期间事件缓存已满，请重新加载会话')
      }
      if ((isResume(wire) || wire === 'session.create') && isRecord(result) && typeof result.session_id === 'string') {
        if (!this.stream.restore(result, profile)) {
          throw new BridgeError('STALE_SNAPSHOT', '会话已有更新，请重新加载')
        }
        if (barrier && result.session_id === prepared.session_id && typeof result.replay_epoch === 'string'
          && typeof result.last_sequence === 'number') {
          barrier.epoch = result.replay_epoch
          barrier.sequence = result.last_sequence
        }
        // JsonRpcChannel 已在结果回调前投递 open_requests；这里只恢复协议状态，避免二次投递。
        if (!desktop) this.sessions.observeSnapshot(wire, prepared, result)
      }
      return result
    }
    if (desktop) return this.sessions.request(method, params, send)
    if (isResume(method) && typeof params.session_id === 'string') {
      return this.sessions.resume(`gateway:${method}`, params, () => send(method, params))
    }
    return send(method, params)
  }
}
