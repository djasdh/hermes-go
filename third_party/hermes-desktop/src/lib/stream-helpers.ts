// @ts-nocheck

import { jsonRpcErrorReason } from '../../../hermes-shared/src/json-rpc-channel.ts'

// MIT · apps/desktop/src/lib/markdown-preprocess.ts · SHA-256 24a7fb7668574453a79793a293ab6886565f578c95de6609e2c9314ceb93a0fd

const FENCE_OPEN_LINE_RE = /^([ \t]*(?:>[ \t]*)*(?:(?:[-+*]|\d+[.)])[ \t]+)?[ \t]*)(`{3,}|~{3,})([^\n]*)$/

const FENCE_CLOSE_LINE_RE = /^[ \t]*(?:>[ \t]*)*(`{3,}|~{3,})[ \t]*\r?$/

export interface MarkdownSegment {
  code: boolean
  // A closed fence whose closer is the very next line.
  empty: boolean
  text: string
}

export function splitFencedCode(text: string): MarkdownSegment[] {
  const segments: MarkdownSegment[] = []
  let cursor = 0
  let fence: null | { marker: string; openerEnd: number; start: number } = null

  for (let lineStart = 0; ;) {
    const newline = text.indexOf('\n', lineStart)
    const lineEnd = newline === -1 ? text.length : newline
    const line = text.slice(lineStart, lineEnd)

    if (!fence) {
      const open = line.match(FENCE_OPEN_LINE_RE)

      // A backtick run with a backtick in its info string is inline code.
      if (open && !(open[2][0] === '`' && open[3].includes('`'))) {
        fence = { marker: open[2], openerEnd: lineEnd, start: lineStart + open[1].length }
      }
    } else {
      const close = line.match(FENCE_CLOSE_LINE_RE)

      if (close && close[1][0] === fence.marker[0] && close[1].length >= fence.marker.length) {
        segments.push(
          { code: false, empty: false, text: text.slice(cursor, fence.start) },
          { code: true, empty: lineStart === fence.openerEnd + 1, text: text.slice(fence.start, lineEnd) }
        )
        cursor = lineEnd
        fence = null
      }
    }

    if (newline === -1) {
      break
    }

    lineStart = newline + 1
  }

  if (fence) {
    segments.push(
      { code: false, empty: false, text: text.slice(cursor, fence.start) },
      { code: true, empty: false, text: text.slice(fence.start) }
    )
  } else {
    segments.push({ code: false, empty: false, text: text.slice(cursor) })
  }

  return segments
}

// MIT · apps/desktop/src/components/assistant-ui/directive-text.tsx · SHA-256 153a3d8ea8f977ddf973a243a725554906b1753f73d5680e61b4dde9e7fdac84

function needsQuoting(value: string): boolean {
  return /[\s()[\]{}<>"'`]/.test(value)
}

export function formatRefValue(value: string): string {
  if (!needsQuoting(value)) {
    return value
  }

  if (!value.includes('`')) {
    return `\`${value}\``
  }

  if (!value.includes('"')) {
    return `"${value}"`
  }

  if (!value.includes("'")) {
    return `'${value}'`
  }

  return value
}

// MIT · apps/desktop/src/store/notifications.ts · SHA-256 74d7f4bd7f8bf47635b966484b15e17d44652225de666cb7760cb02d2e68e057

export function isDiskFullErrorMessage(message: string): boolean {
  return (
    /no space left on device/i.test(message) ||
    /not enough space/i.test(message) ||
    /database or disk is full/i.test(message) ||
    /\bENOSPC\b/i.test(message) ||
    /disk full/i.test(message) ||
    /full disk/i.test(message)
  )
}

// MIT · apps/desktop/src/lib/spoken-reply.ts · SHA-256 b460353aaf8289fe63a2decdc89b078d9e44ecf41575a6c173a61da03245ef30

export function isLiveTailReplyId(id: string): boolean {
  return id.startsWith('assistant-stream-') || id.startsWith('inflight-assistant-')
}

// MIT · apps/desktop/src/app/session/hooks/use-prompt-actions/utils.ts · SHA-256 fecf4ceae19b9c5a9754976415cbae18b89ad1f25494e89212ff6cb6f8ce3b00

export function isSessionNotOwnedError(error: unknown): boolean {
  const reason = jsonRpcErrorReason(error)

  return reason === 'SESSION_NOT_OWNED' || /already has a live owner/i.test(error instanceof Error ? error.message : '')
}
