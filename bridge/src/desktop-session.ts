// 连接级官方 Desktop 协议适配：复用锁定版 CanonicalDesktopProtocol 与
// singleFlightSessionResume，不自行实现协议状态机或合并语义。
import {
  CanonicalDesktopProtocol,
  canonicalProfile,
  splitRewindSubmit,
} from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { singleFlightSessionResume } from '../../third_party/hermes-desktop/single-flight-resume.ts'

type DesktopEvent = Parameters<CanonicalDesktopProtocol['event']>[0]

/**
 * `method` 中冒号前的部分用于隔离调用模式（例如内部 request 与 gateway.request
 * 的结果形状不同，后者传 `gateway:session.resume`）。resume 的两种 wire 等价方法
 * 归一到 session.resume，同时保留模式前缀。
 */
function resumeMode(method: string): string {
  const separator = method.lastIndexOf(':')
  const prefix = separator === -1 ? '' : method.slice(0, separator + 1)
  const base = separator === -1 ? method : method.slice(separator + 1)

  return `${prefix}${base === 'session.activate' ? 'session.resume' : base}`
}

/** 喂入 observeSnapshot 时把网关模式前缀还原为官方协议认识的方法名。 */
function snapshotMethod(method: string): string {
  const separator = method.lastIndexOf(':')
  const base = separator === -1 ? method : method.slice(separator + 1)

  return base === 'session.create' || base === 'session.resume' || base === 'session.activate'
    ? base
    : method
}

/** 只克隆事件外壳与 payload 顶层；官方协议只会改写这两个层级的字段。 */
function cloneEvent(event: Record<string, unknown>, profile: string): DesktopEvent {
  const payload = event.payload
  const clonedPayload = Array.isArray(payload)
    ? [...payload]
    : payload !== null && typeof payload === 'object'
      ? { ...(payload as Record<string, unknown>) }
      : payload

  return {
    ...event,
    profile: canonicalProfile(profile),
    ...(payload !== undefined ? { payload: clonedPayload } : {}),
  } as DesktopEvent
}

/** 一个实例对应一个 Bridge 连接；协议状态与单飞合并都以该连接为边界。 */
export class DesktopSession {
  private readonly connectionId: string
  private readonly protocol = new CanonicalDesktopProtocol()

  constructor(connectionId: string) {
    this.connectionId = connectionId
  }

  /**
   * 同步转发已过滤的事件到官方协议。不修改调用方对象，profile 以参数为准。
   */
  event(event: Record<string, unknown>, profile: string): void {
    if (
      typeof event.type !== 'string' ||
      typeof event.session_id !== 'string' ||
      event.payload === null ||
      event.payload === undefined ||
      typeof event.payload !== 'object'
    ) {
      return
    }

    this.protocol.event(cloneEvent(event, profile))
  }

  /**
   * 让现有 gateway.request 的创建/恢复结果进入官方协议，但不改写原快照。
   * 浅拷贝即可隔离官方内部写入的 pending_submissions 等顶层字段。
   */
  observeSnapshot(
    method: string,
    params: Record<string, unknown>,
    snapshot: Record<string, unknown>,
  ): void {
    const clone = Array.isArray(snapshot) ? [...snapshot] : { ...snapshot }
    this.protocol.result(snapshotMethod(method), { ...params }, clone)
  }

  request(
    method: string,
    params: Record<string, unknown>,
    send: (wire: string, prepared: Record<string, unknown>) => Promise<unknown>,
  ): Promise<unknown> {
    return this.executeRequest({ ...params }, method, send)
  }

  private async executeRequest(
    input: Record<string, unknown>,
    method: string,
    send: (wire: string, prepared: Record<string, unknown>) => Promise<unknown>,
  ): Promise<unknown> {
    const local = this.protocol.localAnswer(method, input)

    if (local !== undefined) {
      return local
    }

    // 编辑/重新生成/恢复旧消息：截断前缀先走官方 rewind 变更，再提交。
    if (method === 'prompt.submit') {
      const split = splitRewindSubmit(input)

      if (split) {
        if (split.rewind) {
          await this.executeRequest({ ...split.rewind }, 'session.rewind', send)
        }

        return this.executeRequest({ ...split.submit }, 'prompt.submit', send)
      }
    }

    if (method === 'session.resume' || method === 'session.activate') {
      return this.resume(method, input, () => this.execute(method, input, send))
    }

    return this.execute(method, input, send)
  }

  /**
   * 仅封装 singleFlight 逻辑：同连接、同 Profile、同会话、同模式与同消息语义合并，
   * 其他 Profile、连接、模式与语义保持独立。供内部 request 与现有 gateway.request 路径共用。
   */
  async resume<T>(
    method: string,
    params: Record<string, unknown>,
    run: () => Promise<T>,
  ): Promise<T> {
    // 按标题、工作区等条件恢复可能命中不同会话；附带其他参数的请求保留各自语义。
    if (typeof params.session_id !== 'string' || !params.session_id ||
      Object.keys(params).some(key => !['session_id', 'profile', 'omit_messages'].includes(key))) return run()
    const profile = canonicalProfile(params.profile)
    // 官方 singleFlight 以连接 + 传入的 stored id 作为键，因此把模式、Profile、会话
    // 组合进 stored id；同时仍把真实连接与 Profile 交给 scope，保持连接隔离。
    const flightKey = JSON.stringify([resumeMode(method), profile, params.session_id])

    return singleFlightSessionResume(flightKey, run, {
      requiresMessages: params.omit_messages !== true,
      scope: { connectionId: this.connectionId, profile },
    })
  }

  private async execute(
    method: string,
    params: Record<string, unknown>,
    send: (wire: string, prepared: Record<string, unknown>) => Promise<unknown>,
  ): Promise<unknown> {
    let prepared = this.protocol.prepare(method, params)
    const wireMethod = this.protocol.wire(method, prepared)

    try {
      let value: unknown

      try {
        value = await send(wireMethod, prepared)
      } catch (error) {
        if (!this.protocol.retryableFence(prepared, error)) {
          throw error
        }

        // 只有官方认定的可重试围栏冲突才重试一次：采用拒绝返回的新围栏与新请求标识。
        this.protocol.failure(prepared, error)
        prepared = this.protocol.prepare(method, params)
        value = await send(wireMethod, prepared)
      }

      const projected = this.protocol.result(method, prepared, value)
      return await this.protocol.settle(
        method,
        prepared,
        projected,
        (followMethod, followParams) => this.request(followMethod, followParams, send),
      )
    } catch (error) {
      this.protocol.failure(prepared, error)
      throw error
    }
  }
}
