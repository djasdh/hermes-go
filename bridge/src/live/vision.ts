import type { LivePhone } from './phone.ts'

// 连续观察只取最新一帧。停止、切换通话或者任务接管后，迟到的图片必须丢弃。
export class LiveFrames {
  private timer?: NodeJS.Timeout
  private generation = 0
  private last?: string

  constructor(private readonly phone: Pick<LivePhone, 'invoke'>, private readonly send: (image: string) => void,
    private readonly failed: () => void) {}

  start() {
    this.stop()
    const generation = this.generation
    const next = async () => {
      const { image } = await this.phone.invoke('phone_screen', { mode: 'image' })
      if (generation !== this.generation) return
      if (!image) {
        this.stop()
        this.failed()
        return
      }
      if (this.last !== image) this.send(image)
      this.last = image
      this.timer = setTimeout(next, 2000).unref()
    }
    void next()
  }

  stop() {
    this.generation++
    clearTimeout(this.timer)
    this.last = undefined
  }
}
