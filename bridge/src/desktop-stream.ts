import { canonicalSessionKey } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { acceptExecutionEvent } from '../../third_party/hermes-desktop/execution-authority.ts'
import {
  admitSegmentDelta, admitSegmentSeal, segmentStamp, type SegmentCursor,
} from '../../third_party/hermes-desktop/segment-identity.ts'
import { isRecord } from './protocol.ts'

type Fields = Record<string, unknown>
type AuthorityMap = Parameters<typeof acceptExecutionEvent>[0]
interface SessionState {
  cursor?: SegmentCursor
  turn?: string
  epoch?: string
  watermark?: number
  retired: Set<string>
  revision?: number
  generation?: number
}

const integer = (v: unknown) => typeof v === 'number' && Number.isSafeInteger(v) && v >= 0 ? v : undefined
const text = (v: unknown) => typeof v === 'string' && v ? v : undefined

function trimRetired(set: Set<string>): void {
  if (set.size > 32) set.delete(set.values().next().value!)
}

/** 只有同一 replay_epoch 才能比较 seq；首次出现带 epoch 的帧时要重置水位。 */
function comparableSequence(state: SessionState, epoch?: string): boolean {
  return epoch === undefined || epoch === state.epoch
}

function staleSequence(state: SessionState, epoch?: string, seq?: number): boolean {
  if (epoch && state.retired.has(epoch)) return true
  return seq !== undefined && comparableSequence(state, epoch) && seq < (state.watermark ?? -1)
}

function advance(state: SessionState, epoch?: string, seq?: number): void {
  if (epoch && state.epoch !== epoch) {
    if (state.epoch) state.retired.add(state.epoch)
    trimRetired(state.retired)
    state.epoch = epoch
    state.watermark = seq
  } else if (seq !== undefined) state.watermark = seq
}

/** 每个连接独立持有回放水位。执行归属和 UTF-16 分片边界由 Desktop 官方逻辑判定。 */
export class DesktopStream {
  private readonly authorities: AuthorityMap = new Map()
  private readonly sessions = new Map<string, SessionState>()

  private touch(key: string): SessionState {
    const state = this.sessions.get(key) ?? { retired: new Set<string>() }
    this.sessions.delete(key)
    this.sessions.set(key, state)
    if (this.sessions.size > 256) {
      const oldest = this.sessions.keys().next().value!
      this.sessions.delete(oldest)
      this.authorities.delete(oldest)
    }
    return state
  }

  accept(event: Fields, profile: string): Fields | null {
    if (!text(event.session_id)) return structuredClone(event)
    const key = canonicalSessionKey(event.session_id, profile)
    const state = this.touch(key)
    const type = String(event.type)
    const payload = isRecord(event.payload) ? event.payload : {}
    const epoch = text(event.replay_epoch)
    const seq = integer(event.seq)
    if (staleSequence(state, epoch, seq) || (seq !== undefined && seq === state.watermark &&
      comparableSequence(state, epoch))) return null

    // 拒绝旧执行者的帧之后才更新水位，防止迟到的终态抢占当前回合。
    const previous = this.authorities.get(key)
    if (!acceptExecutionEvent(this.authorities, key, type, event)) return null
    const authority = this.authorities.get(key)
    if (authority) trimRetired(authority.retiredEpochs)
    if (authority && (authority.epoch !== previous?.epoch || authority.generation !== previous.generation)) {
      state.turn = undefined
      state.cursor = undefined
      state.generation = authority.generation
    }
    advance(state, epoch, seq)
    const revision = integer(event.revision ?? payload.revision)
    const generation = integer(event.execution_generation ?? payload.execution_generation)
    if (revision !== undefined) state.revision = Math.max(state.revision ?? 0, revision)
    if (generation !== undefined) state.generation = Math.max(state.generation ?? 0, generation)

    const turn = text(payload.turn_id)
    if (type === 'message.start' && turn) {
      if (turn === state.turn) return null
      state.turn = turn
    }
    if (type !== 'message.delta' && type !== 'message.interim') return structuredClone(event)
    const stamp = segmentStamp(payload)
    if (!stamp || typeof payload.text !== 'string' || !payload.text) return structuredClone(event)
    if (state.turn && stamp.turnId !== state.turn) return null
    if (type === 'message.interim') {
      const seal = admitSegmentSeal(state.cursor, stamp)
      state.cursor = seal.cursor
      return seal.fresh ? structuredClone(event) : null
    }
    const admitted = admitSegmentDelta(state.cursor, stamp, payload.text)
    state.cursor = admitted.cursor
    if (!admitted.text) return null
    const copy = structuredClone(event)
    if (isRecord(copy.payload)) {
      copy.payload.text = admitted.text
      // 原生通知也检查 offset；裁剪后的文本必须从 UTF-16 未读位置开始。
      if (stamp.offset !== undefined) copy.payload.offset = stamp.offset + payload.text.length - admitted.text.length
    }
    return copy
  }

  restore(snapshot: Fields, profile: string): boolean {
    const payload = isRecord(snapshot.payload) ? snapshot.payload : {}
    const info = isRecord(snapshot.info) ? snapshot.info : {}
    const value = { ...info, ...payload, ...snapshot }
    if (!text(value.session_id)) return false
    const key = canonicalSessionKey(value.session_id, profile)
    const state = this.touch(key)
    const revision = integer(value.revision)
    const generation = integer(value.execution_generation)
    const epoch = text(value.replay_epoch)
    const seq = integer(value.last_sequence)
    const previous = this.authorities.get(key)
    const owner = text(value.authority_epoch) ?? integer(value.authority_epoch)?.toString() ?? previous?.epoch
    if (staleSequence(state, epoch, seq) || (owner && previous?.retiredEpochs.has(owner)) ||
        (revision !== undefined && revision < (state.revision ?? 0)) ||
        (generation !== undefined && generation < (state.generation ?? 0))) return false

    if (generation !== state.generation || (owner && owner !== previous?.epoch)) {
      state.cursor = undefined
      state.turn = undefined
    }
    if (owner && generation !== undefined) {
      const retiredEpochs = previous?.retiredEpochs ?? new Set<string>()
      if (previous && previous.epoch !== owner) retiredEpochs.add(previous.epoch)
      trimRetired(retiredEpochs)
      this.authorities.set(key, { epoch: owner, generation, terminal: value.running === false, retiredEpochs })
    }
    advance(state, epoch, seq)
    state.revision = revision ?? state.revision
    state.generation = generation ?? state.generation
    return true
  }
}
