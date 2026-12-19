import { randomUUID } from 'node:crypto'
import { isRecord } from '../protocol.ts'
import { RemotePhone } from '../remote-phone.ts'
import type { LiveSettings } from '../live-settings.ts'
import { livePolicy, type LiveTool, type LivePolicy } from './policy.ts'

const actions = new Set(['phone_apps', 'phone_open', 'phone_tap', 'phone_type', 'phone_scroll', 'phone_key'])

export function phonePolicy(settings: LiveSettings, catalog: unknown): LivePolicy {
  if (settings.voiceOnly || settings.provider === 'gateway') {
    return livePolicy([], false, settings.voiceOnly)
  }
  const images = settings.provider === 'openai' && settings.screenImages === true
  const tools: LiveTool[] = []
  for (const tool of Array.isArray(catalog) ? catalog : []) {
    if (!isRecord(tool) || typeof tool.name !== 'string' || typeof tool.description !== 'string' || !isRecord(tool.parameters)) continue
    if (tool.name === 'phone_screen' && (settings.phoneControl || images)) {
      const modes = images ? (settings.phoneControl ? ['tree', 'image', 'both'] : ['image']) : ['tree']
      tools.push({ name: tool.name, description: '观察主屏，返回当前观测。tree 为文字控件，image 为截图，both 为两者。仅可选择已列出的模式。',
        parameters: { type: 'object', properties: { mode: { type: 'string', enum: modes } }, required: ['mode'], additionalProperties: false } })
    } else if (settings.phoneControl && actions.has(tool.name)) {
      const properties = isRecord(tool.parameters.properties) ? { ...tool.parameters.properties } : {}
      delete properties.display
      // 实时通话只允许按应用名启动，不接受任意链接。
      if (tool.name === 'phone_open') delete properties.url
      const required = tool.name === 'phone_open' ? ['app'] : tool.parameters.required ?? []
      tools.push({ name: tool.name, description: tool.name === 'phone_open' ? '按名称或包名打开应用' : tool.description,
        parameters: { type: 'object', properties, required, additionalProperties: false } })
    }
  }
  return livePolicy(tools, images && tools.some(t => t.name === 'phone_screen'), false,
    settings.provider === 'aliyun' && settings.screenVideo === true)
}

export interface PhoneOutput { output: string; image?: string }
const failure = (error: string): PhoneOutput => ({ output: JSON.stringify({ success: false, error }) })

export class LivePhone {
  private turn = randomUUID()
  private pending = false
  private idle?: NodeJS.Timeout
  private closed = false

  constructor(private readonly session: string, private readonly policy: LivePolicy,
    private readonly available: () => boolean, private readonly phone: Pick<RemotePhone, 'execute' | 'close'> = new RemotePhone()) {}

  release() {
    clearTimeout(this.idle)
    this.turn = randomUUID()
    this.phone.close()
  }

  close() { this.closed = true; this.release() }

  async invoke(name: string, args: unknown): Promise<PhoneOutput> {
    const tool = this.policy.tools.find(t => t.name === name && name.startsWith('phone_'))
    if (!tool || this.closed || !isRecord(args)) return failure('未开放此操作')
    if (this.pending || !this.available()) return failure('手机正忙，请等待任务结束或让用户接管')
    const props = tool.parameters.properties
    const required = tool.parameters.required
    if (!isRecord(props) || Object.keys(args).some(key => !Object.hasOwn(props, key)) ||
        (Array.isArray(required) && required.some(key => !Object.hasOwn(args, key))) ||
        (name === 'phone_screen' && (!isRecord(props.mode) || !Array.isArray(props.mode.enum) || !props.mode.enum.includes(args.mode))) ||
        ('observation' in args && !/^s[1-9]\d*$/.test(String(args.observation)))) return failure('无效的主屏操作参数')
    clearTimeout(this.idle)
    this.pending = true
    const turn = this.turn
    try {
      const result = await this.phone.execute(this.session, turn, name, args, randomUUID())
      if (turn !== this.turn || this.closed) return failure('操作已取消')
      if (!result.ok) return failure('手机执行器不可用')
      const value = result.value
      if (typeof value === 'string') return { output: value.slice(0, 24000) }
      if (this.policy.images && name === 'phone_screen' && isRecord(value) && value._multimodal && Array.isArray(value.content)) {
        const image = value.content.find(part => part?.type === 'image_url')?.image_url?.url
        if (typeof image === 'string' && image.length <= 240000 && /^data:image\/(png|jpeg);base64,[A-Za-z0-9+/]+=*$/.test(image)) {
          return { output: String(value.text_summary ?? '').slice(0, 24000), image }
        }
        return failure('截图过大或格式不支持，请改用界面文字')
      }
      return failure('手机返回无法解析')
    } catch { return failure('手机调用失败') }
    finally {
      this.pending = false
      if (!this.closed && turn === this.turn) this.idle = setTimeout(() => this.release(), 15000).unref()
    }
  }
}
