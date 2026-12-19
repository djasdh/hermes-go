import assert from 'node:assert/strict'
import { test } from 'node:test'

import { OpenAIRealtimeWire } from '../src/live-openai-wire.ts'
import { livePolicy } from '../src/live/policy.ts'

type Frame = Record<string, any>

function rig(options?: ConstructorParameters<typeof OpenAIRealtimeWire>[2]) {
  const sent: Frame[] = []
  const received: Frame[] = []
  const wire = new OpenAIRealtimeWire(
    frame => sent.push(JSON.parse(frame) as Frame),
    frame => received.push(JSON.parse(frame) as Frame),
    options
  )
  const inbound = (event: unknown) => wire.inbound(JSON.stringify(event))
  const outbound = (event: unknown) => wire.outbound(JSON.stringify(event))
  return { inbound, outbound, received, sent, wire }
}

test('纯语音会话不注册工具，迟到的函数调用也不能触发委派', () => {
  const { inbound, sent, received } = rig({ dialect: 'aliyun', policy: livePolicy([], false, true) })
  inbound({ type: 'session.created' })
  assert.equal(sent[0].session.tools, undefined)
  inbound({ type: 'response.function_call_arguments.done', call_id: 'c', name: 'hermes_delegate', arguments: '{"request":"测试"}' })
  assert.deepEqual(received, [])
})

function delegationCreated(id: string): Frame {
  return { delegation: { id, target: 'client', type: 'delegation' }, type: 'session.delegation.created' }
}

test('seed：session.created 时发送历史并只通知一次 session.started', () => {
  const { inbound, received, sent, wire } = rig()
  const history = [
    { content: [{ text: '早', type: 'input_text' }], role: 'user', type: 'message' },
    { content: [{ text: '早上好', type: 'output_text' }], role: 'assistant', type: 'message' }
  ]
  wire.seed(history)

  // seed 只记录，不提前发送。
  assert.deepEqual(sent, [])

  inbound({ session: { id: 'sess_1' }, type: 'session.created' })
  assert.deepEqual(sent, [
    { item: history[0], type: 'conversation.item.create' },
    { item: history[1], type: 'conversation.item.create' }
  ])
  assert.deepEqual(received, [{ session: { id: 'sess_1' }, type: 'session.started' }])

  inbound({ session: { id: 'sess_1' }, type: 'session.created' })
  assert.equal(sent.length, 2)
  assert.equal(received.length, 1)
})

test('百炼方言：session.created 先更新会话配置，session.updated 后才开始历史与朗读', () => {
  const { inbound, outbound, received, sent, wire } = rig({ dialect: 'aliyun', voice: 'Tina' })
  const history = [
    { content: [{ text: '早', type: 'input_text' }], role: 'user', type: 'message' },
    { content: [{ text: '早上好', type: 'output_text' }], role: 'assistant', type: 'message' }
  ]
  wire.seed(history)
  inbound({ type: 'session.created', session: { id: 'sess_qwen' } })
  assert.equal(received.length, 0)
  assert.equal(sent.length, 1)
  const update = sent[0] as Frame
  assert.equal(update.type, 'session.update')
  assert.equal(update.session.voice, 'Tina')
  assert.deepEqual(update.session.modalities, ['text', 'audio'])
  assert.equal(update.session.input_audio_transcription.model, 'qwen3-asr-flash-realtime')
  assert.equal(update.session.turn_detection.type, 'server_vad')
  assert.equal(update.session.tools[0].type, 'function')
  assert.equal(update.session.tools[0].function.name, 'hermes_delegate')
  assert.deepEqual(update.session.tools[0].function.parameters.required, ['request'])
  assert.match(update.session.instructions, /You are Hermes/)

  // 配置前不发送历史，避免使用默认会话参数开始朗读。
  inbound({ type: 'session.updated', session: { id: 'sess_qwen' } })
  assert.deepEqual(sent.slice(1), history.map(item => ({ item, type: 'conversation.item.create' })))
  assert.deepEqual(received, [{ session: { id: 'sess_qwen' }, type: 'session.started' }])
  inbound({ type: 'session.updated', session: { id: 'sess_qwen' } })
  assert.equal(sent.length, 3)
  assert.equal(received.length, 1)

  outbound({ content: 'Hey, what can I do?', delegation_id: null, type: 'session.commentary.append' })
  assert.equal(sent.at(-2)?.type, 'conversation.item.create')
  assert.equal(sent.at(-2)?.item.role, 'system')
  assert.match(sent.at(-2)?.item.content[0].text, /Hey, what can I do/)
  assert.deepEqual(sent.at(-1), { type: 'response.create' })
})

test('百炼方言：输入转录 delta 的 text 前缀与 stash 不重复', () => {
  const { inbound, received, wire } = rig({ dialect: 'aliyun', voice: 'Tina' })
  wire.seed([])
  inbound({ type: 'session.created', session: { id: 's' } })
  inbound({ type: 'session.updated', session: { id: 's' } })
  inbound({ item_id: 'u1', type: 'conversation.item.input_audio_transcription.delta', text: '', stash: '查' })
  inbound({ item_id: 'u1', type: 'conversation.item.input_audio_transcription.delta', text: '查询', stash: '天气' })
  inbound({ item_id: 'u1', type: 'conversation.item.input_audio_transcription.delta', text: '查询天气', stash: '' })
  inbound({ item_id: 'u1', type: 'conversation.item.input_audio_transcription.completed', transcript: '查询天气。' })
  assert.deepEqual(
    received.filter(frame => frame.type === 'session.input_transcript.delta').map(frame => frame.delta),
    ['查询', '天气', '。']
  )
})

test('输入转录：delta 与 completed 不重复，迟到的同项事件被忽略', () => {
  const { inbound, outbound, received, wire } = rig()
  wire.seed([])
  inbound({ session: { id: 's' }, type: 'session.created' })

  inbound({ item_id: 'u1', type: 'input_audio_buffer.speech_started' })
  inbound({ delta: '查', item_id: 'u1', type: 'conversation.item.input_audio_transcription.delta' })
  inbound({ delta: '天气', item_id: 'u1', type: 'conversation.item.input_audio_transcription.delta' })
  inbound({ item_id: 'u1', transcript: '查天气', type: 'conversation.item.input_audio_transcription.completed' })
  inbound({ item_id: 'u1', transcript: '查天气', type: 'conversation.item.input_audio_transcription.completed' })

  const inputs = received.filter(frame => frame.type === 'session.input_transcript.delta')
  assert.deepEqual(inputs.map(frame => frame.delta), ['查', '天气'])

  // 没有 delta 时用 completed 全文；有 delta 时只补尚未发送的尾段。
  inbound({ item_id: 'u2', transcript: '早上好', type: 'conversation.item.input_audio_transcription.completed' })
  inbound({ delta: '你', item_id: 'u3', type: 'conversation.item.input_audio_transcription.delta' })
  inbound({ item_id: 'u3', transcript: '你好', type: 'conversation.item.input_audio_transcription.completed' })
  assert.deepEqual(
    received.filter(frame => frame.type === 'session.input_transcript.delta').map(frame => frame.delta),
    ['查', '天气', '早上好', '你', '好']
  )

  // 委托使用已有转录时不再用 request 合成；同项的迟到转录被抑制。
  inbound({
    arguments: '{"request":"查天气"}',
    call_id: 'call_1',
    item_id: 'fc_1',
    name: 'hermes_delegate',
    type: 'response.function_call_arguments.done'
  })
  assert.equal(received.filter(frame => frame.type === 'session.delegation.created').length, 1)
  inbound({ delta: '查天气', item_id: 'u3', type: 'conversation.item.input_audio_transcription.delta' })
  assert.deepEqual(
    received.filter(frame => frame.type === 'session.input_transcript.delta').map(frame => frame.delta),
    ['查', '天气', '早上好', '你', '好']
  )

  // 下一轮新转录仍然正常。
  inbound({ item_id: 'u4', delta: '后来', type: 'conversation.item.input_audio_transcription.delta' })
  assert.equal(received.at(-1)?.delta, '后来')
  outbound({ type: 'session.commentary.append', content: '好的', delegation_id: 'call_1' })
})

test('函数调用委托：缺失/延迟转录时用 request，回调事件去重', () => {
  const { inbound, received, wire } = rig()
  wire.seed([])
  inbound({ session: { id: 's' }, type: 'session.created' })

  // 先有用户语音项，但转录还没到，函数调用已经完成。
  inbound({ item_id: 'u1', type: 'input_audio_buffer.speech_started' })
  inbound({ item_id: 'u1', type: 'input_audio_buffer.speech_stopped' })

  inbound({
    type: 'response.created',
    response: { id: 'resp_1', status: 'in_progress' }
  })
  inbound({
    item: {
      arguments: '',
      call_id: 'call_1',
      id: 'fc_1',
      name: 'hermes_delegate',
      type: 'function_call'
    },
    output_index: 0,
    response_id: 'resp_1',
    type: 'response.output_item.added'
  })
  inbound({ arguments: '{"req', call_id: 'call_1', delta: '{"req', item_id: 'fc_1', output_index: 0, response_id: 'resp_1', type: 'response.function_call_arguments.delta' })
  inbound({
    arguments: '{"request":"订明早八点闹钟"}',
    call_id: 'call_1',
    item_id: 'fc_1',
    name: 'hermes_delegate',
    output_index: 0,
    response_id: 'resp_1',
    type: 'response.function_call_arguments.done'
  })

  const firstInput = received.find(frame => frame.type === 'session.input_transcript.delta')
  assert.equal(firstInput?.delta, '订明早八点闹钟')
  assert.deepEqual(received.at(-1), delegationCreated('call_1'))

  // output_item.done 与 response.done 重复携带同一个调用，不得再次委托。
  inbound({
    item: {
      arguments: '{"request":"订明早八点闹钟"}',
      call_id: 'call_1',
      id: 'fc_1',
      name: 'hermes_delegate',
      type: 'function_call'
    },
    output_index: 0,
    response_id: 'resp_1',
    type: 'response.output_item.done'
  })
  inbound({
    response: {
      id: 'resp_1',
      output: [
        {
          arguments: '{"request":"订明早八点闹钟"}',
          call_id: 'call_1',
          id: 'fc_1',
          name: 'hermes_delegate',
          type: 'function_call'
        }
      ],
      status: 'completed'
    },
    type: 'response.done'
  })
  assert.equal(received.filter(frame => frame.type === 'session.delegation.created').length, 1)

  // 延迟到达的转录不重复送入官方会话。
  inbound({ item_id: 'u1', delta: '订明早八点闹钟', type: 'conversation.item.input_audio_transcription.delta' })
  inbound({ item_id: 'u1', transcript: '订明早八点闹钟', type: 'conversation.item.input_audio_transcription.completed' })
  assert.equal(received.filter(frame => frame.type === 'session.input_transcript.delta').length, 1)

  // 同一响应的另一个真实调用（不同 call_id）仍可委托，连续多轮。
  inbound({
    arguments: '{"request":"再查一下天气"}',
    call_id: 'call_2',
    item_id: 'fc_2',
    name: 'hermes_delegate',
    type: 'response.function_call_arguments.done'
  })
  assert.deepEqual(received.filter(frame => frame.type === 'session.delegation.created').at(-1), delegationCreated('call_2'))
  assert.equal(received.filter(frame => frame.type === 'session.input_transcript.delta').at(-1)?.delta, '再查一下天气')

  // 调用到来时连输入项 id 都还没有：之后迟到的同轮转录仍被抑制，下一段语音正常。
  const orphan = rig()
  orphan.wire.seed([])
  orphan.inbound({ session: { id: 's' }, type: 'session.created' })
  orphan.inbound({
    arguments: '{"request":"开灯"}',
    call_id: 'call_3',
    item_id: 'fc_3',
    name: 'hermes_delegate',
    type: 'response.function_call_arguments.done'
  })
  orphan.inbound({ item_id: 'late_u', type: 'conversation.item.created', item: { id: 'late_u', role: 'user', type: 'message' } })
  orphan.inbound({ item_id: 'late_u', delta: '开灯', type: 'conversation.item.input_audio_transcription.delta' })
  assert.equal(
    orphan.received.filter(frame => frame.type === 'session.input_transcript.delta').map(frame => frame.delta).join(''),
    '开灯'
  )
  orphan.inbound({ item_id: 'next_u', type: 'input_audio_buffer.speech_started' })
  orphan.inbound({ item_id: 'next_u', delta: '关灯', type: 'conversation.item.input_audio_transcription.delta' })
  assert.equal(orphan.received.filter(frame => frame.type === 'session.input_transcript.delta').at(-1)?.delta, '关灯')
})

test('输出转录：delta/done、output_item.done 和 response.done 不重复', () => {
  const { inbound, received, wire } = rig()
  wire.seed([])
  inbound({ session: { id: 's' }, type: 'session.created' })

  inbound({ response: { id: 'resp_1' }, type: 'response.created' })
  inbound({ delta: '今天', item_id: 'a1', response_id: 'resp_1', type: 'response.output_audio_transcript.delta' })
  inbound({ delta: '晴', item_id: 'a1', response_id: 'resp_1', type: 'response.output_audio_transcript.delta' })
  inbound({ item_id: 'a1', response_id: 'resp_1', transcript: '今天晴。', type: 'response.output_audio_transcript.done' })
  inbound({
    item: {
      content: [{ transcript: '今天晴。', type: 'audio' }],
      id: 'a1',
      role: 'assistant',
      type: 'message'
    },
    response_id: 'resp_1',
    type: 'response.output_item.done'
  })
  inbound({
    response: {
      id: 'resp_1',
      output: [
        {
          content: [{ transcript: '今天晴。', type: 'audio' }],
          id: 'a1',
          role: 'assistant',
          type: 'message'
        }
      ],
      status: 'completed'
    },
    type: 'response.done'
  })
  assert.deepEqual(
    received.filter(frame => frame.type === 'session.output_transcript.delta').map(frame => frame.delta),
    ['今天', '晴', '。']
  )

  // 没有任何 delta/done 时，从 output_item.done 取全文一次。
  inbound({ response: { id: 'resp_2' }, type: 'response.created' })
  inbound({
    item: {
      content: [{ text: '明天有雨', type: 'output_text' }],
      id: 'a2',
      role: 'assistant',
      type: 'message'
    },
    response_id: 'resp_2',
    type: 'response.output_item.done'
  })
  inbound({
    response: {
      id: 'resp_2',
      output: [
        {
          content: [{ text: '明天有雨', type: 'output_text' }],
          id: 'a2',
          role: 'assistant',
          type: 'message'
        }
      ],
      status: 'completed'
    },
    type: 'response.done'
  })
  assert.deepEqual(
    received.filter(frame => frame.type === 'session.output_transcript.delta').map(frame => frame.delta),
    ['今天', '晴', '。', '明天有雨']
  )
})

test('commentary 翻译为工具结果和 response.create，多轮与活动响应取消', () => {
  const { inbound, outbound, sent, wire } = rig()
  wire.seed([])
  inbound({ session: { id: 's' }, type: 'session.created' })

  // 第一轮。
  inbound({
    arguments: '{"request":"天气"}',
    call_id: 'call_1',
    item_id: 'fc_1',
    name: 'hermes_delegate',
    type: 'response.function_call_arguments.done'
  })
  outbound({ content: '今天晴。', delegation_id: 'call_1', event_id: 'say_1', type: 'session.commentary.append' })
  assert.deepEqual(sent.slice(-2), [
    {
      item: { call_id: 'call_1', output: '今天晴。', type: 'function_call_output' },
      type: 'conversation.item.create'
    },
    { type: 'response.create' }
  ])

  // 模拟标准响应开始；下一轮 commentary 到来前先取消活动响应。
  inbound({ response: { id: 'resp_active' }, type: 'response.created' })
  inbound({
    arguments: '{"request":"再订票"}',
    call_id: 'call_2',
    item_id: 'fc_2',
    name: 'hermes_delegate',
    type: 'response.function_call_arguments.done'
  })
  sent.length = 0
  outbound({ content: '已经订好。', delegation_id: 'call_2', event_id: 'say_2', type: 'session.commentary.append' })
  assert.deepEqual(sent, [{ response_id: 'resp_active', type: 'response.cancel' }])

  // 被取消的响应收尾后才发送工具结果和 response.create，避免活动响应冲突。
  sent.length = 0
  inbound({ response: { id: 'resp_active', status: 'cancelled' }, type: 'response.done' })
  assert.deepEqual(sent, [
    {
      item: { call_id: 'call_2', output: '已经订好。', type: 'function_call_output' },
      type: 'conversation.item.create'
    },
    { type: 'response.create' }
  ])

  // 同一工具调用只回填一次 function_call_output；后续朗读改用系统上下文追加。
  sent.length = 0
  outbound({ content: '还有别的吗？', delegation_id: 'call_2', type: 'session.commentary.append' })
  assert.equal(sent.length, 2)
  const continued = sent[0] as Frame
  assert.equal(continued.type, 'conversation.item.create')
  assert.equal(continued.item.type, 'message')
  assert.equal(continued.item.role, 'system')
  assert.match(continued.item.content[0].text, /还有别的吗？/)
  assert.deepEqual(sent[1], { type: 'response.create' })

  // 取消等待期间到来的新朗读排队，不丢失也不提前发送。
  inbound({ response: { id: 'resp_pending' }, type: 'response.created' })
  sent.length = 0
  outbound({ content: '第一部分。', delegation_id: 'call_1', event_id: 'say_4', type: 'session.commentary.append' })
  outbound({ content: '第二部分。', delegation_id: 'call_1', event_id: 'say_5', type: 'session.commentary.append' })
  assert.deepEqual(sent, [{ response_id: 'resp_pending', type: 'response.cancel' }])
  sent.length = 0
  inbound({ response: { id: 'resp_pending', status: 'cancelled' }, type: 'response.done' })
  assert.equal(sent.length, 4)
  assert.equal((sent[0] as Frame).item.type, 'message')
  assert.equal(sent[1].type, 'response.create')
  assert.equal((sent[2] as Frame).item.type, 'message')
  assert.equal(sent[3].type, 'response.create')

  // 没有工具调用时（例如开场问候）不发 function_call_output。
  const greeting = rig()
  greeting.wire.seed([])
  greeting.inbound({ session: { id: 's2' }, type: 'session.created' })
  greeting.outbound({ content: '你好', delegation_id: null, type: 'session.commentary.append' })
  assert.equal(
    greeting.sent.some(frame => frame.type === 'conversation.item.create' && frame.item?.type === 'function_call_output'),
    false
  )
  assert.equal(greeting.sent.at(-1)?.type, 'response.create')
})

test('静音与关闭不发送事件；thinking/instructions 只发送标准支持的事件', () => {
  const { outbound, sent, wire } = rig()
  wire.seed([])

  outbound({ type: 'session.input_audio.mute', event_id: 'mute_1' })
  outbound({ type: 'session.input_audio.unmute', event_id: 'unmute_1' })
  outbound({ type: 'session.close' })
  assert.equal(sent.length, 0)

  outbound({
    content: 'Status (do not read out): the task is still running, nothing is finished.',
    event_id: 'think_1',
    type: 'session.thinking.append'
  })
  assert.equal(sent.length, 1)
  assert.equal(sent[0].type, 'conversation.item.create')
  assert.equal(sent[0].item.role, 'system')

  outbound({
    content: "The user's task is still running; it is not finished. Tell the user in one short sentence what you are doing now.",
    event_id: 'think_2',
    type: 'session.thinking.append'
  })
  assert.equal(sent.at(-1)?.type, 'response.create')

  outbound({
    content: 'The user has finished speaking. Respond now to what they said.',
    event_id: 'instr_1',
    type: 'session.instructions.append'
  })
  assert.equal(sent.at(-1)?.type, 'response.create')

  // 任何发出的帧都必须是标准 Realtime 客户端事件，且没有 GPT-Live 的 session.* 事件。
  const allowed = new Set([
    'conversation.item.create',
    'response.cancel',
    'response.create',
    'session.update',
    'output_audio_buffer.clear'
  ])
  assert.ok(sent.every(frame => allowed.has(String(frame.type))))
  assert.equal(sent.some(frame => String(frame.type).startsWith('session.')), false)
})

test('错误与非法输入：标准错误转给官方会话，坏 JSON 与未知事件被忽略', () => {
  const { inbound, outbound, received, sent, wire } = rig()
  wire.seed([])
  inbound({ session: { id: 's' }, type: 'session.created' })

  inbound({ error: { code: 'invalid_request_error', message: 'bad args', type: 'invalid_request_error' }, type: 'error' })
  assert.deepEqual(received.at(-1), {
    error: { code: 'invalid_request_error', message: 'bad args' },
    type: 'error'
  })

  inbound({
    response: {
      id: 'resp_fail',
      status: 'failed',
      status_details: { error: { code: 'response_failed', message: 'upstream failed', type: 'server_error' } }
    },
    type: 'response.done'
  })
  assert.deepEqual(received.at(-1), {
    error: { code: 'response_failed', message: 'upstream failed' },
    type: 'error'
  })

  const before = { received: received.length, sent: sent.length }
  wire.inbound('not json')
  wire.outbound('not json')
  inbound({ type: 'rate_limits.updated', rate_limits: [] })
  outbound({ content: 'x', delegation_id: 'unknown', type: 'session.unknown.event' })
  assert.equal(received.length, before.received)
  assert.equal(sent.length, before.sent)
})
