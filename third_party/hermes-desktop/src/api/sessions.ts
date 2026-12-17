// @ts-nocheck
// Vendored from NousResearch/hermes-agent@446e305fe5508432c6980f06e43d92dab74d0ba0 apps/desktop/src/api/sessions.ts (MIT).
// Generated deterministically by bridge/scripts/extract-history.mjs. Do not edit by hand.

import { pageHonorsLatestOrder, recordTranscriptTail, type TranscriptTailCaptureSink } from '../store/transcript-tail.ts'

export const TOOL_OUTPUT_PREVIEW_CHARS = 2048
export const LATEST_SESSION_MESSAGES_LIMIT = 120

export type ProfileScope = string | { connectionId?: null | string; profile?: null | string } | null | undefined

export interface SessionMessage { id?: number | string; row_id?: number; role?: string; content?: unknown; [key: string]: unknown }
export interface SessionMessagesResponse {
  messages: SessionMessage[]
  pagination?: {
    has_more?: boolean
    limit: number
    next_cursor?: null | string
    offset: number
    order?: 'latest' | 'oldest'
    returned: number
  }
  session_id: string
  profile?: string
}

export interface SessionsHostRequest {
  path: string
  profile?: string
  passive?: boolean
  connectionId?: string
}

export interface SessionsHost {
  request<T>(request: SessionsHostRequest): Promise<T>
}

export function createSessionsApi(host: SessionsHost) {
  function sessionScoped(scope?: ProfileScope): { connectionId?: string; profile?: string } {
    if (scope === undefined || scope === null) return {}
    if (typeof scope === 'string') return scope ? { profile: scope } : {}
    const profile = (scope.profile ?? '').trim()
    const connectionId = (scope.connectionId ?? '').trim()
    return {
      ...(connectionId ? { connectionId } : {}),
      ...(profile ? { profile } : {}),
    }
  }

  function sessionReadOwnerPin(_id: string, _profile?: ProfileScope): Record<string, never> {
    return {}
  }

  function hermesApi<T>(request: SessionsHostRequest): Promise<T> {
    return host.request<T>(request)
  }

function getSessionMessages(
  id: string,
  profile?: ProfileScope,
  page: {
    beforeCursor?: string
    limit?: number
    offset?: number
    order?: 'latest' | 'oldest'
    includeCompacted?: boolean
    toolPreviewChars?: number
  } = {},
  options: { passive?: boolean } = {}
): Promise<SessionMessagesResponse> {
  const query = new URLSearchParams()

  // Owner connection pin (#125372) — see getSession.
  const sessionScope = { ...sessionScoped(profile), ...sessionReadOwnerPin(id, profile) }

  if (sessionScope.profile) {
    query.set('profile', sessionScope.profile)
  }

  if (page.limit !== undefined) {
    query.set('limit', String(page.limit))
  }

  if (page.offset !== undefined && !page.beforeCursor) {
    query.set('offset', String(page.offset))
  }

  if (page.order) {
    query.set('order', page.order)
  }

  if (page.includeCompacted !== undefined) {
    query.set('include_compacted', String(page.includeCompacted))
  }

  if (page.toolPreviewChars !== undefined && page.toolPreviewChars > 0) {
    query.set('tool_preview_chars', String(page.toolPreviewChars))
  }

  if (page.beforeCursor) {
    query.set('before_cursor', page.beforeCursor)
  }

  const suffix = query.size ? `?${query.toString()}` : ''

  return hermesApi<SessionMessagesResponse>({
    ...sessionScope,
    path: `/api/sessions/${encodeURIComponent(id)}/messages${suffix}`,
    ...(options.passive ? { passive: true } : {})
  })
}

async function completeTranscriptForOrderlessBackend(
  id: string,
  profile: ProfileScope | undefined,
  page: SessionMessagesResponse,
  options: { passive?: boolean }
): Promise<SessionMessagesResponse> {
  const { pagination, ...complete } = page

  if (!pagination || page.messages.length < pagination.limit) {
    return complete
  }

  return { ...complete, messages: (await getAllSessionMessages(id, profile, options)).messages }
}

function getOlderSessionMessages(
  id: string,
  profile: ProfileScope,
  offset: number,
  limit: number = LATEST_SESSION_MESSAGES_LIMIT,
  beforeCursor?: string
): Promise<SessionMessagesResponse> {
  return getSessionMessages(id, profile, {
    includeCompacted: true,
    limit,
    ...(beforeCursor ? { beforeCursor } : { offset }),
    order: 'latest',
    toolPreviewChars: TOOL_OUTPUT_PREVIEW_CHARS
  })
}

class TranscriptTooLargeError extends Error {
  constructor() {
    super('Session transcript exceeds the Desktop safe-load limit; use the Web Dashboard export for this session.')
    this.name = 'TranscriptTooLargeError'
  }
}

async function getAllSessionMessages(
  id: string,
  profile?: ProfileScope,
  options: { maxJsonChars?: number; passive?: boolean } = {}
): Promise<SessionMessagesResponse> {
  const messages: SessionMessage[] = []
  const pageSize = 500
  const maxJsonChars = options.maxJsonChars ?? 32_000_000
  let jsonChars = 0
  let offset = 0
  let resolvedSessionId = id

  while (true) {
    const page = await getSessionMessages(
      id,
      profile,
      {
        limit: pageSize,
        offset,
        order: 'oldest',
        includeCompacted: true
      },
      { passive: options.passive }
    )

    resolvedSessionId = page.session_id
    jsonChars += (JSON.stringify(page.messages) ?? '').length

    if (jsonChars > maxJsonChars) {
      throw new TranscriptTooLargeError()
    }

    messages.push(...page.messages)

    // Legacy backends ignore pagination and return the full transcript.
    if (!page.pagination || page.messages.length === 0 || page.messages.length < page.pagination.limit) {
      break
    }

    offset += page.messages.length
  }

  return { session_id: resolvedSessionId, messages }
}

  return {
    getSessionMessages,
    completeTranscriptForOrderlessBackend,
    getOlderSessionMessages,
    getAllSessionMessages,
    TranscriptTooLargeError,
  }
}
