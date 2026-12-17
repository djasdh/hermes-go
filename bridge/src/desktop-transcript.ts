import { createHash } from 'node:crypto'
import { preparedJournal } from '../../third_party/hermes-desktop/electron/prepared-submissions.ts'
import { createTranscript } from '../../third_party/hermes-desktop/transcript.ts'
import { canonicalSessionKey } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { pendingSubmissions } from '../../third_party/hermes-shared/src/gateway-canonical.ts'
import { isRecord } from './protocol.ts'

type Row = Record<string, any>

/** 一个 Node 宿主独占一个后端的会话日志。复用 Desktop 私有文件的原子写和损坏隔离。 */
function storage(directory: string, backend: string): Storage {
  const journal = preparedJournal(directory, `inflight:${backend}`)
  const rows = new Map<string, string>()
  try {
    for (const [key, value] of Object.entries(journal.read())) {
      if (typeof value === 'string') rows.set(key, value)
    }
  } catch {
    // 上游对流式尾部采用尽力保存；磁盘不可读时只保留内存，仍可接收消息。
    return new MemoryStorage(rows)
  }
  return new MemoryStorage(rows, (key, value) => journal.update(key, value))
}

class MemoryStorage implements Storage {
  constructor(private rows: Map<string, string>, private write?: (key: string, value: string | null) => void) {}
  get length() { return this.rows.size }
  key(index: number) { return Array.from(this.rows.keys())[index] ?? null }
  getItem(key: string) { return this.rows.get(key) ?? null }
  setItem(key: string, value: string) {
    this.write?.(key, value)
    this.rows.set(key, value)
  }
  removeItem(key: string) {
    if (!this.rows.has(key)) return
    this.write?.(key, null)
    this.rows.delete(key)
  }
  clear() { for (const key of this.rows.keys()) this.removeItem(key) }
}

function journalId(profile: string, id: string) {
  return createHash('sha256').update(canonicalSessionKey(id, profile)).digest('hex')
}

export class DesktopTranscript {
  private readonly api: ReturnType<typeof createTranscript>

  constructor(directory: string, backend: string) {
    this.api = createTranscript(storage(directory, backend))
  }

  hydrate(profile: string, raw: Row, previous?: Row, page?: Row | null) {
    const api = this.api
    const stored = raw.stored_session_id || previous?.storedSessionId || raw.session_id
    const current = previous?.messages ?? []
    // shared 的 messages 可能是 TUI display_projection，官方 ChatMessage 转换器需要带 content 的存储行。
    const durable = raw.stored_messages ?? raw.messages
    const usePage = page?.messages?.length && !raw.inflight && !raw.queued &&
      api.prefetchServesResume(page.session_id, { ...raw, resumed: stored, messages: durable }, page)
    const rows = usePage ? page.messages : durable
    const messages = Array.isArray(rows) && (usePage || !raw.messages_omitted)
      ? api.reconcileAuthoritativeMessages(rows.filter(isRecord), current, raw) : current
    const pending = raw.pending_submissions ?? pendingSubmissions(raw.pending)
    const recovered = api.recoverInFlightTurnJournal(journalId(profile, stored), messages, {
      keepPending: raw.running === true, owner: api.ownerPendingTurns(pending), turnStartedAt: raw.turn_started_at,
    })
    const turn = api.recoveredTurnFields(recovered, { ...raw, pending }, raw.running === true,
      previous ?? {}, new Map([[raw.session_id, previous ?? {}]]))
    return { ...raw, chatMessages: recovered.messages, historyTail: usePage ? page.tail : null,
      ...turn, turnAdmissionId: turn.turnAdmissionId ?? api.runningAdmission(pending),
      ...this.queue(profile, raw.session_id, previous, raw) }
  }

  page(rows: unknown[]) { return this.api.toChatMessages(rows.filter(isRecord)) }

  backfill(current: Row, page: Row) {
    const rows = page.tail?.possiblyTruncated ? page.messages : this.api.unhideOpeningUserRows(page.messages)
    return { messages: this.api.mergeOlderTranscriptPage(current.messages, this.page(rows)), historyTail: page.tail }
  }

  persist(profile: string, id: string, state: Row) {
    this.api.persistInFlightTurnState({ ...state, storedSessionId: journalId(profile, state.storedSessionId || id) })
  }

  seed(state: Row, params: Row, display?: string) {
    const id = `user-${params.submission_id ?? params.input_id}`
    const time = Date.now()
    const refs = (Array.isArray(params.attachments) ? params.attachments : []).filter(isRecord)
      .flatMap(a => typeof a.path === 'string' ? [`@image:${a.path}`] : [])
    return this.api.seedSubmitTurn(state, time, id, params.display_kind === 'hidden' ? null : () => ({
      id, role: 'user', timestamp: time / 1000, parts: [this.api.textPart(display ?? params.text ?? '')], attachmentRefs: refs,
    }))
  }

  /** 原始准入回执独立于排队快照，不能用单个 ACK 抹掉同会话中其他排队项。 */
  accepted(profile: string, id: string, state: Row, params: Row, result: Row, display?: string) {
    const settled: { state: Row; tracked?: Row } = this.api.settleSubmit(state, params, result, display)
    const admission = result.admission_id
    if (!settled.tracked || !admission) return settled.state
    const key = canonicalSessionKey(state.storedSessionId || id, profile)
    const status = result.status === 'terminal' ? 'retired' : result.status
    this.api.trackPendingSubmission(key, { ...settled.tracked, id: admission, status })
    const known = this.api.readPendingSubmission(key, admission)
    if (!known || known.status === 'retired') return settled.state
    const queue = settled.state.queue ?? []
    const retained = new Set(queue.map((row: Row) => row.id))
    const receipts = new Map([[admission, known]])
    // 普通发送的首个 queued 回执也可能只是等待工作线程接单；它已有乐观消息。
    const project = params.queued || known.status !== 'queued' || retained.has(admission)
    return { ...settled.state, queue: project ? this.api.projectQueue(queue, receipts, new Map(), retained) : queue,
      ...(known.status === 'started' && state.busy ? { turnAdmissionId: admission } : {}) }
  }

  queue(profile: string, id: string, state: Row | undefined, raw: Row) {
    const rows = raw.pending_submissions ?? pendingSubmissions(raw.pending)
    if (!Array.isArray(rows)) return {}
    const fence = this.api.pendingSnapshotFence(raw.replay_epoch, raw.last_sequence ?? raw.seq)
    const key = canonicalSessionKey(raw.stored_session_id || state?.storedSessionId || id, profile)
    return this.api.applyPending(key, rows, fence, raw.queue_held, state)
  }

  retire(profile: string, id: string, admission: string) {
    this.api.trackPendingSubmission(canonicalSessionKey(id, profile), { id: admission, text: '', status: 'retired' })
  }

  close() { this.api.flushJournals() }
}
