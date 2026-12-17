// @ts-nocheck
// 无界面宿主适配层：为官方 use-voice-live-conversation 及其 live-voice-* 模块提供
// 最小 React hooks 运行时、通知/国际化/录音错误占位和实例级上下文；不替代官方业务。
import { AsyncLocalStorage } from 'node:async_hooks'
import { atom } from 'nanostores'

export interface LiveHookSink {
  profile: string
  onError(message: string): void
  onEnded(): void
}

const liveSinkStorage = new AsyncLocalStorage<LiveHookSink>()

export function runWithLiveHookSink<T>(sink: LiveHookSink, fn: () => T): T {
  return liveSinkStorage.run(sink, fn)
}

function currentSink(): LiveHookSink | undefined {
  return liveSinkStorage.getStore()
}

/** 将官方会话的异步回调绑定回创建它的 Hook 实例，通知与结束只通知所属实例。 */
export function bindLiveHandlers<T extends Record<string, any>>(handlers: T): T {
  const sink = currentSink()

  if (!sink) {
    return handlers
  }

  const wrapped: Record<string, any> = {}

  for (const [key, value] of Object.entries(handlers)) {
    wrapped[key] =
      typeof value === 'function'
        ? (...args: any[]) => liveSinkStorage.run(sink, () => value(...args))
        : value
  }

  return wrapped as T
}

// --- 最小 React hooks 运行时 -------------------------------------------------
// 官方 Hook 的 useState 更新在同一个同步业务回调末尾批量提交；useEffect 延后到
// 微任务中按依赖运行并清理旧副作用，足以承载官方 Hook 的定时器和 start/end 效果。

let activeHook: HeadlessHookRuntime | null = null

function requireHook(name: string): HeadlessHookRuntime {
  if (!activeHook) {
    throw new Error(`${name} 只能在无界面 Hook 渲染期间调用`)
  }

  return activeHook
}

function depsEqual(left: unknown[] | undefined, right: unknown[] | undefined): boolean {
  if (!left || !right || left.length !== right.length) {
    return false
  }

  return left.every((value, index) => Object.is(value, right[index]))
}

export function useRef<T>(initial: T): { current: T } {
  const hook = requireHook('useRef')
  const index = hook.nextIndex()
  let slot = hook.slots[index]

  if (!slot) {
    slot = { kind: 'ref', current: initial }
    hook.slots[index] = slot
  }

  return slot
}

export function useState<T>(initial: T | (() => T)): [T, (next: T | ((previous: T) => T)) => void] {
  const hook = requireHook('useState')
  const index = hook.nextIndex()
  let slot = hook.slots[index]

  if (!slot) {
    const value = typeof initial === 'function' ? (initial as () => T)() : initial
    const set = (next: T | ((previous: T) => T)) => {
      if (hook.unmounted) {
        return
      }

      const value = typeof next === 'function' ? (next as (previous: T) => T)(slot.value) : next

      if (Object.is(value, slot.value)) {
        return
      }

      slot.value = value
      hook.scheduleRender()
    }
    slot = { kind: 'state', value, set }
    hook.slots[index] = slot
  }

  return [slot.value, slot.set]
}

export function useCallback<T>(fn: T, deps?: unknown[]): T {
  const hook = requireHook('useCallback')
  const index = hook.nextIndex()
  let slot = hook.slots[index]

  if (!slot) {
    slot = { kind: 'callback', value: fn, deps }
    hook.slots[index] = slot
  } else if (!depsEqual(slot.deps, deps)) {
    slot.value = fn
    slot.deps = deps
  }

  return slot.value
}

export function useEffect(effect: () => void | (() => void), deps?: unknown[]): void {
  const hook = requireHook('useEffect')
  const index = hook.nextIndex()
  let slot = hook.slots[index]

  if (!slot) {
    slot = { kind: 'effect', cleanup: undefined, deps: undefined, pending: null, ran: false, token: 0 }
    hook.slots[index] = slot
  }

  const changed = !slot.ran || !depsEqual(slot.deps, deps)

  if (changed) {
    slot.token += 1
    slot.pending = { deps, effect, token: slot.token }
    hook.pendingEffects.push(slot)
  }
}

class HeadlessHookRuntime {
  slots: any[] = []
  pendingEffects: any[] = []
  index = 0
  dirty = false
  pumping = false
  scheduled = false
  unmounted = false
  result: any

  constructor(
    private readonly renderFn: () => any,
    private readonly onRender?: (result: any) => void
  ) {}

  nextIndex(): number {
    return this.index++
  }

  mount(): void {
    this.renderSync()
    this.pump()
  }

  invalidate(): void {
    this.scheduleRender()
  }

  scheduleRender(): void {
    if (this.unmounted) {
      return
    }

    this.dirty = true

    if (this.pumping || this.scheduled) {
      return
    }

    this.scheduled = true
    queueMicrotask(() => {
      this.scheduled = false
      this.pump()
    })
  }

  private renderSync(): void {
    if (this.unmounted) {
      return
    }

    const previous = activeHook
    activeHook = this
    this.index = 0

    try {
      this.result = this.renderFn()
    } finally {
      activeHook = previous
    }

    this.onRender?.(this.result)
  }

  private runEffects(slots: any[]): void {
    for (const slot of slots) {
      const pending = slot.pending

      if (!pending) {
        continue
      }

      slot.pending = null
      const previousCleanup = slot.cleanup
      slot.cleanup = undefined

      if (typeof previousCleanup === 'function') {
        previousCleanup()
      }

      slot.deps = pending.deps
      slot.ran = true
      const cleanup = pending.effect()

      if (typeof cleanup === 'function') {
        slot.cleanup = cleanup
      }
    }
  }

  private pump(): void {
    if (this.unmounted || this.pumping) {
      return
    }

    this.pumping = true

    try {
      while (!this.unmounted && (this.pendingEffects.length > 0 || this.dirty)) {
        if (this.pendingEffects.length > 0) {
          const slots = this.pendingEffects
          this.pendingEffects = []
          this.runEffects(slots)
          continue
        }

        if (this.dirty) {
          this.dirty = false
          this.renderSync()
        }
      }
    } finally {
      this.pumping = false
    }
  }

  unmount(): void {
    if (this.unmounted) {
      return
    }

    this.unmounted = true
    this.pendingEffects = []

    for (const slot of this.slots) {
      if (slot?.kind !== 'effect' || typeof slot.cleanup !== 'function') {
        continue
      }

      const cleanup = slot.cleanup
      slot.cleanup = undefined

      try {
        cleanup()
      } catch {
        // 卸载清理尽力执行，单个清理失败不阻止关闭会话。
      }
    }
  }
}

export interface HeadlessHookController {
  getResult(): any
  invalidate(): void
  unmount(): void
}

export function mountHeadlessHook(renderFn: () => any, onRender?: (result: any) => void): HeadlessHookController {
  const runtime = new HeadlessHookRuntime(renderFn, onRender)
  runtime.mount()

  return {
    getResult: () => runtime.result,
    invalidate: () => runtime.invalidate(),
    unmount: () => runtime.unmount()
  }
}

// --- 界面与国际化占位 --------------------------------------------------------

export const VOICE_COPY = {
  couldNotStartSession: '无法启动语音通话',
  liveCallAgain: '重新拨打',
  liveDelegationFailed: '无法将请求交给 Hermes',
  liveEnded: 'Live 通话已结束',
  liveEndedClosed: '服务端已结束通话',
  liveEndedConnectionLost: 'Live 连接已断开',
  liveEndedSessionLimit: '已达到服务端的 10 分钟通话上限',
  liveError: 'Live 通话出错',
  microphoneAccessDenied: '无法访问麦克风',
  microphoneConstraintsUnsupported: '设备不支持该麦克风参数',
  microphoneInUse: '麦克风正被其他应用使用',
  microphoneNeedsHttps: '麦克风需要安全连接',
  microphonePermissionDenied: '麦克风权限被拒绝',
  microphoneStartFailed: '无法开启麦克风',
  microphoneUnsupported: '当前环境不支持录音',
  noMicrophone: '找不到麦克风'
}

export function useI18n() {
  return { t: { notifications: { voice: VOICE_COPY } } }
}

export function useComposerScope() {
  return { connectionId: undefined, profile: currentSink()?.profile ?? 'default' }
}

export function notify(input: { message?: string; title?: string }): string {
  const message = typeof input?.message === 'string' ? input.message : (input?.title ?? '')

  if (message) {
    currentSink()?.onError(message)
  }

  return ''
}

export function notifyError(error: unknown, fallback: string): string {
  let message = ''

  if (error instanceof Error && error.message) {
    message = error.message
  } else if (typeof error === 'string' && error.trim()) {
    message = error
  } else {
    message = String(fallback ?? '')
  }

  if (message) {
    currentSink()?.onError(message)
  }

  return ''
}

export interface VoiceStopPhraseConfig {
  mode: 'default' | 'custom' | 'disabled'
  phrases?: readonly string[]
}

const defaultStopConfig: VoiceStopPhraseConfig = { mode: 'default' }

export const $voiceStopPhraseConfig = {
  get: () => defaultStopConfig,
  set: (_next: VoiceStopPhraseConfig) => undefined,
  subscribe: () => () => undefined
}

export interface VoicePrompt {
  key: string
  kind: 'approval' | 'clarify'
  question: string
  choices: string[]
  sessionId: string
}

export interface VoicePrompts {
  pending: () => null | VoicePrompt
  speech: (prompt: VoicePrompt) => string
  answer: (prompt: VoicePrompt, transcript: string) => Promise<boolean>
}

export type VoiceSpokenLineSink = (text: string, speaker?: 'user') => void

export type ConversationStatus = 'idle' | 'listening' | 'transcribing' | 'thinking' | 'speaking'

// 通话条波形/文字展示仅属于界面，无界面宿主保持空状态。
export function createLiveMicFeed() {
  const level = atom(0)
  const words = atom('')

  return {
    attach: (_stream: MediaStream) => undefined,
    level,
    reset: () => {
      level.set(0)
      words.set('')
    },
    words
  }
}
