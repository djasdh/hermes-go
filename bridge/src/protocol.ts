/**
 * JSON Lines protocol spoken between Kotlin/Flutter and the Node Bridge over
 * stdin/stdout. One JSON object per line in each direction.
 *
 * Inbound (parent -> bridge):
 *   {"type":"call","id":"1","method":"connect","params":{...}}
 *
 * Outbound (bridge -> parent):
 *   {"type":"result","id":"1","result":{...}}
 *   {"type":"error","id":"1","error":{"code":"...","message":"...","data":...}}
 *   {"type":"event","event":"desktop.changed","data":{...}}
 */

export type BridgeRequestId = string | number

export interface BridgeCall {
  type: 'call'
  id: BridgeRequestId
  method: string
  params?: unknown
}

export interface BridgeResultMessage {
  type: 'result'
  id: BridgeRequestId
  result: unknown
}

export interface BridgeErrorPayload {
  code: string
  message: string
  data?: unknown
}

export interface BridgeErrorMessage {
  type: 'error'
  id?: BridgeRequestId
  error: BridgeErrorPayload
}

export interface BridgeEventMessage {
  type: 'event'
  event: string
  data?: unknown
}

export type BridgeOutboundMessage = BridgeResultMessage | BridgeErrorMessage | BridgeEventMessage

export type BridgeConnectionState =
  | 'idle'
  | 'connecting'
  | 'connected'
  | 'reconnecting'
  | 'disconnected'
  | 'error'

export class BridgeError extends Error {
  readonly code: string
  readonly data?: unknown

  constructor(code: string, message: string, data?: unknown) {
    super(message)
    this.name = 'BridgeError'
    this.code = code
    this.data = data
  }
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

export function isBridgeCall(value: unknown): value is BridgeCall {
  if (!isRecord(value)) return false
  if (value.type !== 'call') return false
  if (typeof value.id !== 'string' && typeof value.id !== 'number') return false
  if (typeof value.method !== 'string' || value.method.length === 0) return false
  return true
}

/** Best-effort id extraction for error responses to malformed input. */
export function extractRequestId(value: unknown): BridgeRequestId | undefined {
  if (!isRecord(value)) return undefined
  return typeof value.id === 'string' || typeof value.id === 'number' ? value.id : undefined
}

export function toBridgeErrorPayload(error: unknown): BridgeErrorPayload {
  if (error instanceof BridgeError) {
    return error.data === undefined
      ? { code: error.code, message: error.message }
      : { code: error.code, message: error.message, data: error.data }
  }

  if (error instanceof Error) {
    const maybe = error as Error & { code?: unknown; data?: unknown }
    if (error.name === 'JsonRpcGatewayError' && typeof maybe.code === 'number') {
      return {
        code: 'GATEWAY_RPC_ERROR',
        message: error.message,
        data: { rpcCode: maybe.code, rpcData: maybe.data },
      }
    }
    return { code: 'INTERNAL_ERROR', message: error.message }
  }

  return { code: 'INTERNAL_ERROR', message: String(error) }
}
