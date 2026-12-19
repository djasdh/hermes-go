/**
 * OpenAI Realtime（标准 DataChannel 事件）与官方 GPT-Live 会话之间的双向协议桥。
 *
 * - `inbound`：Android 数据通道收到的标准 Realtime 服务端事件 → 官方 `VoiceLiveSession`
 *   认识的 GPT-Live 事件。
 * - `outbound`：官方 `VoiceLiveSession` 发出的 GPT-Live 客户端事件 → 标准 Realtime 客户端事件。
 *
 * HTTP 建连、会话配置（`hermes_delegate` 工具与输入转录）、持久化和桌面接线不在这里处理。
 */

import { livePolicy, type LivePolicy } from './live/policy.ts'
import type { LivePhone } from './live/phone.ts'

type JsonObject = Record<string, unknown>

export interface OpenAIRealtimeWireOptions {
  policy?: LivePolicy
  phone?: Pick<LivePhone, 'invoke'>
  dialect?: 'openai' | 'aliyun'
  voice?: string
}

interface InputItem {
  ignored: boolean
  done: boolean
  startMs: number
  endMs: number
  text: string
}

interface AssistantItem {
  done: boolean
  emitted: boolean
  startMs: number
  endMs: number
  text: string
}

interface OutputItemInfo {
  callId: string
  name: string
  responseId: string
  arguments: string
}

interface PendingCall {
  callId: string
  delegationId: string
  itemId: string
  request: string
}

const isObject = (value: unknown): value is JsonObject =>
  typeof value === 'object' && value !== null && !Array.isArray(value)

const stringOf = (value: unknown): string => (typeof value === 'string' ? value : '')

const nonEmpty = (value: unknown): value is string => typeof value === 'string' && value.length > 0

/** 已发送文本与最终全文之间尚未发送的尾段；不重发已有的 delta。 */
function missingSuffix(sent: string, final: string): string {
  if (!final) {
    return ''
  }

  if (!sent) {
    return final
  }

  if (final === sent) {
    return ''
  }

  return final.startsWith(sent) ? final.slice(sent.length) : ''
}

export class OpenAIRealtimeWire {
  private readonly send: (frame: string) => void
  private readonly receive: (frame: string) => void
  private readonly epoch = Date.now()

  private readonly dialect: 'openai' | 'aliyun'
  private readonly voice: string
  private readonly policy: LivePolicy
  private readonly phone?: OpenAIRealtimeWireOptions['phone']

  private history: unknown = []
  private started = false
  private updateSent = false

  /** 当前默认对话里正在生成的响应（用于需要时先发 response.cancel）。 */
  private activeResponse: { id: string | null } | null = null
  /** 取消请求已发出，等待标准 response.done 后再开始下一条响应。 */
  private cancelRequested = false
  private pendingReplyFrames: JsonObject[] | null = null
  /** 标准 function_call 只接收一次函数结果；同一委托的后续朗读改用系统上下文追加。 */
  private readonly answeredCallIds = new Set<string>()

  private anonymousInput = 0
  private readonly inputItems = new Map<string, InputItem>()
  private currentInputItemId: string | null = null
  private hasUserTextSinceDelegation = false
  private readonly usedUserItemIds = new Set<string>()
  /** 合成 request 转录时还不知道输入项 id：下一个真正创建/送来的输入项属于这一轮，应被抑制。 */
  private suppressUnknownInput = false

  private anonymousAssistant = 0
  private readonly assistantItems = new Map<string, AssistantItem>()

  private readonly outputItems = new Map<string, OutputItemInfo>()
  private readonly argumentDeltas = new Map<string, string>()
  private readonly seenCallIds = new Set<string>()
  private readonly seenItemIds = new Set<string>()
  private readonly callsById = new Map<string, PendingCall>()
  private latestCallId: string | null = null

  constructor(send: (frame: string) => void, receive: (frame: string) => void, options: OpenAIRealtimeWireOptions = {}) {
    this.send = send
    this.receive = receive
    this.dialect = options.dialect ?? 'openai'
    this.voice = options.voice ?? 'Tina'
    this.policy = options.policy ?? livePolicy()
    this.phone = options.phone
  }

  /** 建连前调用；只记录历史，等标准 `session.created` 时再写入会话。 */
  seed(history: unknown): void {
    this.history = history
  }

  private now(): number {
    return Math.max(0, Date.now() - this.epoch)
  }

  private sendEvent(event: JsonObject): void {
    this.send(JSON.stringify(event))
  }

  private receiveEvent(event: JsonObject): void {
    this.receive(JSON.stringify(event))
  }

  private parse(text: string): JsonObject | null {
    try {
      const value: unknown = JSON.parse(text)
      return isObject(value) && typeof value.type === 'string' ? value : null
    } catch {
      return null
    }
  }

  // -------------------------------------------------------------------------
  // 标准 Realtime 服务端事件 → GPT-Live 会话事件
  // -------------------------------------------------------------------------

  inbound(text: string): void {
    const event = this.parse(text)

    if (!event) {
      return
    }

    const type = stringOf(event.type)

    switch (type) {
      case 'session.created':
        this.handleSessionCreated(event)
        return

      case 'session.updated':
        this.handleSessionUpdated(event)
        return

      case 'input_audio_buffer.speech_started':
        this.handleSpeechStarted(event)
        return

      case 'input_audio_buffer.speech_stopped':
        this.handleSpeechStopped(event)
        return

      case 'conversation.item.created':
      case 'conversation.item.added':
        this.handleConversationItem(event)
        return

      case 'conversation.item.input_audio_transcription.delta':
        this.handleInputTranscriptionDelta(event)
        return

      case 'conversation.item.input_audio_transcription.completed':
        this.handleInputTranscriptionCompleted(event)
        return

      case 'conversation.item.input_audio_transcription.failed':
        this.handleInputTranscriptionFailed(event)
        return

      case 'response.created':
        this.handleResponseCreated(event)
        return

      case 'response.output_item.added':
        this.handleOutputItemAdded(event)
        return

      case 'response.function_call_arguments.delta':
        this.handleFunctionArgumentsDelta(event)
        return

      case 'response.function_call_arguments.done':
        this.handleFunctionArgumentsDone(event)
        return

      case 'response.output_item.done':
        this.handleOutputItemDone(event)
        return

      case 'response.output_audio_transcript.delta':
      case 'response.audio_transcript.delta':
        this.handleAssistantTranscriptDelta(event)
        return

      case 'response.output_audio_transcript.done':
      case 'response.audio_transcript.done':
        this.handleAssistantTranscriptDone(event)
        return

      case 'response.output_text.delta':
      case 'response.text.delta':
        this.handleAssistantTranscriptDelta(event)
        return

      case 'response.output_text.done':
      case 'response.text.done':
        this.handleAssistantTranscriptDone(event)
        return

      case 'response.done':
        this.handleResponseDone(event)
        return

      case 'error':
        this.handleServerError(event)
        return

      default:
        // 音频增量、VAD/速率限制、绑定传输等与官方会话无关的事件直接忽略。
        return
    }
  }

  private handleSessionCreated(event: JsonObject): void {
    if (this.started || this.updateSent) {
      return
    }

    if (this.dialect === 'aliyun') {
      // 百炼 WebRTC 的 SDP 交换不携带会话配置，必须在 DataChannel 上先发
      // session.update，收到 session.updated 后再开始历史、问候与朗读。
      this.updateSent = true
      this.sendEvent(this.aliyunSessionUpdate())
      return
    }

    const session = isObject(event.session) ? event.session : null
    this.startSession(stringOf(session?.id))
  }

  private handleSessionUpdated(event: JsonObject): void {
    if (this.dialect !== 'aliyun' || this.started) {
      return
    }

    const session = isObject(event.session) ? event.session : null
    this.startSession(stringOf(session?.id))
  }

  private aliyunSessionUpdate(): JsonObject {
    return {
      type: 'session.update',
      session: {
        modalities: ['text', 'audio'],
        voice: this.voice,
        instructions: this.policy.instructions,
        input_audio_transcription: { model: 'qwen3-asr-flash-realtime' },
        turn_detection: { type: 'server_vad' },
        ...(this.policy.tools.length && { tools: this.policy.tools.map(tool => ({ type: 'function', function: tool })) })
      }
    }
  }

  private startSession(sessionId: string): void {
    if (this.started) {
      return
    }

    this.started = true
    const history = Array.isArray(this.history)
      ? this.history
      : isObject(this.history) && Array.isArray(this.history.messages)
        ? this.history.messages
        : []

    for (const item of history) {
      if (isObject(item)) {
        this.sendEvent({ type: 'conversation.item.create', item })
      }
    }

    this.receiveEvent({
      type: 'session.started',
      ...(sessionId ? { session: { id: sessionId } } : {})
    })
  }

  private handleSpeechStarted(event: JsonObject): void {
    const itemId = nonEmpty(event.item_id) ? event.item_id : `input_${++this.anonymousInput}`

    // 新的一段用户语音开始：先前合成 request 后等待抑制的旧输入项已经过去。
    this.suppressUnknownInput = false
    this.currentInputItemId = itemId
    this.ensureInputItem(itemId)
  }

  private handleSpeechStopped(event: JsonObject): void {
    if (nonEmpty(event.item_id)) {
      this.currentInputItemId = event.item_id
      this.ensureInputItem(event.item_id)
    }
  }

  private handleConversationItem(event: JsonObject): void {
    const item = isObject(event.item) ? event.item : null

    if (!item || item.type !== 'message' || item.role !== 'user' || !nonEmpty(item.id)) {
      return
    }

    const fresh = !this.inputItems.has(item.id)
    const state = this.ensureInputItem(item.id)

    if (fresh && this.suppressUnknownInput) {
      state.ignored = true
      state.done = true
      this.suppressUnknownInput = false
    }

    if (!state.ignored) {
      this.currentInputItemId = item.id
    }
  }

  private ensureInputItem(id: string): InputItem {
    let item = this.inputItems.get(id)

    if (!item) {
      const now = this.now()
      item = { ignored: false, done: false, startMs: now, endMs: now, text: '' }
      this.inputItems.set(id, item)
    }

    return item
  }

  private resolveInputItem(event: JsonObject): { id: string; item: InputItem } {
    let id = nonEmpty(event.item_id) ? event.item_id : null

    if (id) {
      this.currentInputItemId = id
    } else {
      id = this.currentInputItemId ?? `input_${++this.anonymousInput}`
      if (!this.currentInputItemId) {
        this.currentInputItemId = id
      }
    }

    const fresh = !this.inputItems.has(id)
    const item = this.ensureInputItem(id)

    if (fresh && this.suppressUnknownInput) {
      item.ignored = true
      item.done = true
      this.suppressUnknownInput = false
    }

    return { item, id }
  }

  private emitInputFragment(id: string, item: InputItem, text: string): void {
    if (!text) {
      return
    }

    item.text += text
    item.endMs = Math.max(item.endMs, this.now(), item.startMs)
    this.hasUserTextSinceDelegation = true
    this.usedUserItemIds.add(id)
    this.receiveEvent({
      type: 'session.input_transcript.delta',
      delta: text,
      start_ms: item.startMs,
      end_ms: item.endMs
    })
  }

  private handleInputTranscriptionDelta(event: JsonObject): void {
    const { id, item } = this.resolveInputItem(event)

    if (item.ignored || item.done) {
      return
    }

    const wireDelta = stringOf(event.delta)
    const delta = wireDelta || (typeof event.text === 'string' ? missingSuffix(item.text, event.text) : '')

    if (delta) {
      this.emitInputFragment(id, item, delta)
    }
  }

  private handleInputTranscriptionCompleted(event: JsonObject): void {
    const { id, item } = this.resolveInputItem(event)

    if (item.ignored) {
      item.done = true
      return
    }

    if (item.done) {
      return
    }

    item.done = true
    const final = stringOf(event.transcript)
    const missing = missingSuffix(item.text, final)

    if (missing) {
      this.emitInputFragment(id, item, missing)
      item.text = final
    }
  }

  private handleInputTranscriptionFailed(event: JsonObject): void {
    const error = isObject(event.error) ? event.error : null
    const message = stringOf(error?.message) || 'Input audio transcription failed'
    const code = stringOf(error?.code) || stringOf(error?.type) || 'input_audio_transcription_failed'
    this.receiveEvent({ type: 'error', error: { message, code } })
  }

  // -------------------------------------------------------------------------
  // 输出转录：只把尚未发送的尾段发给官方会话，避免 delta/done 重复。
  // -------------------------------------------------------------------------

  private assistantKey(event: JsonObject, item?: JsonObject | null): string {
    const id = stringOf(event.item_id) || stringOf(item?.id)

    if (id) {
      return id
    }

    const responseId = stringOf(event.response_id)

    if (responseId) {
      const index = typeof event.output_index === 'number' ? event.output_index : 0
      return `${responseId}:${index}`
    }

    return `assistant_${++this.anonymousAssistant}`
  }

  private ensureAssistantItem(key: string): AssistantItem {
    let item = this.assistantItems.get(key)

    if (!item) {
      const now = this.now()
      item = { done: false, emitted: false, startMs: now, endMs: now, text: '' }
      this.assistantItems.set(key, item)
    }

    return item
  }

  private emitAssistantFragment(item: AssistantItem, text: string): void {
    if (!text) {
      return
    }

    item.text += text
    item.emitted = true
    item.endMs = Math.max(item.endMs, this.now(), item.startMs)
    this.receiveEvent({
      type: 'session.output_transcript.delta',
      delta: text,
      start_ms: item.startMs,
      end_ms: item.endMs
    })
  }

  private handleAssistantTranscriptDelta(event: JsonObject): void {
    const key = this.assistantKey(event)
    const item = this.ensureAssistantItem(key)

    if (item.done) {
      return
    }

    const delta = stringOf(event.delta)

    if (delta) {
      this.emitAssistantFragment(item, delta)
    }
  }

  private handleAssistantTranscriptDone(event: JsonObject): void {
    const key = this.assistantKey(event)
    const item = this.ensureAssistantItem(key)

    if (item.done) {
      return
    }

    item.done = true
    const final = stringOf(event.transcript) || stringOf(event.text)
    const missing = missingSuffix(item.text, final)

    if (missing) {
      this.emitAssistantFragment(item, missing)
      item.text = final
    }
  }

  private emitAssistantItemFallback(key: string, text: string): void {
    if (!text) {
      return
    }

    const existing = this.assistantItems.get(key)

    if (existing && (existing.done || existing.emitted)) {
      return
    }

    const item = this.ensureAssistantItem(key)
    item.done = true
    this.emitAssistantFragment(item, text)
  }

  private assistantContentText(item: JsonObject): string {
    const content = Array.isArray(item.content) ? item.content : []
    let text = ''

    for (const part of content) {
      if (!isObject(part)) {
        continue
      }

      if (typeof part.transcript === 'string') {
        text += part.transcript
      } else if (typeof part.text === 'string') {
        text += part.text
      }
    }

    return text
  }

  // -------------------------------------------------------------------------
  // 响应、函数调用与委托
  // -------------------------------------------------------------------------

  private handleResponseCreated(event: JsonObject): void {
    const response = isObject(event.response) ? event.response : null
    const id = stringOf(response?.id) || null
    this.activeResponse = { id }
  }

  private handleOutputItemAdded(event: JsonObject): void {
    const item = isObject(event.item) ? event.item : null

    if (!item) {
      return
    }

    const responseId = stringOf(event.response_id)

    if (!this.activeResponse && responseId) {
      this.activeResponse = { id: responseId }
    }

    const itemId = stringOf(item.id)

    if (!itemId) {
      return
    }

    this.outputItems.set(itemId, {
      arguments: stringOf(item.arguments),
      callId: stringOf(item.call_id),
      name: stringOf(item.name),
      responseId
    })
  }

  private handleFunctionArgumentsDelta(event: JsonObject): void {
    const key = stringOf(event.item_id) || stringOf(event.call_id)

    if (!key) {
      return
    }

    this.argumentDeltas.set(key, (this.argumentDeltas.get(key) ?? '') + stringOf(event.delta))

    if (nonEmpty(event.call_id)) {
      const info = this.outputItems.get(key)

      if (info) {
        info.callId = event.call_id
      } else {
        this.outputItems.set(key, {
          arguments: '',
          callId: event.call_id,
          name: '',
          responseId: stringOf(event.response_id)
        })
      }
    }
  }

  private handleFunctionArgumentsDone(event: JsonObject): void {
    const itemId = stringOf(event.item_id)
    const callId = stringOf(event.call_id)
    const key = itemId || callId || stringOf(event.item_id)
    const info = itemId ? this.outputItems.get(itemId) : callId ? this.outputItems.get(callId) : undefined
    const name = stringOf(event.name) || info?.name || ''
    const args = stringOf(event.arguments) || (key ? (this.argumentDeltas.get(key) ?? '') : '')

    this.processFunctionCall({
      arguments: args,
      callId: callId || info?.callId || '',
      itemId,
      name
    })
  }

  private handleOutputItemDone(event: JsonObject): void {
    const item = isObject(event.item) ? event.item : null

    if (!item) {
      return
    }

    const itemId = stringOf(item.id)
    const info = itemId ? this.outputItems.get(itemId) : undefined
    const responseId = stringOf(event.response_id) || info?.responseId || ''

    if (item.type === 'function_call' || stringOf(item.name) === 'hermes_delegate') {
      const args = stringOf(item.arguments) || (itemId ? (this.argumentDeltas.get(itemId) ?? '') : '')
      this.processFunctionCall({
        arguments: args,
        callId: stringOf(item.call_id) || info?.callId || '',
        itemId,
        name: stringOf(item.name) || info?.name || ''
      })
      return
    }

    if ((item.type === 'message' || item.role === 'assistant') && item.role === 'assistant') {
      const key = this.assistantKey(
        { ...event, response_id: responseId },
        item
      )
      this.emitAssistantItemFallback(key, this.assistantContentText(item))
    }
  }

  private handleResponseDone(event: JsonObject): void {
    const response = isObject(event.response) ? event.response : null
    const responseId = stringOf(response?.id)
    const active = this.activeResponse
    const current = Boolean(active && (!active.id || !responseId || active.id === responseId))
    const status = stringOf(response?.status)

    if (status === 'failed') {
      const details = isObject(response?.status_details) ? response.status_details : null
      const error = details && isObject(details.error) ? details.error : null

      if (error) {
        const message = stringOf(error.message) || 'Realtime response failed'
        const code = stringOf(error.code) || 'response_failed'
        this.receiveEvent({ type: 'error', error: { message, code } })
      }
    }

    if (status === 'cancelled' || status === 'failed' || status === 'incomplete') {
      this.dropResponseItems(responseId)
      if (current) {
        this.finishActiveResponse()
      }
      return
    }

    const output = Array.isArray(response?.output) ? response.output : []

    for (let index = 0; index < output.length; index += 1) {
      const item = output[index]

      if (!isObject(item)) {
        continue
      }

      if (item.type === 'function_call' || stringOf(item.name) === 'hermes_delegate') {
        const itemId = stringOf(item.id)
        const key = itemId || stringOf(item.call_id)
        const args = stringOf(item.arguments) || (key ? (this.argumentDeltas.get(key) ?? '') : '')
        this.processFunctionCall({
          arguments: args,
          callId: stringOf(item.call_id) || itemId,
          itemId,
          name: stringOf(item.name)
        })
      } else if (item.role === 'assistant') {
        const key = stringOf(item.id) || `${responseId || 'response'}:${index}`
        this.emitAssistantItemFallback(key, this.assistantContentText(item))
      }
    }

    if (current) {
      this.finishActiveResponse()
    }
  }

  private finishActiveResponse(): void {
    this.activeResponse = null
    this.cancelRequested = false
    const pending = this.pendingReplyFrames
    this.pendingReplyFrames = null

    if (pending) {
      for (const frame of pending) {
        this.sendEvent(frame)
      }
    }
  }

  private dropResponseItems(responseId: string): void {
    if (!responseId) {
      return
    }

    for (const [itemId, info] of this.outputItems) {
      if (info.responseId === responseId) {
        this.outputItems.delete(itemId)
        this.argumentDeltas.delete(itemId)
      }
    }
  }

  private readRequest(args: string): string | null {
    if (!args) {
      return null
    }

    try {
      const value: unknown = JSON.parse(args)

      if (!isObject(value)) {
        return null
      }

      return stringOf(value.request)
    } catch {
      return null
    }
  }

  private processFunctionCall(input: {
    arguments: string
    callId: string
    itemId: string
    name: string
  }): void {
    const name = input.name || 'hermes_delegate'
    if (!this.policy.tools.some(tool => tool.name === name)) {
      return
    }

    const delegationId = input.callId || input.itemId

    if (!delegationId) {
      return
    }

    if (this.seenCallIds.has(input.callId) || this.seenCallIds.has(delegationId)) {
      return
    }

    if (input.itemId && this.seenItemIds.has(input.itemId)) {
      return
    }

    if (name !== 'hermes_delegate') {
      const phone = this.phone
      if (!phone || !input.callId) return
      this.seenCallIds.add(input.callId)
      if (input.itemId) this.seenItemIds.add(input.itemId)
      let args: unknown
      try { args = JSON.parse(input.arguments) } catch { args = null }
      void phone.invoke(name, args).then(({ output, image }) => {
        const frames: JsonObject[] = [{ type: 'conversation.item.create', item: {
          type: 'function_call_output', call_id: input.callId, output,
        } }]
        if (image && this.policy.images) frames.push(this.imageFrame(image))
        this.requestReply([...frames, { type: 'response.create' }])
      })
      return
    }
    const request = this.readRequest(input.arguments)

    if (request === null) {
      return
    }

    if (input.callId) {
      this.seenCallIds.add(input.callId)
    }

    this.seenCallIds.add(delegationId)

    if (input.itemId) {
      this.seenItemIds.add(input.itemId)
    }

    const call: PendingCall = {
      callId: input.callId || delegationId,
      delegationId,
      itemId: input.itemId,
      request
    }
    this.callsById.set(delegationId, call)

    if (input.itemId && input.itemId !== delegationId) {
      this.callsById.set(input.itemId, call)
    }

    this.latestCallId = delegationId
    this.emitDelegation(call)
  }

  private emitDelegation(call: PendingCall): void {
    this.suppressUnknownInput = false

    if (!this.hasUserTextSinceDelegation && call.request.trim()) {
      const now = this.now()
      const currentId = this.currentInputItemId
      const current = currentId ? this.inputItems.get(currentId) : undefined
      const startMs = current?.startMs ?? now
      const endMs = Math.max(now, startMs)

      if (current) {
        current.ignored = true
        current.done = true
        current.endMs = endMs
      } else {
        this.suppressUnknownInput = true
      }

      this.receiveEvent({
        type: 'session.input_transcript.delta',
        delta: call.request,
        start_ms: startMs,
        end_ms: endMs
      })
    }

    // 委托已经拿到这次用户话语：之后同一输入项的迟到 delta/completed 不再重复送入。
    for (const id of this.usedUserItemIds) {
      const item = this.inputItems.get(id)

      if (item) {
        item.ignored = true
        item.done = true
      }
    }

    if (this.currentInputItemId) {
      const current = this.inputItems.get(this.currentInputItemId)

      if (current) {
        current.ignored = true
        current.done = true
      }
    }

    this.usedUserItemIds.clear()
    this.hasUserTextSinceDelegation = false
    this.currentInputItemId = null

    this.receiveEvent({
      type: 'session.delegation.created',
      delegation: { id: call.delegationId, target: 'client', type: 'delegation' }
    })
  }

  private handleServerError(event: JsonObject): void {
    const error = isObject(event.error) ? event.error : null
    const message = stringOf(error?.message) || 'Realtime error'
    const code = stringOf(error?.code) || stringOf(error?.type)

    this.receiveEvent({
      type: 'error',
      error: { message, ...(code ? { code } : {}) }
    })
  }

  // -------------------------------------------------------------------------
  // GPT-Live 客户端事件 → 标准 Realtime 客户端事件
  // -------------------------------------------------------------------------

  outbound(text: string): void {
    const event = this.parse(text)

    if (!event) {
      return
    }

    switch (stringOf(event.type)) {
      case 'session.commentary.append':
        this.translateCommentary(event)
        return

      case 'session.thinking.append':
        this.translateContext('thinking', stringOf(event.content))
        return

      case 'session.instructions.append':
        this.translateContext('instructions', stringOf(event.content))
        return

      case 'session.input_audio.mute':
      case 'session.input_audio.unmute':
      case 'session.close':
        // 静音与挂断由 Android 音频轨道/媒体连接控制，标准 Realtime 没有对应的客户端事件。
        return

      default:
        // 不把 GPT-Live 专有事件或其他不支持的事件发给标准 Realtime。
        return
    }
  }

  private cancelActiveResponse(): void {
    const active = this.activeResponse

    if (!active || this.cancelRequested) {
      return
    }

    this.cancelRequested = true
    this.sendEvent({
      type: 'response.cancel',
      ...(active.id ? { response_id: active.id } : {})
    })
  }

  /** 有进行中的响应时先取消，等 response.done 后再开始新的响应。 */
  private requestReply(frames: JsonObject[]): void {
    if (this.activeResponse) {
      this.cancelActiveResponse()
      this.pendingReplyFrames = [...(this.pendingReplyFrames ?? []), ...frames]
      return
    }

    for (const frame of frames) {
      this.sendEvent(frame)
    }
  }

  private imageFrame(image: string): JsonObject {
    return { type: 'conversation.item.create', item: { type: 'message', role: 'user',
      content: [{ type: 'input_image', image_url: image }] } }
  }

  observe(image: string) {
    if (this.started && this.policy.images) this.sendEvent(this.imageFrame(image))
  }

  private systemMessageFrame(content: string): JsonObject {
    return {
      type: 'conversation.item.create',
      item: {
        type: 'message',
        role: 'system',
        content: [{ type: 'input_text', text: content }]
      }
    }
  }

  private sendSystemMessage(content: string): void {
    this.sendEvent(this.systemMessageFrame(content))
  }

  private requestsReply(content: string): boolean {
    if (/^Status \(do not read out\):/i.test(content)) {
      return false
    }

    return /\b(?:Tell the user|Respond now|Say (?:exactly|this))\b/i.test(content)
  }

  private translateCommentary(event: JsonObject): void {
    const content = stringOf(event.content)

    if (!content.trim()) {
      return
    }

    const explicit = stringOf(event.delegation_id)
    const delegationId = explicit || this.latestCallId || ''
    const call = delegationId ? this.callsById.get(delegationId) : undefined
    const callId = call?.callId || delegationId
    const frames: JsonObject[] = []

    if (callId && !this.answeredCallIds.has(callId)) {
      this.answeredCallIds.add(callId)
      frames.push({
        type: 'conversation.item.create',
        item: {
          type: 'function_call_output',
          call_id: callId,
          output: content
        }
      })
    } else if (callId) {
      // 同一委托的流式后续句子：标准工具结果只能回填一次，后续朗读作为系统上下文追加。
      frames.push(this.systemMessageFrame(
        `Hermes sent the next part of the result for you to say aloud. ` +
        `Say the text below to the user exactly as written, word for word, with no preface and nothing added: ${content}`
      ))
    } else {
      // 没有对应工具调用（例如开场问候）：作为要说出的内容交给模型。
      frames.push(this.systemMessageFrame(`Say this to the user now, in your own words: ${content}`))
    }

    frames.push({ type: 'response.create' })
    this.requestReply(frames)
  }

  private translateContext(_kind: 'instructions' | 'thinking', content: string): void {
    const text = content.trim()

    if (!text) {
      return
    }

    if (this.requestsReply(text)) {
      this.requestReply([this.systemMessageFrame(text), { type: 'response.create' }])
    } else {
      this.sendSystemMessage(text)
    }
  }
}
