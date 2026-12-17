// 实时语音通话的无界面挂载点：以最小 Hook 宿主运行官方 use-voice-live-conversation，
// 业务判定、委派、进度播报、响应切分和停止词全部复用锁定的 Desktop 源码。
import type { LiveHistoryMessage } from '../../third_party/hermes-desktop/src/lib/voice-live.ts'
import type { PendingVoiceResponse } from '../../third_party/hermes-desktop/src/app/chat/composer/hooks/live-voice-corrections.ts'
import {
  mountHeadlessHook,
  runWithLiveHookSink,
  type HeadlessHookController,
  type LiveHookSink
} from '../../third_party/hermes-desktop/src/app/chat/composer/hooks/live-hook-host.ts'
import { useVoiceLiveConversation } from '../../third_party/hermes-desktop/src/app/chat/composer/hooks/use-voice-live-conversation.ts'

export interface LiveHookOptions {
  profile: string
  busy: boolean
  onSubmit: (text: string, voiceContext: string) => Promise<void>
  onInterrupt: () => Promise<void>
  onAside: (text: string) => Promise<boolean>
  onSteer: (text: string) => Promise<boolean>
  seedHistory: () => LiveHistoryMessage[]
  pendingResponse: () => PendingVoiceResponse | null
  consumePendingResponse: () => void
  onState: (state: { status: string; muted: boolean }) => void
  onError: (message: string) => void
  onEnded: () => void
  activeToolLabel: () => string | null
}

export interface LiveHook {
  start(): void
  end(): void
  update(busy: boolean): void
  toggleMute(): void
  stopTurn(): void
  dispose(): void
}

export function createLiveHook(options: LiveHookOptions): LiveHook {
  const props = { busy: Boolean(options.busy), enabled: false }
  let disposed = false
  let runtime: HeadlessHookController | null = null
  let api: ReturnType<typeof useVoiceLiveConversation> | null = null
  let lastState: { muted: boolean; status: string } | null = null

  const sink: LiveHookSink = {
    profile: options.profile,
    onError: message => {
      if (!disposed) {
        options.onError(message)
      }
    },
    // 官方 Hook 的 onStopWord、服务端关闭及启动失败都会触发 onEnded。
    onEnded: () => {
      if (!disposed) {
        options.onEnded()
      }
    }
  }

  const reportError = (error: unknown) => {
    const message =
      error instanceof Error ? error.message : typeof error === 'string' ? error : String(error ?? '')
    if (message && !disposed) {
      options.onError(message)
    }
  }

  const render = () =>
    useVoiceLiveConversation({
      busy: props.busy,
      enabled: props.enabled,
      mode: 'gpt-live',
      onFatalError: () => sink.onEnded(),
      onAside: options.onAside,
      onSteer: options.onSteer,
      onInterrupt: () =>
        options.onInterrupt().catch(error => {
          reportError(error)
        }),
      onStopWord: () => sink.onEnded(),
      onSubmit: (text, voiceContext) => options.onSubmit(text, voiceContext),
      pendingResponse: options.pendingResponse,
      consumePendingResponse: () => options.consumePendingResponse(),
      seedHistory: () => options.seedHistory(),
      turnProgress: () => {
        const name = options.activeToolLabel()
        return name ? { stepsDone: 0, tool: { name } } : null
      }
    })

  runWithLiveHookSink(sink, () => {
    runtime = mountHeadlessHook(render, result => {
      api = result
      const next = {
        muted: Boolean(result?.muted),
        status: String(result?.status ?? 'idle')
      }

      if (!lastState || lastState.status !== next.status || lastState.muted !== next.muted) {
        lastState = next
        if (!disposed) {
          options.onState(next)
        }
      }
    })
  })

  return {
    start() {
      if (disposed) return
      runWithLiveHookSink(sink, () => {
        props.enabled = true
        runtime?.invalidate()
      })
    },
    end() {
      if (disposed) return
      runWithLiveHookSink(sink, () => {
        props.enabled = false
        try {
          Promise.resolve(api?.end?.()).catch(reportError)
        } catch (error) {
          reportError(error)
        }
        runtime?.invalidate()
      })
    },
    update(busy) {
      if (disposed) return
      const next = Boolean(busy)
      if (props.busy === next) return
      runWithLiveHookSink(sink, () => {
        props.busy = next
        runtime?.invalidate()
      })
    },
    toggleMute() {
      if (disposed) return
      runWithLiveHookSink(sink, () => {
        api?.toggleMute?.()
      })
    },
    stopTurn() {
      if (disposed) return
      runWithLiveHookSink(sink, () => {
        api?.stopTurn?.()
      })
    },
    dispose() {
      if (disposed) return
      disposed = true
      props.enabled = false
      runWithLiveHookSink(sink, () => {
        runtime?.unmount()
      })
      runtime = null
      api = null
    }
  }
}
