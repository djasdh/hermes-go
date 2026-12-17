// prompt.submit 的持久化待确认日志：复用锁定版官方 Desktop 的 preparedJournal（CAS +
// 原子私有写入 + 损坏隔离）与准备好的提交键规则。发送前先落盘，只有匹配官方成功
// 回执才移除；错误或不确定回执保持待恢复，后续只能由显式且同身份同内容的调用重试。
import { createHash } from 'node:crypto'
import path from 'node:path'

import { canonicalProfile } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { preparedJournal } from '../../third_party/hermes-desktop/electron/prepared-submissions.ts'
import { preparedSubmissionKey } from '../../third_party/hermes-desktop/src/app/session/hooks/use-prompt-actions/prepared-submissions.ts'
import { randomUuid } from '../../third_party/hermes-shared/src/session-http-mutations.ts'

type Fields = Record<string, unknown>

export interface DesktopPreparedSubmission {
  id: string
  owner: { connectionId: string; profile: string }
  attachments: unknown[]
  text: string
  displayText?: string
  params: Fields
  /** 完整原始参数的摘要，用于同 ID 同内容校验；日志中不保存原始敏感字段。 */
  fingerprint: string
  /** 官方 preparedJournal 的复合键，pending 返回时便于调用方定位。 */
  key: string
}

interface KeyedEntry extends Omit<DesktopPreparedSubmission, 'key'> {}

interface InFlight {
  fingerprint: string
  promise: Promise<unknown>
}

// 同进程内同类或不同 DesktopJournal 实例共享同一 in-flight 表，防止同一提交并发发送。
const inFlight = new Map<string, InFlight>()
// 已确认身份在本进程内的内容记忆：确认移除后，同 ID 不同内容仍不得伪装成新发送。
const admitted = new Map<string, string>()

const SUCCESS_STATUSES = new Set(['queued', 'started', 'terminal', 'unknown'])
const SENSITIVE_KEY = /(auth|token|secret|password|passwd|api[-_]?key|credential|cookie|authorization|headers)/i

function isRecord(value: unknown): value is Fields {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function canonicalJson(value: unknown): string {
  const normalize = (input: unknown): unknown => {
    if (Array.isArray(input)) {
      return input.map(item => normalize(item === undefined ? null : item))
    }

    if (isRecord(input)) {
      const out: Fields = {}

      for (const key of Object.keys(input).sort()) {
        const item = input[key]

        if (item !== undefined) out[key] = normalize(item)
      }

      return out
    }

    if (typeof input === 'number' && !Number.isFinite(input)) return null

    return input
  }

  return JSON.stringify(normalize(value))
}

function fingerprintOf(value: unknown): string {
  return createHash('sha256').update(canonicalJson(value)).digest('hex')
}

function sanitizeString(value: string): string {
  if (!/^(https?|wss?):\/\//i.test(value)) return value

  try {
    const url = new URL(value)

    if (url.username || url.password) return '[redacted-url]'

    for (const key of url.searchParams.keys()) {
      if (SENSITIVE_KEY.test(key)) return '[redacted-url]'
    }
  } catch {
    // 非法 URL 仍按普通字符串保存，不猜测内容。
  }

  return value
}

function sanitizeValue(value: unknown, key?: string): unknown {
  if (key !== undefined && SENSITIVE_KEY.test(key)) return '[redacted]'
  if (typeof value === 'string') return sanitizeString(value)
  if (Array.isArray(value)) return value.map(item => sanitizeValue(item))

  if (isRecord(value)) {
    const out: Fields = {}

    for (const [childKey, childValue] of Object.entries(value)) {
      out[childKey] = sanitizeValue(childValue, childKey)
    }

    return out
  }

  return value
}

function sanitizeParams(params: Fields): Fields {
  return sanitizeValue(params) as Fields
}

function isKeyedEntry(value: unknown): value is KeyedEntry {
  return isRecord(value) && typeof value.id === 'string' && isRecord(value.params)
    && typeof value.fingerprint === 'string' && isRecord(value.owner)
}

function entryProfile(entry: KeyedEntry): string {
  return typeof entry.owner.profile === 'string'
    ? canonicalProfile(entry.owner.profile)
    : canonicalProfile(entry.params.profile)
}

function entrySession(entry: KeyedEntry): string | undefined {
  return typeof entry.params.session_id === 'string' ? entry.params.session_id : undefined
}

function conflictError(): Error {
  return Object.assign(
    new Error('Prepared submission conflict: submission_id was already journaled with different content'),
    { code: 'SUBMISSION_ID_CONFLICT' },
  )
}

function isOfficialSuccessReceipt(result: unknown, submissionId: string, sessionId: string): boolean {
  if (!isRecord(result)) return false

  const sessionMatches = result.session_id === undefined || result.session_id === sessionId

  if (!sessionMatches) return false

  if (result.voice_stopped === true) {
    const ackId = result.submission_id ?? result.admission_id
    return ackId === undefined || ackId === submissionId
  }

  const ackId = result.submission_id ?? result.admission_id

  return ackId === submissionId
    && typeof result.status === 'string'
    && SUCCESS_STATUSES.has(result.status)
}

function normalizeAttachments(params: Fields): unknown[] {
  return Array.isArray(params.attachments) ? params.attachments : []
}

function keyAttachments(params: Fields): Array<{ id?: string; occurrenceId?: string }> {
  return normalizeAttachments(params).map((attachment, index) => {
    if (isRecord(attachment)) {
      return {
        ...(typeof attachment.occurrenceId === 'string' ? { occurrenceId: attachment.occurrenceId } : {}),
        ...(typeof attachment.id === 'string' ? { id: attachment.id }
          : typeof attachment.path === 'string' ? { id: attachment.path }
            : { id: `attachment-${index}` }),
      }
    }

    return { id: `attachment-${index}` }
  })
}

export class DesktopJournal {
  private readonly directory: string
  private readonly backend: string
  private readonly backendDigest: string

  constructor(directory: string, backend: string) {
    if (typeof directory !== 'string' || !directory) {
      throw new Error('DesktopJournal requires a journal directory')
    }
    if (typeof backend !== 'string' || !backend) {
      throw new Error('DesktopJournal requires a backend identity')
    }

    this.directory = path.resolve(directory)
    this.backend = backend
    // 只保留摘要：原始后端地址（可能带认证 URL/令牌）不会进入文件名、键或日志内容。
    this.backendDigest = createHash('sha256').update(backend).digest('hex')
  }

  private store() {
    return preparedJournal(this.directory, this.backend)
  }

  /** 查询该后端、Profile、会话下仍待确认的输入。每次读盘，重开实例可见。 */
  async pending(profile: string, sessionId: string): Promise<DesktopPreparedSubmission[]> {
    const normalizedProfile = canonicalProfile(profile)
    const journal = this.store().read()
    const results: DesktopPreparedSubmission[] = []

    for (const key of Object.keys(journal).sort()) {
      const entry = journal[key]

      if (!isKeyedEntry(entry)) continue
      if (entryProfile(entry) !== normalizedProfile) continue
      if (entrySession(entry) !== sessionId) continue

      results.push({ ...entry, key })
    }

    return results
  }

  /**
   * 先持久化 prompt.submit 参数，再调用 send。只有官方成功回执（身份与会话匹配且
   * status 为 queued/started/terminal/unknown，或匹配的 voice_stopped）才移除；
   * send 抛错或回执不匹配都保留待恢复，不自动重发。
   */
  async submit(
    params: Record<string, unknown>,
    send: (params: Record<string, unknown>) => Promise<unknown>,
  ): Promise<unknown> {
    if (!isRecord(params)) throw new Error('prompt.submit params must be an object')
    if (typeof send !== 'function') throw new Error('prompt.submit send must be a function')

    const sessionId = params.session_id

    if (typeof sessionId !== 'string' || !sessionId) {
      throw new Error('prompt.submit requires session_id')
    }

    const profile = canonicalProfile(params.profile)
    const providedId = params.submission_id ?? params.input_id
    let submissionId: string

    if (providedId === undefined) {
      submissionId = randomUuid()
    } else if (typeof providedId === 'string' && providedId) {
      submissionId = providedId
    } else {
      throw new Error('prompt.submit has an invalid submission_id')
    }

    const outgoing: Fields = params.submission_id === undefined && params.input_id === undefined
      ? { ...params, submission_id: submissionId }
      : { ...params }
    const fingerprint = fingerprintOf(outgoing)
    const flightKey = `${this.directory}\0${this.backendDigest}\0${profile}\0${sessionId}\0${submissionId}`
    const running = inFlight.get(flightKey)

    if (running) {
      if (running.fingerprint !== fingerprint) throw conflictError()

      return running.promise
    }

    const previous = admitted.get(flightKey)

    if (previous !== undefined && previous !== fingerprint) throw conflictError()

    const promise = this.performSubmit(outgoing, { submissionId, profile, sessionId, fingerprint }, send)
      .then(value => {
        if (isOfficialSuccessReceipt(value, submissionId, sessionId)) {
          admitted.set(flightKey, fingerprint)
          if (admitted.size > 4096) admitted.delete(admitted.keys().next().value as string)
        }

        return value
      })
    const tracked = promise.then(
      value => {
        if (inFlight.get(flightKey)?.promise === tracked) inFlight.delete(flightKey)
        return value
      },
      error => {
        if (inFlight.get(flightKey)?.promise === tracked) inFlight.delete(flightKey)
        throw error
      },
    )

    inFlight.set(flightKey, { fingerprint, promise: tracked })
    return tracked
  }

  private entryKey(
    profile: string,
    sessionId: string,
    params: Fields,
    submissionId: string,
  ): string {
    const text = typeof params.text === 'string' ? params.text : ''
    const options = {
      submission_id: submissionId,
      ...(params.display_kind === 'hidden' ? { displayKind: 'hidden' as const } : {}),
      ...(params.queued === true ? { fromQueue: true } : {}),
    }

    return preparedSubmissionKey(
      sessionId,
      { scopeKey: JSON.stringify([this.backendDigest, profile]) } as never,
      text,
      keyAttachments(params) as never,
      options as never,
    )
  }

  private buildEntry(
    params: Fields,
    meta: { submissionId: string; profile: string; fingerprint: string },
  ): KeyedEntry {
    const sanitized = sanitizeParams(params)
    const attachments = sanitizeValue(normalizeAttachments(params)) as unknown[]
    const text = typeof sanitized.text === 'string' ? sanitized.text : ''

    return {
      id: meta.submissionId,
      owner: { connectionId: this.backendDigest, profile: meta.profile },
      attachments,
      text,
      ...(typeof sanitized.displayText === 'string' ? { displayText: sanitized.displayText } : {}),
      params: sanitized,
      fingerprint: meta.fingerprint,
    }
  }

  private async performSubmit(
    params: Fields,
    meta: { submissionId: string; profile: string; sessionId: string; fingerprint: string },
    send: (params: Record<string, unknown>) => Promise<unknown>,
  ): Promise<unknown> {
    const store = this.store()
    const key = this.entryKey(meta.profile, meta.sessionId, params, meta.submissionId)
    const journal = store.read()
    let storedKey = key
    let storedEntry: unknown = this.buildEntry(params, meta)
    let retained = false

    for (const [existingKey, existing] of Object.entries(journal)) {
      if (!isKeyedEntry(existing) || existing.id !== meta.submissionId) continue
      if (entryProfile(existing) !== meta.profile) continue
      if (entrySession(existing) !== meta.sessionId) continue

      if (existing.fingerprint !== meta.fingerprint) throw conflictError()

      storedKey = existingKey
      storedEntry = existing
      retained = true
      break
    }

    if (!retained) {
      if (Object.hasOwn(journal, storedKey)) throw conflictError()

      const entry = storedEntry
      const result = store.compareAndSet(storedKey, null, entry)

      if (!result.applied) {
        const current = store.read()[storedKey]

        if (isKeyedEntry(current) && current.id === meta.submissionId
          && entryProfile(current) === meta.profile && entrySession(current) === meta.sessionId
          && current.fingerprint === meta.fingerprint) {
          // 另一实例刚写入同一记录；本次仍视为待确认，不并发重发。
          throw Object.assign(
            new Error('Prepared submission is already in progress or pending'),
            { code: 'SUBMISSION_IN_PROGRESS' },
          )
        }

        throw conflictError()
      }
    }

    // send 只能在此处之后收到调用：任何 send 抛错/中断都已留下可恢复记录。
    const result = await send(params)

    if (isOfficialSuccessReceipt(result, meta.submissionId, meta.sessionId)) {
      try {
        store.compareAndSet(storedKey, storedEntry, null)
      } catch {
        // 已获官方成功回执的报告不被移除失败改写为发送失败；不记录参数或凭据。
        console.warn('[desktop-journal] failed to retire confirmed submission')
      }
    }

    return result
  }
}
