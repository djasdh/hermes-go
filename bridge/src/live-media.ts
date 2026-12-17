import { AsyncLocalStorage } from 'node:async_hooks'

/**
 * 一通 GPT-Live 通话的媒体与 HTTP 宿主。
 *
 * - `open` / `answer` 完成 WebRTC 协商（`open` 返回本地 offer SDP）。
 * - `listen` 回调事件：`open`、`message`（`text` 为远端 DataChannel 原文）、`closed`、
 *   `speaking`（`level` 0/1，远端语音是否在播放）、`level`（本地麦克风音量 0..1）。
 * - `http` 只承载会话创建与 release 等 REST 请求，由宿主补齐当前连接与 profile。
 * - `transcript` 可选，供界面字幕使用；官方 `VoiceLiveHandlers.onTranscript` 仍照常回调。
 */
export interface LiveMedia {
  open(): Promise<string>
  answer(sdp: string): Promise<void>
  send(text: string): void
  mute(muted: boolean): void
  close(): void
  silence(muted: boolean): void
  listen(callback: (event: { type: string; text?: string; level?: number }) => void): void
  http(path: string, body?: unknown): Promise<any>
  transcript?(speaker: string, text: string): void
}

// third_party 源码没有根 package.json，tsx 可能按 CJS 加载第三方便以其 import 的 ESM 模块实例不同；
// 用全局符号持有同一份 AsyncLocalStorage，确保执行器与 VoiceLiveSession 看到同一个注入上下文。
const LIVE_MEDIA_STORAGE = Symbol.for('hermes-go.live-media.storage')
const holder = globalThis as typeof globalThis & {
  [LIVE_MEDIA_STORAGE]?: AsyncLocalStorage<LiveMedia>
}
const liveMedia = (holder[LIVE_MEDIA_STORAGE] ??= new AsyncLocalStorage<LiveMedia>())

/** 在 `fn` 及其异步续体中注入这一通通话的媒体；VoiceLiveSession 构造时固定该对象。 */
export function withLiveMedia<T>(media: LiveMedia, fn: () => T): T {
  return liveMedia.run(media, fn)
}

/** 取出当前异步上下文里的媒体；仅用于构造 VoiceLiveSession。 */
export function currentLiveMedia(): LiveMedia {
  const media = liveMedia.getStore()

  if (!media) {
    throw new Error('尚未注入 LiveMedia：请在 withLiveMedia(media, ...) 中创建 VoiceLiveSession')
  }

  return media
}
