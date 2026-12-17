// 仅在锁定的上游 apps/desktop 测试目录运行。这里直接挂载官方 Hook，不加载移动端实现。
import { readFileSync, writeFileSync } from 'node:fs'
import { act, cleanup } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { renderMessageStream } from '@/app/session/hooks/use-message-stream/test-harness'

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

it('录制官方聊天会话的逐帧可见状态', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-01-01T00:00:00Z'))
  const output = []
  for (const hidden of [false, true]) {
    const session_id = hidden ? 'running-false-flush-session' : 'segment-identity-replay'
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue(hidden ? 'hidden' : 'visible')
    const stream = renderMessageStream(session_id)
    const frames = []
    const send = async (type: string, payload: Record<string, unknown>, wait = 0) => {
      const event = { session_id, type, payload }
      act(() => stream.handleEvent(structuredClone(event) as never))
      if (wait) await act(async () => { await vi.advanceTimersByTimeAsync(wait) })
      const { messages, busy, turnLive, awaitingResponse, needsInput } = stream.state()
      const rows = messages.filter(m => !m.hidden).map(m => ({
        role: m.role, pending: Boolean(m.pending), parts: m.parts.map(part => {
          const { type, text, toolName, toolCallId, result } = part as unknown as Record<string, unknown>
          return { type, text, toolName, toolCallId, result }
        }),
      }))
      frames.push({ event, wait, state: { busy, turnLive, awaitingResponse, needsInput, rows } })
    }
    if (hidden) {
      // running-false-flush.test.tsx：终态到达时合入仍在缓冲的尾部。
      await send('session.info', { running: true })
      await send('message.start', {})
      await send('message.delta', { text: 'partial ' }, 300)
      await send('message.delta', { text: 'tail' }, 40)
      await send('session.info', { running: false }, 400)
      expect(stream.text()).toBe('partial tail')
    } else {
      // segment-identity-replay.test.tsx：重试后重复的开场白只出现一次。
      const turn_id = 'turn-a'
      const text = 'Commentary before the tool, streamed once.'
      const final = 'A different final answer.'
      const tool = { name: 'terminal', tool_id: 'call-1' }
      for (const replay of [false, true]) {
        await send('message.start', { turn_id })
        await send('message.delta', { text: text.slice(0, 10), offset: 0, segment: 0, turn_id })
        await send('message.delta', { text: text.slice(10), offset: 10, segment: 0, turn_id }, 300)
        await send('message.interim', { text, already_streamed: true, segment: 0, turn_id })
        if (!replay) await send('tool.start', tool)
      }
      await send('tool.complete', { ...tool, result: 'ok' })
      await send('message.delta', { text: final, offset: 0, segment: 1, turn_id }, 300)
      await send('message.complete', { text: final })
      expect(stream.text()).toBe(final)
    }
    output.push({ hidden, frames })
    cleanup()
  }
  const json = JSON.stringify(output, null, 2) + '\n'
  const file = process.env.HERMES_RENDERER_GOLDEN!
  if (process.env.HERMES_RECORD === '1') writeFileSync(file, json)
  else expect(json).toBe(readFileSync(file, 'utf8'))
})
