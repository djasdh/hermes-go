// @ts-nocheck
// MIT · apps/desktop/src/lib/voice-live-engines.ts · SHA-256 d982fc9f96daf0117590381d506f16312258a388e67f14183f5f4755daa9da1d
// 无界面宿主仅挂载 GPT-Live：LIVE_ENGINES 只指向官方 VoiceLiveSession（其余引擎不提取）。
import { VoiceLiveSession } from './voice-live.ts'
import { bindLiveHandlers } from '../app/chat/composer/hooks/live-hook-host.ts'

export const LIVE_ENGINES = {
  'gpt-live': {
    create: (handlers, owner) => new VoiceLiveSession(bindLiveHandlers(handlers), owner)
  }
}
