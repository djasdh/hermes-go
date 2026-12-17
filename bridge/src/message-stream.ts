// 无界面消息流 reducer：逐个事件喂给从锁定上游自动提取的官方 useMessageStream
// 及其 gateway-event 处理器。宿主在调用前已完成 Profile 隔离、执行归属裁剪与
// DesktopStream 分片去重；这里只维护 createClientSessionState 形状的会话状态，
// 并把可按 state 隔离的官方 store（工具进度、等待、草稿、子代理、压缩）投影为可观测字段。
import { useMessageStream } from '../../third_party/hermes-desktop/src/app/session/hooks/use-message-stream/index.ts'
import {
  readStreamStores,
  releaseStreamStores,
  runWithHookContext,
} from '../../third_party/hermes-desktop/src/app/session/hooks/use-message-stream/stream-host.ts'

export { createClientSessionState } from '../../third_party/hermes-desktop/src/lib/chat-runtime.ts'

type State = Record<string, any>
type Event = Record<string, any>

interface Runtime {
  state: State
  sessionId: string
  scope: string
  states: Map<string, State>
  activeSessionIdRef: { current: string | null }
  hooks: { slots: unknown[]; scope: string }
  api: ReturnType<typeof useMessageStream>
}

const runtimes = new WeakMap<object, Runtime>()

export function releaseStream(state: State): void {
  const runtime = runtimes.get(state)
  if (!runtime) return
  releaseStreamStores(runtime.scope, runtime.sessionId)
  runtime.states.clear()
  runtimes.delete(state)
}
let nextStreamScope = 0

function queryClientStub() {
  return {
    invalidateQueries: async () => undefined,
    cancelQueries: async () => undefined,
    getQueryData: () => undefined,
    getQueryCache: () => ({ find: () => undefined }),
  }
}

function createRuntime(initial: State, sessionId: string): Runtime {
  const states = new Map<string, State>([[sessionId, initial]])
  const activeSessionIdRef = { current: sessionId }
  const sessionStateByRuntimeIdRef = { current: states }
  const queryClient = queryClientStub()
  const scope = `stream-${++nextStreamScope}`
  const runtime: Runtime = {
    state: initial,
    sessionId,
    scope,
    states,
    activeSessionIdRef,
    hooks: { slots: [], scope },
    api: undefined as unknown as Runtime['api'],
  }

  const updateSessionState = (
    sid: string,
    updater: (state: State) => State,
    _storedSessionId?: string | null,
    _liveDelta?: boolean
  ): State => {
    const previous = states.get(sid) ?? runtime.state
    const next = updater(previous)
    states.set(sid, next)
    runtime.state = next
    if (next && typeof next === 'object') runtimes.set(next, runtime)
    return next
  }

  runtime.api = runWithHookContext(runtime.hooks, () =>
    useMessageStream({
      activeGatewayProfile: 'default',
      activeSessionIdRef,
      hydrateFromStoredSession: async () => undefined,
      queryClient: queryClient as never,
      refreshHermesConfig: async () => undefined,
      refreshSessions: async () => undefined,
      sessionStateByRuntimeIdRef,
      updateSessionState,
    } as never)
  )

  return runtime
}

/** 官方/总线兼容字段别名：真实事件可能用 tool_name / tool_call_id，官方处理器读 name / tool_id。 */
function normalizeStreamEvent(event: Event): Event {
  const type = typeof event.type === 'string' ? event.type : ''
  if (!type.startsWith('tool.')) return event
  const payload = event.payload
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return event
  const patch: Record<string, unknown> = {}
  if ((typeof payload.name !== 'string' || !payload.name) &&
      typeof payload.tool_name === 'string' && payload.tool_name) {
    patch.name = payload.tool_name
  }
  if ((typeof payload.tool_id !== 'string' || !payload.tool_id) &&
      typeof payload.tool_call_id === 'string' && payload.tool_call_id) {
    patch.tool_id = payload.tool_call_id
  }
  if (Object.keys(patch).length === 0) return event
  return { ...event, payload: { ...payload, ...patch } }
}

function sameToolProgress(
  previous: unknown,
  next: Record<string, { message: null | string; percent: null | number }>
): boolean {
  if (!previous || typeof previous !== 'object' || Array.isArray(previous)) return false
  const prev = previous as Record<string, { message?: unknown; percent?: unknown }>
  const prevKeys = Object.keys(prev)
  const nextKeys = Object.keys(next)
  if (prevKeys.length !== nextKeys.length) return false
  for (const key of prevKeys) {
    if (!Object.hasOwn(next, key)) return false
    if (prev[key]?.message !== next[key]?.message || prev[key]?.percent !== next[key]?.percent) return false
  }
  return true
}

function sameSubagents(previous: unknown, next: unknown[]): boolean {
  if (!Array.isArray(previous) || previous.length !== next.length) return false
  for (let index = 0; index < previous.length; index += 1) {
    if (previous[index] !== next[index]) return false
  }
  return true
}

function sameDraftingTool(
  previous: unknown,
  next: { name: string; since: number } | null
): boolean {
  if (previous === null || previous === undefined) return next === previous
  if (next === null || typeof previous !== 'object') return false
  return (previous as { name?: unknown }).name === next.name &&
    (previous as { since?: unknown }).since === next.since
}

function projectStreamState(state: State, snapshot: ReturnType<typeof readStreamStores>): State {
  if (!state || typeof state !== 'object') return state
  const next: State = { ...state }
  let changed = false
  const put = (key: string, value: unknown, equal: (previous: unknown) => boolean) => {
    if (Object.hasOwn(state, key) && equal(state[key])) return
    next[key] = value
    changed = true
  }

  put('toolProgress', snapshot.toolProgress, previous => sameToolProgress(previous, snapshot.toolProgress))
  put('providerWait', snapshot.providerWait, previous => previous === snapshot.providerWait)
  put('draftingTool', snapshot.draftingTool, previous => sameDraftingTool(previous, snapshot.draftingTool))
  put('compacting', snapshot.compacting, previous => previous === snapshot.compacting)
  put('subagents', snapshot.subagents, previous => sameSubagents(previous, snapshot.subagents))

  return changed ? next : state
}

export function applyStream(state: State, event: Event): State {
  const eventObject = event && typeof event === 'object' ? event : {}
  const sessionId =
    typeof eventObject.session_id === 'string' && eventObject.session_id ? eventObject.session_id : '__default__'

  let runtime = state && typeof state === 'object' ? runtimes.get(state) : undefined
  if (!runtime) {
    runtime = createRuntime(state, sessionId)
    if (state && typeof state === 'object') runtimes.set(state, runtime)
  }

  runtime.state = state
  runtime.sessionId = sessionId
  runtime.activeSessionIdRef.current = sessionId
  runtime.states.set(sessionId, state)

  const normalized = normalizeStreamEvent(eventObject)
  runWithHookContext(runtime.hooks, () => {
    runtime.api.handleGatewayEvent(normalized as never)
  })

  let next = runtime.state
  if (next && typeof next === 'object') {
    const projected = projectStreamState(next, readStreamStores(runtime.scope, sessionId))
    if (projected !== next) {
      next = projected
      runtime.state = next
      runtime.states.set(sessionId, next)
    }
    runtimes.set(next, runtime)
  }
  return next
}

/**
 * 外部 DesktopState 在 snapshot/update 等位置浅合并状态对象后调用，
 * 把 WeakMap 中的 runtime（含独立 store 作用域）从旧 state 继承到新对象。
 */
export function inheritStream(previous: Record<string, any>, next: Record<string, any>): void {
  if (!previous || typeof previous !== 'object' || !next || typeof next !== 'object') return
  const runtime = runtimes.get(previous)
  if (!runtime) return
  runtimes.set(next, runtime)
  for (const [sessionId, candidate] of runtime.states) {
    if (candidate === previous) runtime.states.set(sessionId, next)
  }
  if (runtime.state === previous) {
    runtime.state = next
    runtime.states.set(runtime.sessionId, next)
  }
}
