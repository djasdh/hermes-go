import assert from 'node:assert/strict'
import { test } from 'node:test'

import { withLiveMedia, type LiveMedia } from '../src/live-media.ts'
import {
  VoiceLiveSession,
  type LiveTranscriptFragment,
  type VoiceLiveHandlers,
} from '../../third_party/hermes-desktop/src/lib/voice-live.ts'

type Signal = Parameters<Parameters<LiveMedia['listen']>[0]>[0]

function fakeMedia(response: Record<string, unknown> = {}) {
  const events: Signal[] = []
  const sent: Array<Record<string, unknown>> = []
  const calls: Array<{ args: unknown[]; method: string }> = []
  const transcripts: Array<{ speaker: string; text: string }> = []
  const httpRequests: Array<{ body?: unknown; path: string }> = []
  let listener: ((event: Signal) => void) | null = null
  let answer = ''

  const media: LiveMedia = {
    open: async () => {
      calls.push({ args: [], method: 'open' })
      return 'v=0\r\no=offer\r\n'
    },
    answer: async (sdp: string) => {
      calls.push({ args: [sdp], method: 'answer' })
      answer = sdp
    },
    send: (text: string) => {
      sent.push(JSON.parse(text) as Record<string, unknown>)
    },
    mute: (muted: boolean) => {
      calls.push({ args: [muted], method: 'mute' })
    },
    close: () => {
      calls.push({ args: [], method: 'close' })
    },
    silence: (muted: boolean) => {
      calls.push({ args: [muted], method: 'silence' })
    },
    listen: (callback: (event: Signal) => void) => {
      listener = callback
    },
    http: async (path: string, body?: unknown) => {
      httpRequests.push({ body, path })
      if (path.endsWith('/release')) {
        return { ok: true, released: true }
      }
      return {
        ok: true,
        session: { id: 'vendor-session' },
        transport: { sdp: 'v=0\r\na=answer\r\n', type: 'answer' },
        ...response,
      }
    },
    transcript: (speaker: string, text: string) => {
      transcripts.push({ speaker, text })
    },
  }

  return {
    calls,
    emit: (event: Signal) => listener?.(event),
    events,
    get answer() {
      return answer
    },
    httpRequests,
    media,
    sent,
    transcripts,
  }
}

function handlers(overrides: Partial<VoiceLiveHandlers> = {}) {
  const transcript: LiveTranscriptFragment[] = []
  const closed: Array<{ reason: string; usage: null | number }> = []
  const speaking: boolean[] = []
  const values: VoiceLiveHandlers = {
    onClosed: (reason, usageSeconds) => closed.push({ reason, usage: usageSeconds }),
    onDelegation: () => undefined,
    onError: () => undefined,
    onSpeakingChange: value => speaking.push(value),
    onTranscript: fragment => transcript.push(fragment),
    ...overrides,
  }
  return { closed, speaking, transcript, values }
}

test('withLiveMedia 按构造时的异步上下文固定媒体，离开上下文后仍可用', async () => {
  const rig = fakeMedia()
  const h = handlers()
  const session = withLiveMedia(rig.media, () => new VoiceLiveSession(h.values, null))

  assert.throws(() => new VoiceLiveSession(h.values), /withLiveMedia/)

  await session.start([])
  assert.equal(rig.httpRequests[0].path, '/api/audio/voice-live/session')
  assert.deepEqual(rig.httpRequests[0].body, {
    engine: 'gpt-live',
    history: [],
    sdp: 'v=0\r\no=offer\r\n',
  })
  assert.equal(rig.answer, 'v=0\r\na=answer\r\n')
})

test('官方事件、字幕、委托、静音与挂断都走注入的媒体和 HTTP', async () => {
  const rig = fakeMedia({ greeting: '你好', release_id: 'release-1' })
  const delegations: string[] = []
  const h = handlers({
    onDelegation: id => {
      delegations.push(id)
    },
  })
  const session = withLiveMedia(rig.media, () => new VoiceLiveSession(h.values))

  const started = session.start([
    { content: [{ text: '早', type: 'input_text' }], role: 'user', type: 'message' },
  ])
  await started

  // 官方 data channel 打开前不发送，打开后 greeting + 委托字幕都按官方线路输出。
  rig.emit({ type: 'open' })
  rig.emit({
    type: 'message',
    text: JSON.stringify({ session: { id: 'vendor-1' }, type: 'session.started' }),
  })
  assert.equal(session.sessionId, 'vendor-1')
  assert.equal(session.connected, true)
  assert.deepEqual(rig.sent, [
    { content: '你好', delegation_id: null, event_id: 'say_1', type: 'session.commentary.append' },
  ])

  rig.emit({
    type: 'message',
    text: JSON.stringify({
      delta: '查天气',
      end_ms: 900,
      start_ms: 100,
      type: 'session.input_transcript.delta',
    }),
  })
  assert.equal(h.transcript.length, 1)
  assert.equal(h.transcript[0].speaker, 'user')
  assert.equal(h.transcript[0].text, '查天气')
  assert.deepEqual(rig.transcripts, [{ speaker: 'user', text: '查天气' }])

  rig.emit({
    type: 'message',
    text: JSON.stringify({
      delegation: { id: 'd1', target: 'client', type: 'delegation' },
      type: 'session.delegation.created',
    }),
  })
  // 用户刚说完时，官方话语保持会把委托暂存到停顿确认（DELEGATION_SETTLE_MS）。
  await new Promise(resolve => setTimeout(resolve, 1_600))
  assert.deepEqual(delegations, ['d1'])

  session.speak('d1', '今天晴。')
  assert.equal(
    rig.sent.filter(frame => frame.type === 'session.commentary.append').at(-1)?.content,
    '今天晴。',
  )

  session.setMuted(true)
  assert.deepEqual(rig.calls.at(-1), { args: [true], method: 'mute' })
  assert.equal(rig.sent.at(-1)?.type, 'session.input_audio.mute')
  rig.emit({ type: 'message', text: JSON.stringify({ delta: '今天晴。', type: 'session.output_transcript.delta' }) })
  assert.deepEqual(rig.transcripts.at(-1), { speaker: 'assistant', text: '今天晴。' })

  // 远端说话时本地电平抬高 → 本地静音；远端停止后恢复。
  rig.emit({ type: 'speaking', level: 1 })
  assert.deepEqual(h.speaking, [true])
  rig.emit({ type: 'level', level: 0.6 })
  assert.equal(rig.calls.filter(call => call.method === 'silence').at(-1)?.args[0], true)
  rig.emit({ type: 'speaking', level: 0 })
  assert.deepEqual(h.speaking, [true, false])
  assert.equal(rig.calls.filter(call => call.method === 'silence').at(-1)?.args[0], false)

  session.close()
  assert.equal(rig.sent.at(-1)?.type, 'session.close')
  assert.deepEqual(rig.httpRequests.at(-1), {
    body: { engine: 'gpt-live', release_id: 'release-1' },
    path: '/api/audio/voice-live/release',
  })
  assert.equal(rig.calls.filter(call => call.method === 'mute').at(-1)?.args[0], true)
  assert.equal(rig.calls.filter(call => call.method === 'silence').at(-1)?.args[0], true)

  rig.emit({ type: 'closed' })
  assert.deepEqual(h.closed, [{ reason: 'connection_lost', usage: null }])
  assert.equal(rig.calls.at(-1)?.method, 'close')
})

test('挂断期间丢弃迟到的媒体事件与 answer，连接失败不重复关闭', async () => {
  const rig = fakeMedia()
  const h = handlers()
  const session = withLiveMedia(rig.media, () => new VoiceLiveSession(h.values))
  await session.start([])
  rig.emit({ type: 'open' })
  rig.emit({
    type: 'message',
    text: JSON.stringify({ reason: 'user_hangup', type: 'session.closed', usage: { seconds: 3 } }),
  })
  assert.deepEqual(h.closed, [{ reason: 'user_hangup', usage: 3 }])
  assert.equal(rig.calls.at(-1)?.method, 'close')

  // 关闭后迟到的 message/closed 不再产生第二个终止回调。
  rig.emit({ type: 'message', text: JSON.stringify({ delta: 'late', type: 'session.input_transcript.delta' }) })
  assert.equal(h.transcript.length, 0)
  rig.emit({ type: 'closed' })
  assert.equal(h.closed.length, 1)
})

test('官方 frameless_bidi 帧仍按线路协议编码和解码', async () => {
  const rig = fakeMedia({ protocol: 'frameless_bidi' })
  const h = handlers()
  const session = withLiveMedia(rig.media, () => new VoiceLiveSession(h.values))
  await session.start([])
  rig.emit({ type: 'open' })
  rig.emit({
    type: 'message',
    text: JSON.stringify({
      end_ms: 7400,
      item: { id: 'item_u', text: ' Hey', type: 'input_transcript' },
      start_ms: 7400,
      type: 'input_transcript.added',
    }),
  })
  rig.emit({
    type: 'message',
    text: JSON.stringify({
      item: { handoff_id: 'h1', id: 'delegation_1', target: 'client', type: 'delegation' },
      type: 'delegation.created',
    }),
  })
  session.speak('delegation_1', 'It is 11:42 PM.')
  assert.equal(h.transcript[0]?.text, ' Hey')
  assert.equal(rig.transcripts[0]?.text, ' Hey')
  assert.deepEqual(rig.sent, [
    {
      channel: 'speakable',
      content: [{ text: 'It is 11:42 PM.', type: 'input_text' }],
      delegation_item_id: 'delegation_1',
      event_id: 'say_1',
      type: 'delegation.context.append',
    },
  ])
})
