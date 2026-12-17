#!/usr/bin/env node
// 从锁定的官方 Hermes Desktop 源码确定性提取历史分页所需的无界面子集。
// 用法：node bridge/scripts/extract-history.mjs /absolute/path/to/apps/desktop [--check]
// 只写入 third_party/hermes-desktop/src/api/sessions.ts 与
// third_party/hermes-desktop/src/store/transcript-tail.ts；不改动其他文件。
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const REV = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const SOURCES = {
  'api/sessions.ts': '54d0707b3cd176dc98772f70c7e18274ac5c1f91cb1ad200b1aa0a593ff1d653',
  'store/transcript-tail.ts': '48b5fe98039fb86c056094f12a5cd755fd7513237aff8345e56c28c92bcbc2bc',
}

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(scriptDir, '..', '..')
const targetRoot = path.join(repoRoot, 'third_party', 'hermes-desktop')
const desktopRoot = process.argv[2]
const checkOnly = process.argv.includes('--check')

if (!desktopRoot || !path.isAbsolute(desktopRoot)) {
  process.stderr.write('usage: node bridge/scripts/extract-history.mjs /absolute/path/to/apps/desktop [--check]\n')
  process.exit(2)
}

function sha256(text) {
  return createHash('sha256').update(text).digest('hex')
}

function readVerified(relative, digest) {
  const file = path.join(desktopRoot, 'src', relative)
  if (!existsSync(file)) throw new Error(`缺少上游文件: ${file}`)
  const raw = readFileSync(file)
  const actual = createHash('sha256').update(raw).digest('hex')
  if (actual !== digest) {
    throw new Error(`上游文件摘要不一致: src/${relative} (${actual} != ${digest})`)
  }
  return raw.toString('utf8')
}

function sliceBetween(source, startMarker, endMarker, label) {
  const start = source.indexOf(startMarker)
  if (start < 0) throw new Error(`找不到 ${label} 起始标记`)
  const end = source.indexOf(endMarker, start + startMarker.length)
  if (end < 0) throw new Error(`找不到 ${label} 结束标记`)
  return source.slice(start, end).trimEnd()
}

function unexport(block) {
  return block.replace(/^export (async function|function|class) /m, '$1 ')
}

const sessionsRaw = readVerified('api/sessions.ts', SOURCES['api/sessions.ts'])
const transcriptRaw = readVerified('store/transcript-tail.ts', SOURCES['store/transcript-tail.ts'])

// 仅保留官方函数体本身；宿主依赖由 createSessionsApi(host) 注入。
const getSessionMessages = unexport(
  sliceBetween(
    sessionsRaw,
    'export function getSessionMessages(',
    '\n/**\n * Fetch one display-visible message row',
    'getSessionMessages',
  ),
)
const completeTranscriptForOrderlessBackend = sliceBetween(
  sessionsRaw,
  'async function completeTranscriptForOrderlessBackend(',
  '\n/**\n * READ-ONLY stored-transcript lookup',
  'completeTranscriptForOrderlessBackend',
)
const getOlderSessionMessages = unexport(
  sliceBetween(
    sessionsRaw,
    'export function getOlderSessionMessages(',
    '\n/** getAllSessionMessages stopped',
    'getOlderSessionMessages',
  ),
)
const transcriptTooLargeError = unexport(
  sliceBetween(
    sessionsRaw,
    'export class TranscriptTooLargeError',
    '\nexport async function getAllSessionMessages',
    'TranscriptTooLargeError',
  ),
)
const getAllSessionMessages = unexport(
  sliceBetween(
    sessionsRaw,
    'export async function getAllSessionMessages',
    '\nexport function deleteSession',
    'getAllSessionMessages',
  ),
)

const constant = (source, name) => {
  const match = source.match(new RegExp(`export const ${name} = [^\\n]+`))
  if (!match) throw new Error(`找不到常量 ${name}`)
  return match[0]
}

const banner = (relative) =>
  `// @ts-nocheck\n` +
  `// Vendored from NousResearch/hermes-agent@${REV} apps/desktop/src/${relative} (MIT).\n` +
  `// Generated deterministically by bridge/scripts/extract-history.mjs. Do not edit by hand.\n\n`

const transcriptTailOut =
  banner('store/transcript-tail.ts') +
  transcriptRaw
    .replace(
      "import { atom } from 'nanostores'",
      "import { atom } from '../../../../bridge/node_modules/nanostores/index.js'",
    )
    .replace(
      "import type { SessionMessagesResponse } from '@/types/hermes'",
      `interface SessionMessage { id?: number | string; row_id?: number; [key: string]: unknown }\n` +
        `interface SessionMessagesResponse {\n` +
        `  messages: SessionMessage[]\n` +
        `  pagination?: {\n` +
        `    has_more?: boolean\n` +
        `    limit: number\n` +
        `    next_cursor?: null | string\n` +
        `    offset: number\n` +
        `    order?: 'latest' | 'oldest'\n` +
        `    returned: number\n` +
        `  }\n` +
        `  session_id: string\n` +
        `  profile?: string\n` +
        `}`,
    )

if (transcriptTailOut.includes("from 'nanostores'") || transcriptTailOut.includes("from '@/")) {
  throw new Error('transcript-tail.ts 仍含宿主路径导入')
}

const sessionsOut =
  banner('api/sessions.ts') +
  `import { pageHonorsLatestOrder, recordTranscriptTail, type TranscriptTailCaptureSink } from '../store/transcript-tail.ts'\n\n` +
  constant(sessionsRaw, 'TOOL_OUTPUT_PREVIEW_CHARS') +
  '\n' +
  constant(sessionsRaw, 'LATEST_SESSION_MESSAGES_LIMIT') +
  '\n\n' +
  `export type ProfileScope = string | { connectionId?: null | string; profile?: null | string } | null | undefined\n\n` +
  `export interface SessionMessage { id?: number | string; row_id?: number; role?: string; content?: unknown; [key: string]: unknown }\n` +
  `export interface SessionMessagesResponse {\n` +
  `  messages: SessionMessage[]\n` +
  `  pagination?: {\n` +
  `    has_more?: boolean\n` +
  `    limit: number\n` +
  `    next_cursor?: null | string\n` +
  `    offset: number\n` +
  `    order?: 'latest' | 'oldest'\n` +
  `    returned: number\n` +
  `  }\n` +
  `  session_id: string\n` +
  `  profile?: string\n` +
  `}\n\n` +
  `export interface SessionsHostRequest {\n` +
  `  path: string\n` +
  `  profile?: string\n` +
  `  passive?: boolean\n` +
  `  connectionId?: string\n` +
  `}\n\n` +
  `export interface SessionsHost {\n` +
  `  request<T>(request: SessionsHostRequest): Promise<T>\n` +
  `}\n\n` +
  `export function createSessionsApi(host: SessionsHost) {\n` +
  `  function sessionScoped(scope?: ProfileScope): { connectionId?: string; profile?: string } {\n` +
  `    if (scope === undefined || scope === null) return {}\n` +
  `    if (typeof scope === 'string') return scope ? { profile: scope } : {}\n` +
  `    const profile = (scope.profile ?? '').trim()\n` +
  `    const connectionId = (scope.connectionId ?? '').trim()\n` +
  `    return {\n` +
  `      ...(connectionId ? { connectionId } : {}),\n` +
  `      ...(profile ? { profile } : {}),\n` +
  `    }\n` +
  `  }\n\n` +
  `  function sessionReadOwnerPin(_id: string, _profile?: ProfileScope): Record<string, never> {\n` +
  `    return {}\n` +
  `  }\n\n` +
  `  function hermesApi<T>(request: SessionsHostRequest): Promise<T> {\n` +
  `    return host.request<T>(request)\n` +
  `  }\n\n` +
  getSessionMessages +
  '\n\n' +
  completeTranscriptForOrderlessBackend +
  '\n\n' +
  getOlderSessionMessages +
  '\n\n' +
  transcriptTooLargeError +
  '\n\n' +
  getAllSessionMessages +
  '\n\n' +
  `  return {\n` +
  `    getSessionMessages,\n` +
  `    completeTranscriptForOrderlessBackend,\n` +
  `    getOlderSessionMessages,\n` +
  `    getAllSessionMessages,\n` +
  `    TranscriptTooLargeError,\n` +
  `  }\n` +
  `}\n`

if (sessionsOut.includes("from '@/")) {
  throw new Error('sessions.ts 仍含宿主路径导入')
}

const outputs = [
  ['store/transcript-tail.ts', transcriptTailOut],
  ['api/sessions.ts', sessionsOut],
]

for (const [relative, content] of outputs) {
  const target = path.join(targetRoot, 'src', relative)
  if (checkOnly) {
    if (!existsSync(target) || readFileSync(target, 'utf8') !== content) {
      process.stderr.write(`与同步结果不一致: third_party/hermes-desktop/src/${relative}\n`)
      process.exit(1)
    }
  } else {
    mkdirSync(path.dirname(target), { recursive: true })
    writeFileSync(target, content, 'utf8')
  }
}

process.stderr.write(
  `${checkOnly ? 'checked' : 'synced'} third_party/hermes-desktop/src/{api/sessions.ts,store/transcript-tail.ts} @ ${REV}\n`,
)
