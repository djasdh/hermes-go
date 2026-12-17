// 无界面消息流 reducer：逐个事件喂给从锁定上游自动提取的官方 useMessageStream
// 及其 gateway-event 处理器。宿主在调用前已完成 Profile 隔离、执行归属裁剪与
// DesktopStream 分片去重；这里只维护 createClientSessionState 形状的会话状态。
import { useMessageStream } from '../../third_party/hermes-desktop/src/app/session/hooks/use-message-stream/index.ts'
import { runWithHookContext } from '../../third_party/hermes-desktop/src/app/session/hooks/use-message-stream/stream-host.ts'

export { createClientSessionState } from '../../third_party/hermes-desktop/src/lib/chat-runtime.ts'

type State = Record<string, any>
type Event = Record<string, any>

interface Runtime {
  state: State
  sessionId: string
  states: Map<string, State>
  activeSessionIdRef: { current: string | null }
  hooks: { slots: unknown[] }
  api: ReturnType<typeof useMessageStream>
}

const runtimes = new WeakMap<object, Runtime>()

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
  const runtime: Runtime = {
    state: initial,
    sessionId,
    states,
    activeSessionIdRef,
    hooks: { slots: [] },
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

  runtime.api.handleGatewayEvent(eventObject as never)

  const next = runtime.state
  if (next && typeof next === 'object') runtimes.set(next, runtime)
  return next
}
