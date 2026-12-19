import { spawn } from 'node:child_process'
import { createInterface } from 'node:readline'
import type { ServerRequest } from './official.ts'
import { isRecord } from './protocol.ts'

const DEFAULT_CATALOG_TIMEOUT_MS = 10_000
const DEFAULT_CATALOG_MAX_BYTES = 1024 * 1024

function workerLaunch(extraArgs: string[] = []) {
  const python = process.env.HERMES_PHONE_BRIDGE_CONFIG ? 'python3' : '/opt/hermes-go/python/bin/python3.14'
  return {
    command: python,
    args: ['-B', '-m', 'hermes_mcp.remote_worker', ...extraArgs],
    env: process.env,
  }
}

// 同一回合串行复用设备观察与调用身份。断线后销毁工作进程，旧回执不能跨连接发送。
function worker(session: string, turn: string, done: () => void) {
  const launch = workerLaunch()
  const child = spawn(launch.command, launch.args, {
    stdio: ['pipe', 'pipe', 'ignore'],
    env: launch.env,
  })
  let pending: Pick<ServerRequest, 'respond'> | undefined
  let closed = false
  const timer = setTimeout(() => close(true), 600_000)
  timer.unref()
  function close(failed = false) {
    if (closed) return
    closed = true
    clearTimeout(timer)
    done()
    child.stdin.end()
    if (pending) child.kill()
    pending?.respond({ ok: false, error: failed ? '手机执行器不可用' : '手机调用已取消' })
    pending = undefined
  }
  child.on('error', () => close(true))
  child.stdin.on('error', () => close(true))
  child.on('close', () => close(true))
  createInterface({ input: child.stdout }).on('line', line => {
    if (closed) return
    try {
      const reply = JSON.parse(line)
      if (!isRecord(reply) || typeof reply.ok !== 'boolean') return close(true)
      pending?.respond(reply)
      pending = undefined
    } catch { close(true) }
  })
  return { turn, close, send(request: Pick<ServerRequest, 'respond'>, payload: Record<string, unknown>) {
    if (pending) return request.respond({ ok: false, error: '当前手机调用尚未完成' })
    timer.refresh()
    pending = request
    child.stdin.write(JSON.stringify({ ...payload, session, turn }) + '\n')
  } }
}

export interface PhoneDispatcherContext {
  direct: boolean
  connected: boolean
  holdsSession: (params: Record<string, unknown>) => boolean
}

export interface RemotePhoneCatalogOptions {
  timeoutMs?: number
  maxBytes?: number
}

function positiveOption(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : fallback
}

const PHONE_TOOL_NAME = /^phone_[a-z][a-z0-9_]{0,57}$/
const SDK_NAMESPACE = /^[a-z][a-z0-9_]{0,63}$/

function validateCatalog(value: unknown): Record<string, unknown> {
  if (!isRecord(value) || !Array.isArray(value.tools)) {
    throw new Error('手机工具清单无效')
  }
  const platforms = value.platforms
  if (!Array.isArray(platforms) || platforms.length !== 1 || platforms[0] !== 'cli') {
    throw new Error('手机工具清单无效')
  }
  for (const tool of value.tools) {
    if (!isRecord(tool) || typeof tool.name !== 'string' || !tool.name.trim() ||
        typeof tool.description !== 'string' || !isRecord(tool.parameters)) {
      throw new Error('手机工具清单无效')
    }
  }
  if (value.sdk !== undefined) validateSdk(value.sdk)
  return value
}

function validateSdk(sdk: unknown): void {
  if (!isRecord(sdk) || Object.keys(sdk).some(key => key !== 'version' && key !== 'groups') ||
      sdk.version !== 1 || !isRecord(sdk.groups)) {
    throw new Error('手机工具 sdk 元数据无效')
  }
  const entries = Object.entries(sdk.groups)
  if (entries.length > 256) throw new Error('手机工具 sdk 分组无效')
  for (const [name, rawGroup] of entries) {
    if (!PHONE_TOOL_NAME.test(name) || name === 'phone_diagnostics' || !isRecord(rawGroup) ||
        Object.keys(rawGroup).some(key => key !== 'namespace' && key !== 'actions')) {
      throw new Error('手机工具 sdk 分组字段无效')
    }
    const { namespace, actions } = rawGroup
    if (typeof namespace !== 'string' || !SDK_NAMESPACE.test(namespace)) {
      throw new Error('手机工具 sdk 命名空间无效')
    }
    if (!isRecord(actions) && !Array.isArray(actions)) {
      throw new Error('手机工具 sdk 动作列表无效')
    }
    if (Array.isArray(actions) ? actions.length > 256 : Object.keys(actions).length > 256) {
      throw new Error('手机工具 sdk 动作列表无效')
    }
  }
}

export class RemotePhone {
  private readonly workers = new Map<string, ReturnType<typeof worker>>()

  handleRequest(request: ServerRequest, context: PhoneDispatcherContext): boolean {
    if (request.method !== 'plugin.request' || request.params.plugin !== 'hermes-phone') return false
    if (!context.direct || !context.connected ||
        request.replayed || !context.holdsSession(request.params)) {
      request.fail(-32600, '手机请求不属于当前活动会话')
      return true
    }
    this.call(request)
    return true
  }

  call(request: ServerRequest) {
    const { session_id: session, name, payload } = request.params
    if (!session || name !== 'phone.call' || !isRecord(payload) || !isRecord(payload.args) ||
        typeof payload.name !== 'string' || typeof payload.turn !== 'string' || typeof payload.call !== 'string') {
      request.fail(-32602, '手机调用参数无效')
      return
    }
    this.dispatch(session, payload.turn, payload, request)
  }

  // Live 使用独立的执行器实例，不能替换后台代理正在使用的工作进程。
  execute(session: string, turn: string, name: string, args: Record<string, unknown>, call: string) {
    return new Promise<Record<string, unknown>>(resolve => {
      this.dispatch(session, turn, { name, args, call }, { respond: resolve })
    })
  }

  private dispatch(session: string, turn: string, payload: Record<string, unknown>, request: Pick<ServerRequest, 'respond'>) {
    let active = this.workers.get(session)
    if (!active || active.turn !== turn) {
      active?.close(true)
      active = worker(session, turn, () => this.workers.delete(session))
      this.workers.set(session, active)
    }
    active.send(request, payload)
  }

  catalog(options: RemotePhoneCatalogOptions = {}): Promise<Record<string, unknown>> {
    const timeoutMs = positiveOption(options.timeoutMs, DEFAULT_CATALOG_TIMEOUT_MS)
    const maxBytes = positiveOption(options.maxBytes, DEFAULT_CATALOG_MAX_BYTES)
    return new Promise((resolve, reject) => {
      const launch = workerLaunch(['--catalog'])
      let child: ReturnType<typeof spawn>
      try {
        child = spawn(launch.command, launch.args, {
          stdio: ['ignore', 'pipe', 'ignore'],
          env: launch.env,
        })
      } catch {
        reject(new Error('手机工具清单启动失败'))
        return
      }

      let settled = false
      let timer: NodeJS.Timeout | undefined
      let total = 0
      const chunks: Buffer[] = []

      const fail = (error: Error) => {
        if (settled) return
        settled = true
        if (timer) clearTimeout(timer)
        try {
          if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL')
        } catch {
          // best effort
        }
        reject(error)
      }

      timer = setTimeout(() => {
        fail(new Error(`手机工具清单加载超时（${timeoutMs}ms）`))
      }, timeoutMs)
      timer.unref?.()

      child.on('error', () => fail(new Error('手机工具清单启动失败')))
      child.stdout?.on('data', (chunk: Buffer | string) => {
        if (settled) return
        const buffer = typeof chunk === 'string' ? Buffer.from(chunk) : chunk
        total += buffer.length
        if (total > maxBytes) {
          fail(new Error('手机工具清单超过长度上限'))
          return
        }
        chunks.push(buffer)
      })
      child.on('close', (code, signal) => {
        if (settled) return
        settled = true
        if (timer) clearTimeout(timer)
        if (code !== 0) {
          reject(new Error(`手机工具清单读取失败（退出码 ${code ?? signal ?? '未知'}）`))
          return
        }
        try {
          const parsed: unknown = JSON.parse(Buffer.concat(chunks).toString('utf8'))
          resolve(validateCatalog(parsed))
        } catch (error) {
          reject(error instanceof Error ? error : new Error('手机工具清单无效'))
        }
      })
    })
  }

  end(session: string) { this.workers.get(session)?.close() }
  close() { for (const active of this.workers.values()) active.close() }
}
