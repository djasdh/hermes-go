// @ts-nocheck
// 无界面宿主适配层：为自动提取的官方交互 store 模块提供最小原子与副作用占位。
// 不实现或替代任何交互业务；跨连接状态由 DesktopInteractions 实例自身持有。
import { atom } from '../../../../bridge/node_modules/nanostores/index.js'

export const $activeSessionId = atom(null)
export const $gateway = atom(null)

export function translateNow(key: string, ..._args: unknown[]): string {
  return String(key ?? '')
}

export function notifyError(..._args: unknown[]): void {}

export function registerParkedCardAnswer(..._args: unknown[]) {
  return () => {}
}

export function isSessionGone(_sessionId?: string | null): boolean {
  return false
}

export function isSessionGoneForBackgroundPolling(_error: unknown): boolean {
  return false
}

export function markSessionGone(_sessionId: string): void {}

export function setSessionsWaitingOnCard(_sessionIds: readonly string[]): void {}

export function ambientRequestFor(gateway: {
  request: (
    method: string,
    params?: Record<string, unknown>,
    timeoutMs?: number,
    signal?: AbortSignal,
  ) => Promise<unknown>
}) {
  return <R>(method: string, params?: Record<string, unknown>, timeoutMs?: number, signal?: AbortSignal) =>
    timeoutMs === undefined && signal === undefined
      ? gateway.request(method, params ?? {}) as Promise<R>
      : gateway.request(method, params ?? {}, timeoutMs, signal) as Promise<R>
}

export async function requestForOwnedSession<T>(
  _sessionId: null | string | undefined,
  ambientRequest: (
    method: string,
    params?: Record<string, unknown>,
    timeoutMs?: number,
    signal?: AbortSignal,
  ) => Promise<unknown>,
  method: string,
  params: Record<string, unknown> = {},
  timeoutMs?: number,
  signal?: AbortSignal,
): Promise<T> {
  return await ambientRequest(method, params, timeoutMs, signal) as T
}
