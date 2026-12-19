// Desktop Live 的语音提供商设置。默认继续使用当前 Gateway 的 GPT-Live；
// OpenAI 兼容与阿里云百炼是独立的提供商，密钥只留在本机 Node 私有文件，绝不回传界面。
import { mkdirSync, readFileSync } from 'node:fs'
import path from 'node:path'

import { writeSecretFileAtomic } from '../../third_party/hermes-desktop/electron/hardening.ts'
import { BridgeError, isRecord } from './protocol.ts'

export type LiveProvider = 'gateway' | 'openai' | 'aliyun'

interface LiveOptions {
  voiceOnly?: boolean
  phoneControl?: boolean
  screenImages?: boolean
  screenVideo?: boolean
}

function options(provider: LiveProvider, input: Record<string, unknown>, previous: LiveOptions = {}): LiveOptions {
  if (provider === 'gateway') return {}
  if ((input.voiceOnly ?? previous.voiceOnly) === true) return { voiceOnly: true }
  return {
    ...((input.phoneControl ?? previous.phoneControl) === true && { phoneControl: true }),
    ...(provider === 'openai' && (input.screenImages ?? previous.screenImages) === true && { screenImages: true }),
    ...(provider === 'aliyun' && (input.screenVideo ?? previous.screenVideo) === true && { screenVideo: true }),
  }
}

export interface LiveSettings extends LiveOptions {
  provider: LiveProvider
  baseUrl: string
  model: string
  voice: string
  apiKey: string
}

export interface LiveSettingsView extends LiveOptions {
  provider: LiveProvider
  baseUrl: string
  model: string
  voice: string
  hasApiKey: boolean
}

export const DEFAULT_LIVE_SETTINGS: Readonly<LiveSettings> = {
  provider: 'gateway',
  baseUrl: 'https://api.openai.com/v1',
  model: 'gpt-realtime',
  voice: 'marin',
  apiKey: '',
}

const LOOPBACK_HOSTS = new Set(['localhost', '127.0.0.1', '[::1]', '::1'])
export const ALIYUN_DEFAULT_BASE_URL = 'https://dashscope.aliyuncs.com/compatible-mode/v1'
export const ALIYUN_DEFAULT_MODEL = 'qwen3.8-omni-flash-realtime'
export const ALIYUN_DEFAULT_VOICE = 'Tina'

export function isLiveProvider(value: unknown): value is LiveProvider {
  return value === 'gateway' || value === 'openai' || value === 'aliyun'
}

/** 页面切换提供商与 Bridge 新建/切换提供商时共用同一组默认值。 */
export function providerDefaults(provider: LiveProvider): Pick<LiveSettings, 'baseUrl' | 'model' | 'voice'> {
  if (provider === 'aliyun') {
    return {
      baseUrl: ALIYUN_DEFAULT_BASE_URL,
      model: ALIYUN_DEFAULT_MODEL,
      voice: ALIYUN_DEFAULT_VOICE,
    }
  }
  return {
    baseUrl: DEFAULT_LIVE_SETTINGS.baseUrl,
    model: DEFAULT_LIVE_SETTINGS.model,
    voice: DEFAULT_LIVE_SETTINGS.voice,
  }
}

/**
 * 旧版本把百炼地址保存为 provider=openai；读取时按主机迁移到独立提供商，
 * 保留用户填写的业务空间地址、密钥与自定义模型/音色。新写入不再猜主机。
 */
function isLegacyAliyunBaseUrl(baseUrl: string): boolean {
  try {
    const host = new URL(baseUrl).hostname.toLowerCase()
    return host.endsWith('.maas.aliyuncs.com') ||
      host === 'dashscope.aliyuncs.com' || host.endsWith('.dashscope.aliyuncs.com') ||
      host === 'dashscope-intl.aliyuncs.com' || host.endsWith('.dashscope-intl.aliyuncs.com')
  } catch {
    return false
  }
}

/** 只接受 API 前缀地址；HTTPS 外仅放行本机明文 HTTP，避免把密钥发送到非本机 HTTP 服务。 */
export function normalizeLiveBaseUrl(raw: unknown): string {
  if (typeof raw !== 'string') throw new BridgeError('INVALID_PARAMS', 'baseUrl 必须是字符串')
  const value = raw.trim()
  if (!value || value.length > 2048 || /[\u0000-\u001f\u007f]/.test(value)) {
    throw new BridgeError('INVALID_PARAMS', 'baseUrl 无效')
  }
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw new BridgeError('INVALID_PARAMS', 'baseUrl 不是有效地址')
  }
  if (url.username || url.password) throw new BridgeError('INVALID_PARAMS', 'baseUrl 不能包含用户名或密码')
  if (url.search || url.hash) throw new BridgeError('INVALID_PARAMS', 'baseUrl 不能包含查询参数或片段')
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && LOOPBACK_HOSTS.has(url.hostname))) {
    throw new BridgeError('INVALID_PARAMS', 'Live 服务地址必须使用 HTTPS，本机地址可使用 HTTP')
  }
  if (url.pathname === '/') return url.origin
  return `${url.origin}${url.pathname.replace(/\/+$/, '')}`
}

/** 模型名和音色直接写入 Realtime 会话，拒绝控制字符与空值。 */
export function normalizeLiveField(value: unknown, name: string, fallback: string): string {
  if (value === undefined) return fallback
  if (typeof value !== 'string') throw new BridgeError('INVALID_PARAMS', `${name} 必须是字符串`)
  const text = value.trim()
  if (!text || text.length > 200 || /[\u0000-\u001f\u007f]/.test(text)) {
    throw new BridgeError('INVALID_PARAMS', `${name} 无效`)
  }
  return text
}

function normalizeApiKey(value: unknown): string {
  if (typeof value !== 'string') throw new BridgeError('INVALID_PARAMS', 'apiKey 必须是字符串')
  const text = value.trim()
  if (text.length > 4096 || /[\u0000-\u001f\u007f]/.test(text)) {
    throw new BridgeError('INVALID_PARAMS', 'apiKey 无效')
  }
  return text
}

function validateStored(value: unknown): LiveSettings {
  if (!isRecord(value) || !isLiveProvider(value.provider)) {
    throw new Error('invalid live settings')
  }
  const baseUrl = normalizeLiveBaseUrl(value.baseUrl)
  let provider = value.provider
  const defaults = providerDefaults(provider)
  let model = normalizeLiveField(value.model, 'model', defaults.model)
  let voice = normalizeLiveField(value.voice, 'voice', defaults.voice)
  if (provider === 'openai' && isLegacyAliyunBaseUrl(baseUrl)) {
    provider = 'aliyun'
    const migrated = providerDefaults(provider)
    if (model === DEFAULT_LIVE_SETTINGS.model) model = migrated.model
    if (voice === DEFAULT_LIVE_SETTINGS.voice) voice = migrated.voice
  }
  return {
    provider,
    baseUrl,
    model,
    voice,
    apiKey: normalizeApiKey(value.apiKey ?? ''),
    ...options(provider, value),
  }
}

export class LiveSettingsStore {
  private readonly file: string

  constructor(directory: string) {
    this.file = path.join(directory, 'live-settings.json')
  }

  private read(): LiveSettings {
    let raw: string
    try {
      raw = readFileSync(this.file, 'utf8')
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === 'ENOENT') return { ...DEFAULT_LIVE_SETTINGS }
      throw new BridgeError('LIVE_SETTINGS_UNAVAILABLE', '无法读取 Live 设置')
    }
    try {
      return validateStored(JSON.parse(raw))
    } catch {
      // 损坏文件按默认 Gateway 处理且不保留任何密钥，避免误发到未知地址。
      return { ...DEFAULT_LIVE_SETTINGS }
    }
  }

  private write(settings: LiveSettings): void {
    const directory = path.dirname(this.file)
    mkdirSync(directory, { recursive: true, mode: 0o700 })
    writeSecretFileAtomic(this.file, JSON.stringify(settings), { encoding: 'utf8' })
  }

  /** 始终返回可编辑的完整设置，密钥值只以是否存在表示。 */
  get(): LiveSettingsView {
    const { apiKey, ...settings } = this.read()
    return { ...settings, hasApiKey: apiKey.length > 0 }
  }

  /**
   * 省略 apiKey 时保留旧值；空字符串显式清除。更改地址而不同时提供新密钥时
   * 清除旧密钥，防止旧端点凭据被发送到新地址。
   */
  set(input: unknown): LiveSettingsView {
    if (!isRecord(input)) throw new BridgeError('INVALID_PARAMS', 'params must be a JSON object')
    const previous = this.read()
    const provider = input.provider ?? previous.provider
    if (!isLiveProvider(provider)) {
      throw new BridgeError('INVALID_PARAMS', 'provider 必须是 gateway、openai 或 aliyun')
    }
    const providerChanged = provider !== previous.provider
    const defaults = providerDefaults(provider)
    const baseUrl = input.baseUrl === undefined
      ? (providerChanged ? defaults.baseUrl : previous.baseUrl)
      : normalizeLiveBaseUrl(input.baseUrl)
    const model = input.model === undefined
      ? (providerChanged ? defaults.model : previous.model)
      : normalizeLiveField(input.model, 'model', defaults.model)
    const voice = input.voice === undefined
      ? (providerChanged ? defaults.voice : previous.voice)
      : normalizeLiveField(input.voice, 'voice', defaults.voice)
    let apiKey = previous.apiKey
    if (input.apiKey !== undefined) apiKey = normalizeApiKey(input.apiKey)
    else if (provider !== 'gateway' && (providerChanged || baseUrl !== previous.baseUrl)) apiKey = ''
    const sameModel = !providerChanged && baseUrl === previous.baseUrl && model === previous.model
    const next: LiveSettings = { provider, baseUrl, model, voice, apiKey,
      ...options(provider, input, sameModel ? previous : {}) }
    this.write(next)
    const { apiKey: _secret, ...settings } = next
    return { ...settings, hasApiKey: next.apiKey.length > 0 }
  }

  /** 仅供通话启动使用，调用方不得把密钥写入事件、日志或错误。 */
  runtime(): LiveSettings {
    return this.read()
  }
}
