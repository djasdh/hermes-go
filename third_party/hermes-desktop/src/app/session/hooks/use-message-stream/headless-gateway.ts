// @ts-nocheck
// 事件分发仅做无界面宿主必要的上下文装配；具体消息/推理/工具/session.info/错误
// 处理全部调用自动提取的官方 gateway-event 处理器。
import { handleMessageStreamEvent } from './gateway-event/message-stream.ts'
import { handleSessionInfoEvent } from './gateway-event/session-info.ts'
import { handleStatusEvent } from './gateway-event/status.ts'
import { handleToolEvent, handleToolProgressEvent } from './gateway-event/tools.ts'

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

    for (const handler of [
      handleSessionInfoEvent,
      handleMessageStreamEvent,
      handleToolProgressEvent,
      handleToolEvent,
      handleStatusEvent,
    ]) {
      if (handler(ctx)) return
    }
  }
}
