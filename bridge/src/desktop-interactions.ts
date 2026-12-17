// 承接 Kotlin/Flutter 原生交互队列：只维护移动端展示/回执所需的待处理审批与澄清，
// 不复制官方协议转换。canonical 回复通过注入的 request 走已经接入的
// CanonicalDesktopProtocol（approval.respond / clarify.respond），真实 server→client
// 请求通过注入的 respond 走传输层应答。

import { canonicalProfile } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { isRecord } from './protocol.ts'

type Fields = Record<string, unknown>

type InteractionKind = 'approval' | 'clarify'
type Origin = 'event' | 'server'

interface Question {
  qid: string
  question: string
  choices: string[]
  freeForm: boolean
  multiSelect: boolean
}

interface Pending {
  kind: InteractionKind
  sessionId: string
  generation: number | null
  promptId: string
  /** 真实传输层 server→client 请求 id；canonical prompt 恒为 null。 */
  requestId: string | null
  choices: string[]
  freeForm: boolean
  needsReview: boolean
  questions: Question[]
  multiSelect: boolean
  lockedAnswers: Map<string, string | null>
  origin: Origin
  source: Fields
  timer?: ReturnType<typeof setTimeout>
}

interface SessionState {
  id: string
  prompts: Map<string, Pending>
  generation?: number
  authorityEpoch?: number
  replayEpoch?: string
  sequence?: number
  retiredEpochs: Set<string>
  replayRetired: Set<string>
  running: boolean
  turn?: string
}

export interface DesktopInteractionsDeps {
  request: (method: string, params: Fields) => Promise<unknown>
  respond: (params: Fields) => Promise<unknown>
  publish: (profile: string, id: string, prompts: Fields[]) => void
}

export interface DesktopServerRequest {
  requestId: string
  method: string
  params: Fields
}

const MAX_ID_CHARS = 512
const MAX_CHOICE_CHARS = 8000
const MAX_QUESTION_CHARS = 32768
const MAX_ANSWER_CHARS = 16384
const MAX_CHOICES = 64
const MAX_QUESTIONS = 16
const MAX_SESSIONS_PER_PROFILE = 32
const MAX_PROMPTS_PER_SESSION = 32
const MAX_RETIRED_EPOCHS = 32
const APPROVAL_CHOICES = new Set(['once', 'session', 'always', 'deny'])
const TERMINAL_PROMPT_TYPES = new Set(['approval.settled', 'clarify.settled'])

const fields = (value: unknown): Fields | null => (isRecord(value) ? value : null)

const integralNumber = (value: unknown): number | undefined => {
  if (typeof value !== 'number' || !Number.isFinite(value) || !Number.isInteger(value)) return undefined
  if (value < Number.MIN_SAFE_INTEGER || value > Number.MAX_SAFE_INTEGER) return undefined
  return value
}

const nonNegativeInteger = (value: unknown): number | undefined => {
  const number = integralNumber(value)
  return number !== undefined && number >= 0 ? number : undefined
}

const validId = (value: unknown): value is string =>
  typeof value === 'string' && value.trim().length > 0 && value.length <= MAX_ID_CHARS && !value.includes('\0')

const validQuestionText = (value: unknown): value is string =>
  typeof value === 'string' && value.trim().length > 0 && value.length <= MAX_QUESTION_CHARS && !value.includes('\0')

const validAnswerText = (value: string): boolean =>
  value.length <= MAX_ANSWER_CHARS && !value.includes('\0')

const summarize = (value: string): string => {
  if (value.length <= 240) return value
  let end = 239
  const code = value.charCodeAt(end - 1)
  if (code >= 0xd800 && code <= 0xdbff) end -= 1
  return `${value.slice(0, end)}…`
}

const cloneFields = (value: Fields): Fields => ({ ...value })

function parseChoices(raw: unknown): string[] | null {
  if (!Array.isArray(raw) || raw.length > MAX_CHOICES) return null
  const out: string[] = []
  for (const entry of raw) {
    if (typeof entry !== 'string') return null
    if (entry.trim().length === 0 || entry.length > MAX_CHOICE_CHARS || entry.includes('\0')) return null
    out.push(entry)
  }
  return out
}

function parseApprovalChoices(data: Fields): string[] | null {
  const choices = parseChoices(data.choices)
  if (!choices) return null
  if (choices.some(choice => !APPROVAL_CHOICES.has(choice))) return null
  const smartDenied = data.smart_denied
  const unrestricted =
    data.edit == null && (smartDenied == null || smartDenied === false)
  const allowSession = data.allow_session == null || data.allow_session === true
  const allowPermanent = data.allow_permanent == null || data.allow_permanent === true
  const seen = new Set<string>()
  const out: string[] = []
  for (const choice of choices) {
    if (seen.has(choice)) continue
    seen.add(choice)
    if (choice === 'session' && !(unrestricted && allowSession)) continue
    if (choice === 'always' && !(unrestricted && allowPermanent)) continue
    out.push(choice)
  }
  return out.length > 0 ? out : null
}

function parseQuestions(raw: unknown): Question[] | null {
  if (!Array.isArray(raw) || raw.length === 0 || raw.length > MAX_QUESTIONS) return null
  const out: Question[] = []
  const seen = new Set<string>()
  for (const entry of raw) {
    const map = fields(entry)
    if (!map) return null
    const qid = map.qid
    if (!validId(qid) || seen.has(qid)) return null
    seen.add(qid)
    const question = map.question
    if (!validQuestionText(question)) return null
    const choices = map.choices == null ? [] : parseChoices(map.choices)
    if (!choices) return null
    const rawMulti = map.multi_select
    let multi: boolean
    if (rawMulti == null) multi = false
    else if (typeof rawMulti === 'boolean') multi = rawMulti
    else return null
    out.push({
      qid,
      question,
      choices,
      freeForm: choices.length === 0,
      multiSelect: multi && choices.length > 0,
    })
  }
  return out
}

function parseCanonicalQuestion(payload: Fields, promptId: string): Question | null {
  const question = payload.question
  if (!validQuestionText(question)) return null
  const choices = payload.choices == null ? [] : parseChoices(payload.choices)
  if (!choices) return null
  const rawMulti = payload.multi_select
  let multi: boolean
  if (rawMulti == null) multi = false
  else if (typeof rawMulti === 'boolean') multi = rawMulti
  else return null
  return {
    qid: promptId,
    question,
    choices,
    freeForm: choices.length === 0,
    multiSelect: multi && choices.length > 0,
  }
}

function parseLockedAnswers(raw: unknown, questions: Question[]): Map<string, string | null> | null {
  if (raw == null) return new Map()
  const map = fields(raw)
  if (!map) return null
  const known = new Set(questions.map(question => question.qid))
  const out = new Map<string, string | null>()
  for (const [qid, value] of Object.entries(map)) {
    if (!known.has(qid)) return null
    if (value === null || value === undefined) {
      out.set(qid, null)
    } else if (typeof value === 'string') {
      if (value.length > MAX_ANSWER_CHARS || value.includes('\0')) return null
      out.set(qid, value)
    } else {
      return null
    }
  }
  return out
}

function parseCanonicalEvent(event: Fields): Pending | null {
  const type = event.type
  const expectedKind: InteractionKind | null =
    type === 'approval.request' ? 'approval' : type === 'clarify.request' ? 'clarify' : null
  if (!expectedKind) return null
  const payload = fields(event.payload)
  if (!payload) return null
  const payloadKind = payload.kind
  if (payloadKind != null && (typeof payloadKind !== 'string' || payloadKind !== expectedKind)) return null

  const envelopeSession = event.session_id
  const payloadSession = payload.session_id
  let sessionId: string
  if (envelopeSession != null) {
    if (typeof envelopeSession !== 'string') return null
    sessionId = envelopeSession
  } else if (payloadSession != null) {
    if (typeof payloadSession !== 'string') return null
    sessionId = payloadSession
  } else {
    return null
  }
  if (!validId(sessionId)) return null
  if (payloadSession != null) {
    if (typeof payloadSession !== 'string' || payloadSession !== sessionId) return null
  }

  const envelopeGenRaw = event.execution_generation
  const envelopeGen = envelopeGenRaw == null ? null : integralNumber(envelopeGenRaw)
  if (envelopeGenRaw != null && envelopeGen === null) return null
  const payloadGenRaw = payload.execution_generation
  const payloadGen = payloadGenRaw == null ? null : integralNumber(payloadGenRaw)
  if (payloadGenRaw != null && payloadGen === null) return null
  if (envelopeGen !== null && payloadGen !== null && envelopeGen !== payloadGen) return null
  const generation = envelopeGen ?? payloadGen
  if (generation == null || generation < 0) return null

  const promptId = payload.prompt_id
  if (!validId(promptId)) return null
  const rawRequestId = payload.request_id ?? event.request_id
  if (rawRequestId != null && !validId(rawRequestId)) return null

  if (expectedKind === 'approval') {
    const choices = parseApprovalChoices(payload)
    if (!choices) return null
    const hasEdit = payload.edit != null
    const needsReview = choices.some(choice => choice !== 'once' && choice !== 'deny') || hasEdit
    return {
      kind: 'approval',
      sessionId,
      generation,
      promptId,
      requestId: null,
      choices,
      freeForm: false,
      needsReview,
      questions: [],
      multiSelect: false,
      lockedAnswers: new Map(),
      origin: 'event',
      source: cloneFields(payload),
    }
  }

  const rawQuestions = payload.questions
  let questions: Question[]
  if (rawQuestions != null) {
    const parsed = parseQuestions(rawQuestions)
    if (!parsed) return null
    questions = parsed
  } else {
    const parsed = parseCanonicalQuestion(payload, promptId)
    if (!parsed) return null
    questions = [parsed]
  }
  const lockedAnswers = parseLockedAnswers(payload.answers, questions)
  if (!lockedAnswers) return null
  const first = questions[0]
  return {
    kind: 'clarify',
    sessionId,
    generation,
    promptId,
    requestId: null,
    choices: first.choices,
    freeForm: first.freeForm,
    needsReview: questions.length > 1 || questions.some(question => question.multiSelect),
    questions,
    multiSelect: first.multiSelect,
    lockedAnswers,
    origin: 'event',
    source: cloneFields(payload),
  }
}

function parseServerRequest(request: DesktopServerRequest): Pending | null {
  if (!isRecord(request)) return null
  const requestId = request.requestId
  if (!validId(requestId)) return null
  const method = request.method
  const kind: InteractionKind | null =
    method === 'approval' ? 'approval' : method === 'clarify' ? 'clarify' : null
  if (!kind) return null
  const params = fields(request.params)
  if (!params) return null
  const sessionId = params.session_id
  if (!validId(sessionId)) return null

  if (kind === 'approval') {
    const promptId = params.request_id
    if (!validId(promptId)) return null
    const choices = parseApprovalChoices(params)
    if (!choices) return null
    const rawKind = params.kind
    let cardKind: 'command' | 'access' | 'network'
    if (rawKind == null) cardKind = 'command'
    else if (rawKind === 'command' || rawKind === 'access' || rawKind === 'network') cardKind = rawKind
    else return null
    if (cardKind === 'access') {
      const path = params.path
      if (typeof path !== 'string' || path.trim().length === 0 || path.length > MAX_QUESTION_CHARS) return null
    }
    if (cardKind === 'network') {
      const host = params.host
      if (typeof host !== 'string' || host.trim().length === 0 || host.length > MAX_QUESTION_CHARS) return null
    }
    const hasEdit = params.edit != null
    const needsReview =
      choices.some(choice => choice !== 'once' && choice !== 'deny') ||
      cardKind !== 'command' ||
      hasEdit
    return {
      kind: 'approval',
      sessionId,
      generation: null,
      promptId,
      requestId,
      choices,
      freeForm: false,
      needsReview,
      questions: [],
      multiSelect: false,
      lockedAnswers: new Map(),
      origin: 'server',
      source: cloneFields(params),
    }
  }

  const questions = parseQuestions(params.questions)
  if (!questions) return null
  const lockedAnswers = parseLockedAnswers(params.answers, questions)
  if (!lockedAnswers) return null
  const rawPromptId = params.prompt_id ?? params.request_id
  let promptId: string
  if (rawPromptId == null) promptId = requestId
  else if (typeof rawPromptId === 'string' && validId(rawPromptId)) promptId = rawPromptId
  else return null

  const first = questions[0]
  return {
    kind: 'clarify',
    sessionId,
    generation: null,
    promptId,
    requestId,
    choices: first.choices,
    freeForm: first.freeForm,
    needsReview: questions.length > 1 || questions.some(question => question.multiSelect),
    questions,
    multiSelect: first.multiSelect,
    lockedAnswers,
    origin: 'server',
    source: cloneFields(params),
  }
}

function parseJsonStringArray(raw: string): string[] | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    return null
  }
  if (!Array.isArray(parsed)) return null
  const out: string[] = []
  for (const value of parsed) {
    if (typeof value !== 'string') return null
    if (value.length === 0 || value.length > MAX_CHOICE_CHARS || value.includes('\0')) return null
    out.push(value)
  }
  return out
}

function validAnswer(question: Question, answer: string, allowEmptySkip: boolean): boolean {
  if (!validAnswerText(answer)) return false
  if (answer.length === 0) return allowEmptySkip
  if (answer.trim().length === 0) return false
  if (question.multiSelect) {
    if (question.choices.length > 0 && question.choices.includes(answer)) return true
    const parsed = parseJsonStringArray(answer)
    if (!parsed) return false
    if (question.choices.length > 0 && parsed.some(value => !question.choices.includes(value))) return false
    return true
  }
  if (question.choices.length > 0) return question.choices.includes(answer)
  return question.freeForm
}

function matchesSettled(pending: Pending, event: Fields): boolean {
  if (pending.origin !== 'event') return false
  const type = event.type
  const expected = pending.kind === 'approval' ? 'approval.settled' : 'clarify.settled'
  if (type !== expected) return false
  const payload = fields(event.payload)
  if (!payload) return false
  const settledPrompt = payload.prompt_id
  if (!validId(settledPrompt) || settledPrompt !== pending.promptId) return false

  const envelopeSession = event.session_id
  const payloadSession = payload.session_id
  if (envelopeSession == null && payloadSession == null) return false
  if (envelopeSession != null) {
    if (typeof envelopeSession !== 'string' || envelopeSession !== pending.sessionId) return false
  }
  if (payloadSession != null) {
    if (typeof payloadSession !== 'string' || payloadSession !== pending.sessionId) return false
  }

  const envelopeGenRaw = event.execution_generation
  const envelopeGen = envelopeGenRaw == null ? null : integralNumber(envelopeGenRaw)
  if (envelopeGenRaw != null && envelopeGen === null) return false
  const payloadGenRaw = payload.execution_generation
  const payloadGen = payloadGenRaw == null ? null : integralNumber(payloadGenRaw)
  if (payloadGenRaw != null && payloadGen === null) return false
  if (envelopeGen !== null && payloadGen !== null && envelopeGen !== payloadGen) return false
  const eventGen = envelopeGen ?? payloadGen
  if (pending.generation != null && (eventGen === null || eventGen !== pending.generation)) return false
  return true
}

function projectPrompt(pending: Pending): Fields {
  const raw = pending.source
  return {
    ...raw,
    kind: pending.kind,
    approvalKind: raw.kind ?? null,
    prompt_id: pending.promptId,
    requestId: pending.requestId,
    execution_generation: pending.generation,
    choices: [...pending.choices],
    session_id: pending.sessionId,
  }
}

const promptKey = (pending: Pending): string =>
  `${pending.kind}\0${pending.requestId ?? pending.promptId}`

const promptProjectionKey = (prompts: Iterable<Pending>): string => {
  const projected: Fields[] = []
  for (const prompt of prompts) projected.push(projectPrompt(prompt))
  return JSON.stringify(projected)
}

const isTimeoutError = (error: unknown): boolean =>
  error instanceof Error && /request timed out/i.test(error.message)

const retryTimeout = <T>(run: () => Promise<T>): Promise<T> =>
  run().catch(error => {
    if (!isTimeoutError(error)) throw error
    return run()
  })

/**
 * 一个实例对应一个后端连接/后端实例；Profile 与会话在实例内部再隔离。
 * close 后不再接受任何事件或回执，并清空计时器与待处理队列。
 */
export class DesktopInteractions {
  private readonly profiles = new Map<string, Map<string, SessionState>>()
  private readonly inFlight = new Set<Pending>()
  private readonly inFlightKeys = new Set<string>()
  private closed = false

  constructor(private readonly deps: DesktopInteractionsDeps) {}

  private profileSessions(profile: string): Map<string, SessionState> {
    let sessions = this.profiles.get(profile)
    if (!sessions) {
      sessions = new Map()
      this.profiles.set(profile, sessions)
    }
    return sessions
  }

  private touch(profile: string, session: SessionState): void {
    const sessions = this.profileSessions(profile)
    if (sessions.get(session.id) === session) {
      sessions.delete(session.id)
      sessions.set(session.id, session)
    }
  }

  private getSession(profile: string, id: string, create: boolean): SessionState | undefined {
    const sessions = this.profileSessions(profile)
    const existing = sessions.get(id)
    if (existing) {
      this.touch(profile, existing)
      return existing
    }
    if (!create) return undefined
    if (sessions.size >= MAX_SESSIONS_PER_PROFILE) {
      let victim: SessionState | undefined
      for (const candidate of sessions.values()) {
        if (candidate.prompts.size === 0) {
          victim = candidate
          break
        }
      }
      victim ??= sessions.values().next().value
      if (victim) {
        sessions.delete(victim.id)
        const hadPrompts = victim.prompts.size > 0
        this.clearPrompts(victim)
        if (!this.closed && hadPrompts) this.deps.publish(profile, victim.id, [])
      }
    }
    const created: SessionState = {
      id,
      prompts: new Map(),
      retiredEpochs: new Set(),
      replayRetired: new Set(),
      running: false,
    }
    sessions.set(id, created)
    return created
  }

  private retire(set: Set<string>, value: string | number | undefined): void {
    if (value === undefined) return
    set.add(String(value))
    while (set.size > MAX_RETIRED_EPOCHS) {
      const oldest = set.values().next().value
      if (oldest === undefined) break
      set.delete(oldest)
    }
  }

  private clearTimer(pending: Pending): void {
    if (pending.timer !== undefined) {
      clearTimeout(pending.timer)
      pending.timer = undefined
    }
  }

  private clearPrompts(session: SessionState): void {
    for (const pending of session.prompts.values()) this.clearTimer(pending)
    session.prompts.clear()
  }

  private scheduleTimeout(profile: string, session: SessionState, pending: Pending): void {
    this.clearTimer(pending)
    const secondsRaw = pending.source.timeout_s
    if (typeof secondsRaw !== 'number' || !Number.isFinite(secondsRaw)) return
    const seconds = Math.trunc(secondsRaw)
    if (seconds < 1 || seconds > 86400) return
    const timer = setTimeout(() => {
      void this.refreshAfterTimeout(profile, session, pending)
    }, seconds * 1000)
    timer.unref?.()
    pending.timer = timer
  }

  private async refreshAfterTimeout(profile: string, session: SessionState, pending: Pending): Promise<void> {
    if (this.closed) return
    pending.timer = undefined
    if (session.prompts.get(promptKey(pending)) !== pending) return
    try {
      const result = await this.deps.request('session.resume', {
        session_id: session.id,
        profile,
      })
      if (this.closed) return
      if (isRecord(result) && result.session_id === session.id) {
        this.snapshot(profile, result)
      }
    } catch {
      // 以 Gateway 快照为准；失败不代替用户做决定。
    }
  }

  private putPrompt(session: SessionState, pending: Pending): boolean {
    const key = promptKey(pending)
    const existing = session.prompts.get(key)
    if (!existing && session.prompts.size >= MAX_PROMPTS_PER_SESSION) return false
    if (existing) this.clearTimer(existing)
    session.prompts.set(key, pending)
    return true
  }

  private emit(profile: string, session: SessionState, beforeKey: string): void {
    if (this.closed) return
    const afterKey = promptProjectionKey(session.prompts.values())
    if (afterKey === beforeKey) return
    const prompts: Fields[] = []
    for (const pending of session.prompts.values()) prompts.push(projectPrompt(pending))
    this.deps.publish(profile, session.id, prompts)
  }

  snapshot(profileArg: string, raw: Fields): void {
    if (this.closed || !isRecord(raw)) return
    const profile = canonicalProfile(profileArg)
    const sessionId = raw.session_id
    if (!validId(sessionId)) return

    const generationRaw = raw.execution_generation
    const generation = generationRaw == null ? undefined : nonNegativeInteger(generationRaw)
    if (generationRaw != null && generation === undefined) return
    const epochRaw = raw.authority_epoch
    const authorityEpoch = epochRaw == null ? undefined : nonNegativeInteger(epochRaw)
    if (epochRaw != null && authorityEpoch === undefined) return
    const replayEpoch =
      typeof raw.replay_epoch === 'string' && raw.replay_epoch.trim().length > 0 ? raw.replay_epoch : undefined
    const lastSequence = raw.last_sequence == null ? undefined : nonNegativeInteger(raw.last_sequence)
    if (raw.last_sequence != null && lastSequence === undefined) return

    const session = this.getSession(profile, sessionId, true)!
    const epochKey = authorityEpoch === undefined ? undefined : String(authorityEpoch)
    if (epochKey !== undefined && session.retiredEpochs.has(epochKey)) return
    if (replayEpoch !== undefined && session.replayRetired.has(replayEpoch)) return
    if (authorityEpoch !== undefined && session.authorityEpoch !== undefined && authorityEpoch < session.authorityEpoch) return
    const newOwner =
      authorityEpoch !== undefined &&
      session.authorityEpoch !== undefined &&
      authorityEpoch !== session.authorityEpoch
    if (
      !newOwner &&
      generation !== undefined &&
      session.generation !== undefined &&
      generation < session.generation
    ) {
      return
    }
    if (
      replayEpoch !== undefined &&
      replayEpoch === session.replayEpoch &&
      lastSequence !== undefined &&
      session.sequence !== undefined &&
      lastSequence < session.sequence
    ) {
      return
    }
    if (
      replayEpoch === undefined &&
      session.replayEpoch === undefined &&
      lastSequence !== undefined &&
      session.sequence !== undefined &&
      lastSequence < session.sequence &&
      (authorityEpoch === undefined || authorityEpoch === session.authorityEpoch)
    ) {
      return
    }

    const beforeKey = promptProjectionKey(session.prompts.values())
    const epochChanged =
      authorityEpoch !== undefined &&
      session.authorityEpoch !== undefined &&
      authorityEpoch !== session.authorityEpoch
    const generationChanged =
      generation !== undefined && session.generation !== undefined && generation !== session.generation
    if (epochChanged || generationChanged) this.clearPrompts(session)

    if (epochChanged) this.retire(session.retiredEpochs, session.authorityEpoch)
    if (authorityEpoch !== undefined) session.authorityEpoch = authorityEpoch
    if (generation !== undefined) session.generation = generation
    if (replayEpoch !== undefined && replayEpoch !== session.replayEpoch) {
      this.retire(session.replayRetired, session.replayEpoch)
      session.replayEpoch = replayEpoch
      session.sequence = lastSequence
    } else if (lastSequence !== undefined) {
      session.sequence = lastSequence
    }
    if (typeof raw.running === 'boolean') session.running = raw.running
    session.turn = undefined

    const canonicalPrompts = new Map<string, Pending>()
    const rawCanonicalKinds = new Map<string, InteractionKind>()
    let hasCanonicalList = false
    if (Array.isArray(raw.prompts)) {
      hasCanonicalList = true
      for (const entry of raw.prompts) {
        const record = fields(entry)
        if (!record) continue
        const promptKind = record.kind
        if (promptKind !== 'approval' && promptKind !== 'clarify') continue
        const promptId = record.prompt_id
        if (validId(promptId)) rawCanonicalKinds.set(promptId, promptKind)
        const envelope: Fields = {
          type: `${promptKind}.request`,
          session_id: sessionId,
          ...(generation !== undefined ? { execution_generation: generation } : {}),
          payload: record,
        }
        const parsed = parseCanonicalEvent(envelope)
        if (!parsed) continue
        if (generation !== undefined && parsed.generation !== generation) continue
        canonicalPrompts.set(promptKey(parsed), parsed)
      }
    }

    const serverPrompts = new Map<string, Pending>()
    if (Array.isArray(raw.open_requests)) {
      for (const entry of raw.open_requests) {
        const record = fields(entry)
        if (!record) continue
        const requestId = typeof record.id === 'string'
          ? record.id
          : typeof record.request_id === 'string'
            ? record.request_id
            : ''
        if (!validId(requestId)) continue
        const method = record.method
        if (typeof method !== 'string') continue
        const rawParams = fields(record.params)
        if (!rawParams) continue
        // 官方 CanonicalDesktopProtocol.result 会把 canonical prompts 追加成
        // synthetic open_requests；它们不是真实传输层请求，绝不能登记为
        // gateway.respond 可回复的 ServerRequest。
        const canonicalKind = rawCanonicalKinds.get(requestId)
        if (canonicalKind !== undefined && method === canonicalKind) continue
        if (rawParams.session_id != null && rawParams.session_id !== sessionId) continue
        const params =
          rawParams.session_id == null ? { ...rawParams, session_id: sessionId } : cloneFields(rawParams)
        const parsed = parseServerRequest({ requestId, method, params })
        if (!parsed) continue
        serverPrompts.set(promptKey(parsed), parsed)
      }
    }

    const next = new Map<string, Pending>()
    const keepCanonical = !hasCanonicalList
    for (const [key, existing] of session.prompts) {
      if (existing.origin === 'server') {
        const replacement = serverPrompts.get(key)
        if (replacement) {
          this.clearTimer(existing)
          next.set(key, replacement)
        } else {
          this.clearTimer(existing)
        }
      } else if (keepCanonical || canonicalPrompts.has(key)) {
        const replacement = canonicalPrompts.get(key)
        if (replacement) {
          this.clearTimer(existing)
          next.set(key, replacement)
        } else {
          next.set(key, existing)
        }
      } else {
        this.clearTimer(existing)
      }
    }
    for (const [key, pending] of serverPrompts) {
      if (!next.has(key)) next.set(key, pending)
    }
    for (const [key, pending] of canonicalPrompts) {
      if (!next.has(key)) next.set(key, pending)
    }
    session.prompts = next
    for (const pending of next.values()) this.scheduleTimeout(profile, session, pending)
    this.touch(profile, session)
    this.emit(profile, session, beforeKey)
  }

  event(profileArg: string, rawEvent: Fields): void {
    if (this.closed || !isRecord(rawEvent)) return
    const profile = canonicalProfile(profileArg)
    const type = rawEvent.type
    if (typeof type !== 'string' || type.trim().length === 0) return
    const payload = fields(rawEvent.payload) ?? {}
    const envelopeSession = rawEvent.session_id
    const payloadSession = payload.session_id
    if (envelopeSession != null && payloadSession != null && envelopeSession !== payloadSession) return
    const rawSession = envelopeSession ?? payloadSession
    if (!validId(rawSession)) return
    const sessionId = rawSession

    let canonicalPrompt: Pending | null = null
    if (type === 'approval.request' || type === 'clarify.request') {
      canonicalPrompt = parseCanonicalEvent(rawEvent)
      if (!canonicalPrompt) return
    }

    const generation = nonNegativeInteger(
      rawEvent.execution_generation ?? payload.execution_generation,
    )
    const authorityEpoch = nonNegativeInteger(
      rawEvent.authority_epoch ?? payload.authority_epoch,
    )
    const replayEpoch =
      typeof rawEvent.replay_epoch === 'string' && rawEvent.replay_epoch.trim().length > 0
        ? rawEvent.replay_epoch
        : undefined
    const seq = nonNegativeInteger(rawEvent.seq)

    const session = this.getSession(profile, sessionId, true)!
    if (replayEpoch !== undefined && session.replayRetired.has(replayEpoch)) return
    if (
      seq !== undefined &&
      (replayEpoch === undefined || replayEpoch === session.replayEpoch) &&
      session.sequence !== undefined &&
      seq <= session.sequence
    ) {
      return
    }
    if (authorityEpoch !== undefined && session.authorityEpoch !== undefined) {
      if (authorityEpoch < session.authorityEpoch) return
      if (authorityEpoch === session.authorityEpoch && session.retiredEpochs.has(String(authorityEpoch))) return
    }
    if (authorityEpoch !== undefined && session.retiredEpochs.has(String(authorityEpoch))) return

    const newEpoch =
      authorityEpoch !== undefined &&
      session.authorityEpoch !== undefined &&
      authorityEpoch > session.authorityEpoch
    const newGeneration =
      generation !== undefined &&
      session.generation !== undefined &&
      generation !== session.generation
    if (generation !== undefined && !newEpoch && session.generation !== undefined && generation < session.generation) {
      return
    }

    const beforeKey = promptProjectionKey(session.prompts.values())
    const changed = newEpoch || newGeneration
    if (changed) this.clearPrompts(session)

    if (newEpoch) {
      this.retire(session.retiredEpochs, session.authorityEpoch)
      session.authorityEpoch = authorityEpoch
    } else if (authorityEpoch !== undefined && session.authorityEpoch === undefined) {
      session.authorityEpoch = authorityEpoch
    }
    if (generation !== undefined) {
      if (session.generation === undefined) session.generation = generation
      else if (newGeneration || newEpoch) session.generation = generation
    }
    if (replayEpoch !== undefined && replayEpoch !== session.replayEpoch) {
      this.retire(session.replayRetired, session.replayEpoch)
      session.replayEpoch = replayEpoch
      session.sequence = seq
    } else if (seq !== undefined) {
      session.sequence = seq
    }

    if (canonicalPrompt) {
      if (session.generation !== undefined && canonicalPrompt.generation !== session.generation) {
        this.emit(profile, session, beforeKey)
        return
      }
      session.running = true
      if (this.putPrompt(session, canonicalPrompt)) {
        this.scheduleTimeout(profile, session, canonicalPrompt)
      }
    } else if (TERMINAL_PROMPT_TYPES.has(type)) {
      for (const [key, pending] of [...session.prompts]) {
        if (matchesSettled(pending, rawEvent)) {
          this.clearTimer(pending)
          session.prompts.delete(key)
        }
      }
    } else if (type === 'request.cancel') {
      const id =
        typeof payload.id === 'string'
          ? payload.id
          : typeof payload.request_id === 'string'
            ? payload.request_id
            : ''
      if (id) {
        for (const [key, pending] of [...session.prompts]) {
          if (
            (pending.requestId !== null && pending.requestId === id) ||
            (pending.requestId === null && pending.promptId === id)
          ) {
            this.clearTimer(pending)
            session.prompts.delete(key)
          }
        }
      }
    } else if (
      type === 'approval.cancelled' ||
      type === 'clarify.cancelled' ||
      type === 'approval.cancel' ||
      type === 'clarify.cancel'
    ) {
      const kind: InteractionKind = type.startsWith('approval') ? 'approval' : 'clarify'
      const ids = new Set<string>()
      if (Array.isArray(payload.request_ids)) {
        for (const id of payload.request_ids) if (typeof id === 'string' && id) ids.add(id)
      }
      for (const key of ['prompt_id', 'request_id', 'id'] as const) {
        const value = payload[key]
        if (typeof value === 'string' && value) ids.add(value)
      }
      for (const [key, pending] of [...session.prompts]) {
        if (pending.kind !== kind) continue
        const matches =
          ids.size === 0 ||
          ids.has(pending.promptId) ||
          (pending.requestId !== null && ids.has(pending.requestId))
        if (matches) {
          this.clearTimer(pending)
          session.prompts.delete(key)
        }
      }
    } else if (type === 'message.start') {
      const turn = typeof payload.turn_id === 'string' ? payload.turn_id : undefined
      if (!session.running || turn === undefined || turn !== session.turn) {
        this.clearPrompts(session)
      }
      session.running = true
      session.turn = turn
    } else if (type === 'session.info') {
      if (payload.running === true) {
        if (!session.running) {
          this.clearPrompts(session)
          session.turn = undefined
        }
        session.running = true
      } else if (payload.running === false) {
        if (session.running) {
          this.clearPrompts(session)
          session.turn = undefined
        }
        session.running = false
      }
    } else if (type === 'message.complete' || type === 'error' || type === 'message.error') {
      this.clearPrompts(session)
      session.running = false
      session.turn = undefined
    }

    this.emit(profile, session, beforeKey)
  }

  server(profileArg: string, request: DesktopServerRequest): void {
    if (this.closed || !isRecord(request)) return
    const profile = canonicalProfile(profileArg)
    const pending = parseServerRequest(request)
    if (!pending) return
    const session = this.getSession(profile, pending.sessionId, true)!
    const beforeKey = promptProjectionKey(session.prompts.values())
    if (this.putPrompt(session, pending)) {
      this.scheduleTimeout(profile, session, pending)
    }
    this.touch(profile, session)
    this.emit(profile, session, beforeKey)
  }

  private findPending(params: Fields): { session: SessionState; pending: Pending; profile: string } | null {
    const profile = canonicalProfile(params.profile)
    const sessionId = params.session_id
    if (typeof sessionId !== 'string') return null
    const session = this.getSession(profile, sessionId, false)
    if (!session) return null
    const requestId = typeof params.requestId === 'string' ? params.requestId : null
    const promptId = typeof params.prompt_id === 'string' ? params.prompt_id : null
    if (promptId === null) return null
    const generation = integralNumber(params.execution_generation) ?? null
    const kind = params.kind
    let found: Pending | null = null
    for (const pending of session.prompts.values()) {
      if (pending.kind !== kind) continue
      if (pending.requestId !== requestId) continue
      if (pending.promptId !== promptId) continue
      if (requestId === null && pending.generation !== generation) continue
      found = pending
      break
    }
    return found ? { session, pending: found, profile } : null
  }

  private buildCall(
    profile: string,
    pending: Pending,
    params: Fields,
    answer: string,
  ): { type: 'request'; method: string; params: Fields } | { type: 'respond'; params: Fields } | null {
    const answerMap = isRecord(params.answers) ? params.answers : null
    if (answerMap) {
      if (pending.kind !== 'clarify') return null
      const answers: Record<string, string> = {}
      for (const [qid, value] of Object.entries(answerMap)) {
        if (typeof value !== 'string' || !validAnswerText(value)) return null
        answers[qid] = value
      }
      if (pending.origin === 'event') {
        if (pending.questions.length !== 1) return null
        const entries = Object.entries(answers)
        if (entries.length !== 1) return null
        const [qid, value] = entries[0]
        const question = pending.questions[0]
        if (qid !== question.qid && qid !== pending.promptId) return null
        if (!validAnswer(question, value, true)) return null
        const generation = pending.generation
        if (generation == null) return null
        return {
          type: 'request',
          method: 'clarify.respond',
          params: {
            session_id: pending.sessionId,
            execution_generation: generation,
            prompt_id: pending.promptId,
            answer: value,
            profile,
          },
        }
      }
      if (pending.requestId === null || pending.questions.length === 0) return null
      if (Object.keys(answers).length !== pending.questions.length) return null
      const questionById = new Map(pending.questions.map(question => [question.qid, question]))
      for (const [qid, value] of Object.entries(answers)) {
        const question = questionById.get(qid)
        if (!question) return null
        if (!validAnswer(question, value, true)) return null
      }
      return {
        type: 'respond',
        params: {
          requestId: pending.requestId,
          result: { answers: { ...answers } },
        },
      }
    }

    if (pending.kind === 'approval') {
      if (answer.length === 0 || !pending.choices.includes(answer)) return null
      if (pending.origin === 'event') {
        const generation = pending.generation
        if (generation == null) return null
        return {
          type: 'request',
          method: 'approval.respond',
          params: {
            session_id: pending.sessionId,
            execution_generation: generation,
            prompt_id: pending.promptId,
            choice: answer,
            profile,
          },
        }
      }
      if (pending.requestId === null) return null
      const rawReason = typeof params.reason === 'string' ? params.reason.trim() : ''
      const result: Fields = { choice: answer }
      if (answer === 'deny' && rawReason.length > 0) result.reason = rawReason
      return {
        type: 'respond',
        params: { requestId: pending.requestId, result },
      }
    }

    if (pending.questions.length !== 1) return null
    const question = pending.questions[0]
    if (!validAnswer(question, answer, true)) return null
    if (pending.origin === 'event') {
      const generation = pending.generation
      if (generation == null) return null
      return {
        type: 'request',
        method: 'clarify.respond',
        params: {
          session_id: pending.sessionId,
          execution_generation: generation,
          prompt_id: pending.promptId,
          answer,
          profile,
        },
      }
    }
    if (pending.requestId === null) return null
    return {
      type: 'respond',
      params: {
        requestId: pending.requestId,
        result: { answers: { [question.qid]: answer } },
      },
    }
  }

  private flightKey(profile: string, pending: Pending): string {
    return JSON.stringify([
      profile,
      pending.sessionId,
      pending.origin,
      pending.kind,
      pending.requestId,
      pending.promptId,
      pending.generation,
    ])
  }

  private accepted(pending: Pending, result: unknown): boolean {
    if (pending.origin === 'event') {
      if (result === undefined) return true
      if (!isRecord(result)) return false
      return (
        result.prompt_id === pending.promptId &&
        (result.status === 'resolved' || result.status === 'already_resolved')
      )
    }
    if (result === undefined || result === true) return true
    if (!isRecord(result)) return false
    return result.delivered === true
  }

  async answer(params: Fields): Promise<boolean> {
    if (this.closed || !isRecord(params)) return false
    const found = this.findPending(params)
    if (!found) return false
    const { session, pending, profile } = found
    const answer = params.answer
    if (typeof answer !== 'string') return false
    if (params.kind !== pending.kind) return false

    const call = this.buildCall(profile, pending, params, answer)
    if (!call) return false

    const flightKey = this.flightKey(profile, pending)
    if (this.inFlight.has(pending) || this.inFlightKeys.has(flightKey)) return false
    this.inFlight.add(pending)
    this.inFlightKeys.add(flightKey)

    try {
      let result: unknown
      try {
        if (call.type === 'request') {
          result = await (call.method === 'approval.respond'
            ? retryTimeout(() => this.deps.request(call.method, call.params))
            : this.deps.request(call.method, call.params))
        } else {
          result = await this.deps.respond(call.params)
        }
      } catch {
        return false
      }
      if (this.closed) return false
      const ok = this.accepted(pending, result)
      if (ok) {
        const key = promptKey(pending)
        if (session.prompts.get(key) === pending) {
          const beforeKey = promptProjectionKey(session.prompts.values())
          this.clearTimer(pending)
          session.prompts.delete(key)
          this.emit(profile, session, beforeKey)
        }
      }
      return ok
    } finally {
      this.inFlight.delete(pending)
      this.inFlightKeys.delete(flightKey)
    }
  }

  close(): void {
    if (this.closed) return
    this.closed = true
    this.inFlight.clear()
    this.inFlightKeys.clear()
    for (const [profile, sessions] of this.profiles) {
      for (const session of sessions.values()) {
        const hadPrompts = session.prompts.size > 0
        this.clearPrompts(session)
        if (hadPrompts) {
          try {
            this.deps.publish(profile, session.id, [])
          } catch {
            // 关闭阶段只做尽力撤销。
          }
        }
      }
    }
    this.profiles.clear()
  }
}
