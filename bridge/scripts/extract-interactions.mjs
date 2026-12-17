#!/usr/bin/env node
// 从锁定提交 446e305fe5508432c6980f06e43d92dab74d0ba0 提取交互队列复用的官方
// Hermes Desktop store 模块（clarify、prompts、server-requests）。
// 用法：node bridge/scripts/extract-interactions.mjs /绝对路径/apps/desktop
// 原始字节先按 SHA-256 校验，然后只改写模块说明符并加 // @ts-nocheck；
// 未提取的界面/Store 依赖统一注入同目录的 interactions-host.ts。
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const targetRoot = path.join(repoRoot, 'third_party/hermes-desktop/src/store')

const FILES = [
  {
    source: 'src/store/clarify.ts',
    target: 'clarify.ts',
    sha256: '9e534188d08972a970bd3d74d2a1a44bd813065f0bd8a5eec9d511e3e71e38a9',
    imports: [
      ["from 'nanostores'", "from '../../../../bridge/node_modules/nanostores/index.js'"],
      ["from '@/i18n'", "from './interactions-host.ts'"],
      ["from './gateway'", "from './interactions-host.ts'"],
      ["from './notifications'", "from './interactions-host.ts'"],
      ["from './parked-card-answers'", "from './interactions-host.ts'"],
      ["from './server-requests'", "from './server-requests.ts'"],
      ["from './session'", "from './interactions-host.ts'"],
      ["from './session-states'", "from './interactions-host.ts'"],
    ],
  },
  {
    source: 'src/store/prompts.ts',
    target: 'prompts.ts',
    sha256: '9ce2b38eb0e913ced8723a2c7076bf1379da897451036530ceb8cd328e39b08d',
    imports: [
      ["from 'nanostores'", "from '../../../../bridge/node_modules/nanostores/index.js'"],
      ["from './clarify'", "from './clarify.ts'"],
      ["from './runtime-gone'", "from './interactions-host.ts'"],
      ["from './server-requests'", "from './server-requests.ts'"],
      ["from './session'", "from './interactions-host.ts'"],
      ["from './session-card-wait'", "from './interactions-host.ts'"],
      ["from './session-gone-latch'", "from './interactions-host.ts'"],
      ["from './session-states'", "from './interactions-host.ts'"],
    ],
  },
  {
    source: 'src/store/server-requests.ts',
    target: 'server-requests.ts',
    sha256: '3dead02c2148c0e4bbaaeb400c328fcafc824116f3b505ddd324a24f44894990',
    imports: [["from '@hermes/shared'", "from '../../../hermes-shared/src/index.ts'"]],
  },
]

const HOST_SHIM = `// @ts-nocheck
// 无界面宿主适配层：为自动提取的官方交互 store 模块提供最小原子与副作用占位。
// 不实现或替代任何交互业务；跨连接状态由 DesktopInteractions 实例自身持有。
import { atom } from '../../../../bridge/node_modules/nanostores/index.js'

export const $activeSessionId = atom(null)
export const $gateway = atom(null)

export function translateNow(key: string, ..._args: unknown[]): string {
  return String(key ?? '')
}

export function notifyError(..._args: unknown[]): void {}

export function registerParkedCardAnswer(..._args: unknown[]) {
  return () => {}
}

export function isSessionGone(_sessionId?: string | null): boolean {
  return false
}

export function isSessionGoneForBackgroundPolling(_error: unknown): boolean {
  return false
}

export function markSessionGone(_sessionId: string): void {}

export function setSessionsWaitingOnCard(_sessionIds: readonly string[]): void {}

export function ambientRequestFor(gateway: {
  request: (
    method: string,
    params?: Record<string, unknown>,
    timeoutMs?: number,
    signal?: AbortSignal,
  ) => Promise<unknown>
}) {
  return <R>(method: string, params?: Record<string, unknown>, timeoutMs?: number, signal?: AbortSignal) =>
    timeoutMs === undefined && signal === undefined
      ? gateway.request(method, params ?? {}) as Promise<R>
      : gateway.request(method, params ?? {}, timeoutMs, signal) as Promise<R>
}

export async function requestForOwnedSession<T>(
  _sessionId: null | string | undefined,
  ambientRequest: (
    method: string,
    params?: Record<string, unknown>,
    timeoutMs?: number,
    signal?: AbortSignal,
  ) => Promise<unknown>,
  method: string,
  params: Record<string, unknown> = {},
  timeoutMs?: number,
  signal?: AbortSignal,
): Promise<T> {
  return await ambientRequest(method, params, timeoutMs, signal) as T
}
`

const args = process.argv.slice(2)
if (args.length !== 1 || !path.isAbsolute(args[0])) {
  throw new Error('参数：上游 apps/desktop 的绝对路径（唯一参数）')
}
const desktopRoot = path.resolve(args[0])
if (!existsSync(desktopRoot) || !statSync(desktopRoot).isDirectory()) {
  throw new Error(`上游 apps/desktop 目录不存在：${desktopRoot}`)
}

function readLocked(file) {
  const sourcePath = path.join(desktopRoot, file.source)
  if (!existsSync(sourcePath)) throw new Error(`缺少上游文件：${sourcePath}`)
  const raw = readFileSync(sourcePath)
  const digest = createHash('sha256').update(raw).digest('hex')
  if (digest !== file.sha256) {
    throw new Error(
      `${file.source} 原始 SHA-256 不一致（期望 ${file.sha256}，实际 ${digest}；上游提交 ${UPSTREAM_COMMIT}）`,
    )
  }
  return raw
}

function transform(file, raw) {
  let text = raw.toString('utf8')
  for (const [from, to] of file.imports) {
    if (!text.includes(from)) throw new Error(`未找到预期导入：${file.source}: ${from}`)
    text = text.split(from).join(to)
  }
  return `// @ts-nocheck\n${text}`
}

const outputs = new Map()
for (const file of FILES) {
  outputs.set(file.target, transform(file, readLocked(file)))
}
outputs.set('interactions-host.ts', HOST_SHIM)

mkdirSync(targetRoot, { recursive: true })
for (const [target, contents] of outputs) {
  writeFileSync(path.join(targetRoot, target), contents)
}
process.stderr.write(
  `extracted ${FILES.length} Desktop interaction store files + host shim from ${UPSTREAM_COMMIT}\n`,
)
