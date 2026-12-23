import { spawn } from 'node:child_process'

import type { GatewayConnection } from './official.ts'
import { BridgeError, isRecord } from './protocol.ts'
import { remoteWebSocketProtocols } from './websocket.ts'
import {
  gatewayTicketProtocols,
  RemoteAuthError,
  RemoteCookieSession,
} from './remote-auth.ts'

/** Context the official GatewayClient's `connect(start, recover)` callback gives us. */
export interface AttachContext {
  /** First attach: ask the owner to start if it is not running. */
  start: boolean
  /** Reconnect attempt: bounded re-ensure of an owner that is not ready. */
  recover: boolean
  /** Budget for this attach attempt (milliseconds). */
  timeoutMs: number
  profile?: string
}

export interface GatewayAttachProvider {
  attach(context: AttachContext): Promise<GatewayConnection>
}

export interface DirectAttachOptions {
  url: string
  protocols?: string[]
  profileId?: string
  instanceId?: string
  /** 远端 Webapp 登录后的 Cookie 请求头值；提供时每次 attach 换一次性 WS 票据。 */
  cookie?: string
  /** Bridge 内部共享的 Cookie 会话（与 DesktopHistory/Live REST 共用更新）。 */
  auth?: RemoteCookieSession
}

function bridgeErrorFromRemoteAuth(error: unknown): BridgeError {
  if (error instanceof BridgeError) return error
  if (error instanceof RemoteAuthError) {
    return new BridgeError(
      error.code === 'INVALID_PARAMS'
        ? 'INVALID_PARAMS'
        : error.code === 'TICKET_TIMEOUT'
          ? 'ATTACH_TIMEOUT'
          : 'ATTACH_FAILED',
      error.message,
    )
  }
  return new BridgeError('ATTACH_FAILED', 'Could not obtain gateway WebSocket ticket')
}

function directAttachTimeoutMs(context: AttachContext | undefined): number {
  const value = context?.timeoutMs
  return typeof value === 'number' && Number.isFinite(value) && value > 0
    ? Math.floor(value)
    : 30_000
}

/**
 * Direct grant provider: used for pre-authenticated URLs and by tests. The
 * official GatewayClient treats every grant from `connect` as canonical
 * (`hermes-gateway-v1`), so the endpoint must speak the canonical protocol.
 *
 * 带 cookie 时保留旧 direct 的完整兼容路径：每次 attach/重连都向同源
 * /api/auth/ws-ticket 换取新票据；不带 cookie 时行为与旧黑盒直连一致。
 */
export class DirectAttachProvider implements GatewayAttachProvider {
  private readonly auth?: RemoteCookieSession

  constructor(private readonly options: DirectAttachOptions) {
    try {
      if (options.auth !== undefined) {
        this.auth = options.auth
      } else if (options.cookie !== undefined) {
        this.auth = new RemoteCookieSession({ url: options.url, cookie: options.cookie })
      }
    } catch (error) {
      throw bridgeErrorFromRemoteAuth(error)
    }
  }

  /** 当前远端 Cookie 会话；旧 direct 无 cookie 模式为 undefined。 */
  get cookieSession(): RemoteCookieSession | undefined {
    return this.auth
  }

  updateCookie(cookie: string): void {
    if (!this.auth) throw new BridgeError('INVALID_PARAMS', 'Cookie mode is not enabled')
    try {
      this.auth.updateCookie(cookie)
    } catch (error) {
      throw bridgeErrorFromRemoteAuth(error)
    }
  }

  async attach(context?: AttachContext): Promise<GatewayConnection> {
    if (this.auth) {
      let protocols: string[]
      try {
        const ticket = await this.auth.mintWsTicket(directAttachTimeoutMs(context))
        protocols = remoteWebSocketProtocols(gatewayTicketProtocols(ticket), this.auth.origin)
      } catch (error) {
        throw bridgeErrorFromRemoteAuth(error)
      }
      return {
        url: this.auth.target.url,
        protocols,
        profile_id: this.options.profileId ?? 'default',
        instance_id: this.options.instanceId ?? 'hermes-go-bridge',
      }
    }

    // An explicit empty list means "dial without a WebSocket subprotocol".
    // Remote Webapp token gateways accept the socket without echoing
    // `hermes-gateway-v1`, and Node's `ws` fails the handshake with
    // "Server sent no subprotocol" whenever one was offered but not selected.
    // Omitting `protocols` keeps the canonical local-attach default.
    return {
      url: this.options.url,
      protocols:
        this.options.protocols === undefined
          ? ['hermes-gateway-v1']
          : [...this.options.protocols],
      profile_id: this.options.profileId ?? 'default',
      instance_id: this.options.instanceId ?? 'hermes-go-bridge',
    }
  }
}

export interface LocalCliAttachOptions {
  hermesBin?: string
  profile?: string
  env?: NodeJS.ProcessEnv
  cwd?: string
}

const MAX_CAPTURED_OUTPUT = 2 * 1024 * 1024

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, Math.max(0, ms))
  })
}

export function buildAttachArgs(context: AttachContext): string[] {
  const args: string[] = []
  if (context.profile) args.push('--profile', context.profile)
  args.push('gateway', 'attach')
  if (context.start) args.push('--start')
  else if (context.recover) args.push('--recover')
  args.push('--json', '--timeout', String(Math.max(1, Math.ceil(context.timeoutMs / 1000))))
  return args
}

/** The CLI may print diagnostics before its final JSON line; pick the last JSON object. */
export function parseLastJsonLine(stdout: string): unknown | undefined {
  const lines = stdout.split(/\r?\n/)
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i].trim()
    if (!line.startsWith('{')) continue
    try {
      return JSON.parse(line)
    } catch {
      // keep looking upwards for a complete JSON line
    }
  }
  return undefined
}

function isAttachable(payload: Record<string, unknown>): boolean {
  return (
    payload.state === 'ready' ||
    (payload.state === 'draining' && payload.reason_code === 'restart_wait')
  )
}

/**
 * `hermes gateway attach [--start] --json` returns the attach grant:
 *   { state, url, protocols, endpoint: { profile_id, instance_id, ... } }
 */
export function connectionFromAttachPayload(payload: unknown): GatewayConnection {
  if (!isRecord(payload)) {
    throw new BridgeError('ATTACH_FAILED', 'hermes gateway attach did not return a JSON object')
  }

  if (!isAttachable(payload)) {
    const state = typeof payload.state === 'string' ? payload.state : 'unknown'
    const reasonCode = typeof payload.reason_code === 'string' ? payload.reason_code : undefined
    const message =
      typeof payload.message === 'string' && payload.message.trim()
        ? payload.message.trim()
        : `Gateway is not attachable (state=${state}${reasonCode ? `, reason=${reasonCode}` : ''})`
    throw new BridgeError('ATTACH_FAILED', message, { state, reasonCode })
  }

  const endpoint = isRecord(payload.endpoint) ? payload.endpoint : {}
  const url =
    typeof payload.url === 'string'
      ? payload.url
      : typeof payload.ws_url === 'string'
        ? payload.ws_url
        : ''
  const protocols = Array.isArray(payload.protocols)
    ? payload.protocols.filter((item): item is string => typeof item === 'string' && item.length > 0)
    : []
  const profileId =
    typeof endpoint.profile_id === 'string' && endpoint.profile_id
      ? endpoint.profile_id
      : typeof payload.profile_id === 'string' && payload.profile_id
        ? payload.profile_id
        : 'default'
  const instanceId =
    typeof endpoint.instance_id === 'string' && endpoint.instance_id
      ? endpoint.instance_id
      : typeof payload.instance_id === 'string' && payload.instance_id
        ? payload.instance_id
        : ''

  if (!url || protocols.length === 0) {
    throw new BridgeError(
      'ATTACH_FAILED',
      'hermes gateway attach output is missing url/protocols',
      { keys: Object.keys(payload) },
    )
  }

  return {
    url,
    protocols,
    profile_id: profileId,
    instance_id: instanceId || 'unknown',
  }
}

interface ProcessResult {
  code: number | null
  signal: NodeJS.Signals | null
  stdout: string
  stderr: string
}

function truncate(text: string, limit = 600): string {
  const trimmed = text.trim()
  return trimmed.length > limit ? `${trimmed.slice(0, limit)}…` : trimmed
}

function runProcess(
  bin: string,
  args: string[],
  options: { timeoutMs: number; env?: NodeJS.ProcessEnv; cwd?: string },
): Promise<ProcessResult> {
  return new Promise<ProcessResult>((resolve, reject) => {
    const startedAt = Date.now()
    const timeoutMs = Math.max(1, Math.floor(options.timeoutMs))
    let child: ReturnType<typeof spawn>
    try {
      child = spawn(bin, args, {
        stdio: ['ignore', 'pipe', 'pipe'],
        env: { ...process.env, ...options.env },
        cwd: options.cwd,
        windowsHide: true,
      })
    } catch (error) {
      reject(error)
      return
    }

    let stdout = ''
    let stderr = ''
    let timedOut = false
    let settled = false

    const finish = (fn: () => void) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      fn()
    }

    // `spawn` can block briefly on Windows; keep the timer anchored to the
    // caller's deadline instead of starting a fresh full budget after it.
    const timerDelayMs = Math.max(1, timeoutMs - (Date.now() - startedAt))
    const timer = setTimeout(() => {
      timedOut = true
      try {
        child.kill('SIGKILL')
      } catch {
        // ignore
      }
      // Do not wait for 'close': a wedged child (or a failed kill) must not
      // extend the caller's attach budget past this deadline.
      finish(() =>
        reject(
          new BridgeError('ATTACH_TIMEOUT', `hermes gateway attach timed out after ${timeoutMs}ms`, {
            stderr: truncate(stderr),
          }),
        ),
      )
    }, timerDelayMs)

    child.stdout?.setEncoding('utf8')
    child.stderr?.setEncoding('utf8')
    child.stdout?.on('data', (chunk: string) => {
      if (stdout.length < MAX_CAPTURED_OUTPUT) stdout += chunk.slice(0, MAX_CAPTURED_OUTPUT - stdout.length)
    })
    child.stderr?.on('data', (chunk: string) => {
      if (stderr.length < MAX_CAPTURED_OUTPUT) stderr += chunk.slice(0, MAX_CAPTURED_OUTPUT - stderr.length)
    })
    child.on('error', (error) => {
      finish(() => reject(error))
    })
    child.on('close', (code, signal) => {
      if (timedOut) return
      finish(() => resolve({ code, signal, stdout, stderr }))
    })
  })
}

/**
 * Local attach provider: runs the Hermes CLI inside the same PRoot namespace:
 *   hermes [--profile <name>] gateway attach [--start|--recover] --json --timeout <seconds>
 *
 * Hermes v1.0.4's `attach --start` can keep reporting `state:"starting"` until
 * its own timeout even after the gateway is already serving (observed on
 * Windows). So: discover first, start only if needed, then poll discovery
 * until the gateway reports ready or the caller's budget runs out.
 */
export class LocalCliAttachProvider implements GatewayAttachProvider {
  constructor(private readonly options: LocalCliAttachOptions = {}) {}

  async attach(context: AttachContext): Promise<GatewayConnection> {
    const budgetMs = Math.max(1, Math.floor(context.timeoutMs))
    const deadline = Date.now() + budgetMs
    const remaining = () => Math.max(0, deadline - Date.now())
    let lastError: unknown

    const tryAttach = async (
      attempt: Pick<AttachContext, 'start' | 'recover'>,
      maxTimeoutMs: number,
    ): Promise<GatewayConnection | null> => {
      const timeoutMs = Math.floor(Math.min(maxTimeoutMs, remaining()))
      if (timeoutMs <= 0) return null
      try {
        return await this.runAttach({
          ...context,
          ...attempt,
          profile: context.profile,
          timeoutMs,
        })
      } catch (error) {
        lastError = error
        return null
      }
    }

    if (context.start || context.recover) {
      // 1. Already running? This is the common reconnect / warm-process path,
      // and avoids the slow `--start` wait entirely. Keep discovery to a
      // bounded slice of the caller's budget so a missing owner still leaves
      // time to start or recover it.
      const discoveryBudget = Math.min(
        5000,
        Math.max(250, Math.floor(budgetMs * 0.2)),
      )
      const discovered = await tryAttach({ start: false, recover: false }, discoveryBudget)
      if (discovered) return discovered

      // 2. Ask the CLI to start (or recover) an owner, with only part of the
      // caller's budget; leave a slice for readiness polling. Never let the
      // start budget exceed what remains of the overall deadline.
      const pollReserve = Math.min(5000, Math.max(0, Math.floor(budgetMs * 0.2)))
      const configuredStartBudget = Math.min(
        15000,
        Math.max(5000, Math.floor(budgetMs * 0.4)),
      )
      const startBudget = Math.min(configuredStartBudget, Math.max(0, remaining() - pollReserve))
      if (startBudget > 0) {
        const started = await tryAttach(
          { start: context.start, recover: context.recover },
          startBudget,
        )
        if (started) return started
      }

      // 3. The gateway may already be listening while `attach --start` still
      // reported `starting`; poll the cheap discovery path until the shared
      // deadline. Each poll is bounded by the time actually left.
      let pollDelay = 500
      while (remaining() > 0) {
        const wait = Math.min(pollDelay, remaining())
        if (wait > 0) await delay(wait)
        const left = remaining()
        if (left <= 0) break
        pollDelay = Math.min(2000, pollDelay + 500)
        const polled = await tryAttach(
          { start: false, recover: false },
          Math.min(5000, left),
        )
        if (polled) return polled
      }
    } else {
      const connection = await tryAttach({ start: false, recover: false }, budgetMs)
      if (connection) return connection
    }

    if (lastError instanceof BridgeError) throw lastError
    const message = lastError instanceof Error ? lastError.message : String(lastError ?? 'unknown attach failure')
    throw new BridgeError('ATTACH_FAILED', message)
  }

  private async runAttach(context: AttachContext): Promise<GatewayConnection> {
    const bin = this.options.hermesBin || process.env.HERMES_BIN || 'hermes'
    const attachContext: AttachContext = {
      ...context,
      profile: context.profile ?? this.options.profile,
    }
    const args = buildAttachArgs(attachContext)

    let result: ProcessResult
    try {
      result = await runProcess(bin, args, {
        timeoutMs: Math.max(1, context.timeoutMs),
        env: this.options.env,
        cwd: this.options.cwd,
      })
    } catch (error) {
      if (error instanceof BridgeError) throw error
      const message = error instanceof Error ? error.message : String(error)
      throw new BridgeError('ATTACH_FAILED', `Could not run ${bin} gateway attach: ${message}`)
    }

    const payload = parseLastJsonLine(result.stdout)
    if (payload === undefined) {
      throw new BridgeError(
        'ATTACH_FAILED',
        `hermes gateway attach gave no JSON answer (exit ${result.code ?? 'null'})`,
        { exitCode: result.code, stderr: truncate(result.stderr) },
      )
    }

    if (result.code !== 0) {
      const message =
        isRecord(payload) && typeof payload.message === 'string' && payload.message.trim()
          ? payload.message.trim()
          : `hermes gateway attach exited with code ${result.code ?? 'null'}`
      throw new BridgeError('ATTACH_FAILED', message, {
        exitCode: result.code,
        state: isRecord(payload) ? payload.state : undefined,
        reasonCode: isRecord(payload) ? payload.reason_code : undefined,
        stderr: truncate(result.stderr),
      })
    }

    return connectionFromAttachPayload(payload)
  }
}
