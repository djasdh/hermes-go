// @ts-nocheck
// 事件分发仅做无界面宿主必要的上下文装配；具体消息/推理/工具/session.info/
// session.updated/错误处理全部调用自动提取的官方 gateway-event 处理器。
import { reconcileSessionCompacting, setSessionDraftingTool, setSessionProviderWait } from './stream-host.ts'
import { handleMessageStreamEvent } from './gateway-event/message-stream.ts'
import { handleSessionInfoEvent, handleSessionUpdatedEvent } from './gateway-event/session-info.ts'
import { handleStatusEvent } from './gateway-event/status.ts'
import { handleToolEvent, handleToolProgressEvent, retireTurnToolProgress } from './gateway-event/tools.ts'

// 与官方 gateway-event/index 相同的“下一帧输出即证明上一状态结束”规则。
const DRAFT_SUPERSEDING_EVENT_TYPES = new Set([
  'error',
  'message.complete',
  'message.delta',
  'message.start',
  'reasoning.delta',
  'thinking.delta',
  'tool.complete',
  'tool.start',
])

const COMPACTION_RESUME_EVENT_TYPES = new Set([
  'message.delta',
  'message.interim',
  'thinking.delta',
  'reasoning.delta',
  'reasoning.available',
  'moa.reference',
  'moa.aggregating',
  'moa.progress',
  'moa.phase',
  'tool.start',
  'tool.generating',
  'tool.complete',
])

const PROVIDER_WAIT_SUPERSEDING_EVENT_TYPES = new Set([
  'error',
  'message.complete',
  'message.delta',
  'message.interim',
  'message.start',
  'reasoning.available',
  'reasoning.delta',
  'tool.complete',
  'tool.generating',
  'tool.start',
])

const HANDLERS = [
  handleSessionInfoEvent,
  handleSessionUpdatedEvent,
  handleMessageStreamEvent,
  handleToolProgressEvent,
  handleToolEvent,
  handleStatusEvent,
]

export function useGatewayEventHandler(deps: any) {
  return (event: any) => {
    const payload = event.payload
    const explicitSid = typeof event.session_id === 'string' ? event.session_id : ''
    const sessionId = explicitSid || deps.activeSessionIdRef?.current || null
    const timestamp = payload && typeof payload.timestamp === 'number' && Number.isFinite(payload.timestamp)
      ? payload.timestamp
      : Date.now() / 1000
    const ctx = {
      deps,
      event,
      payload,
      sessionId,
      explicitSid,
      isActiveEvent: Boolean(sessionId && sessionId === deps.activeSessionIdRef?.current),
      occurredAt: timestamp,
      fromActiveSource: () => true,
      scheduleConfigRefresh: () => {},
    }

    if (sessionId && COMPACTION_RESUME_EVENT_TYPES.has(event.type) &&
        deps.compactedTurnRef?.current?.has(sessionId)) {
      reconcileSessionCompacting(sessionId, 'resumed')
    }
    if (sessionId && DRAFT_SUPERSEDING_EVENT_TYPES.has(event.type)) {
      setSessionDraftingTool(sessionId, '')
    }
    if (sessionId && PROVIDER_WAIT_SUPERSEDING_EVENT_TYPES.has(event.type)) {
      setSessionProviderWait(sessionId, '')
    }

    try {
      for (const handler of HANDLERS) {
        if (handler(ctx)) return
      }
    } finally {
      // 任一归属到会话的帧都可能结束回合：终态缺失 tool.complete 时也要清理进度。
      if (sessionId) retireTurnToolProgress(event.type, sessionId)
    }
  }
}
