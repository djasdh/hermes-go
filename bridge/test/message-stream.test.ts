import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import { applyStream, createClientSessionState } from '../src/message-stream.ts'

interface GoldenFrame {
  event: Record<string, unknown> & { session_id: string; type: string; payload: Record<string, unknown> }
  wait: number
  state: Record<string, unknown>
}

interface GoldenScenario {
  hidden: boolean
  frames: GoldenFrame[]
}

const golden = JSON.parse(
  readFileSync(new URL('./renderer-golden.json', import.meta.url), 'utf8')
) as GoldenScenario[]

const SID = 'stream-test'
const send = (state: Record<string, any>, type: string, payload: Record<string, unknown> = {}) =>
  applyStream(state, { session_id: SID, type, payload })

function visibleState(state: Record<string, any>) {
  const rows = state.messages
    .filter((message: Record<string, any>) => !message.hidden)
    .map((message: Record<string, any>) => ({
      role: message.role,
      pending: Boolean(message.pending),
      parts: message.parts.map((part: Record<string, any>) => {
        const { type, text, toolName, toolCallId, result } = part
        return { type, text, toolName, toolCallId, result }
      })
    }))

  return {
    busy: state.busy,
    turnLive: state.turnLive,
    awaitingResponse: state.awaitingResponse,
    needsInput: state.needsInput,
    rows,
  }
}

const textOf = (message: Record<string, any>) =>
  message.parts
    .filter((part: Record<string, any>) => part.type === 'text')
    .map((part: Record<string, any>) => part.text)
    .join('')

test('官方 createClientSessionState 形状与 applyStream 导出可用', () => {
  const state = createClientSessionState('stored-1')
  assert.equal(state.storedSessionId, 'stored-1')
  assert.deepEqual(state.messages, [])
  assert.equal(state.busy, false)
  assert.equal(state.turnLive, false)
  assert.equal(typeof applyStream, 'function')
})

test('renderer-golden.json 在可见结算点和终态逐帧比对', () => {
  for (const scenario of golden) {
    let state: Record<string, any> = createClientSessionState(null)

    for (const [index, frame] of scenario.frames.entries()) {
      state = applyStream(state, structuredClone(frame.event))

      // 无界面 Node 宿主没有窗口刷新定时器（官方 scheduleDeltaFlush 同步冲刷），
      // 因此只跳过等待前的 message.delta 中间帧；所有可见结算点与终态逐帧一致。
      if (frame.event.type === 'message.delta' && frame.wait === 0) continue

      assert.deepEqual(
        JSON.parse(JSON.stringify(visibleState(state))),
        frame.state,
        `hidden=${scenario.hidden} frame=${index} ${frame.event.type}`
      )
    }

    const last = state.messages.filter((message: Record<string, any>) => message.role === 'assistant').at(-1)
    if (scenario.hidden) {
      assert.equal(textOf(last), 'partial tail')
      assert.equal(last.pending, false)
    } else {
      assert.equal(textOf(last), 'A different final answer.')
    }
  }
})

test('重发、工具与丢失 complete 的终态由官方回调处理', () => {
  let state = createClientSessionState(null)
  const commentary = 'Commentary before the tool, streamed once.'
  const final = 'A different final answer.'
  const turn_id = 'turn-a'
  const tool = { name: 'terminal', tool_id: 'call-1' }

  for (const replay of [false, true]) {
    state = send(state, 'message.start', { turn_id })
    state = send(state, 'message.delta', { text: commentary.slice(0, 10), offset: 0, segment: 0, turn_id })
    state = send(state, 'message.delta', { text: commentary.slice(10), offset: 10, segment: 0, turn_id })
    state = send(state, 'message.interim', { text: commentary, already_streamed: true, segment: 0, turn_id })
    if (!replay) state = send(state, 'tool.start', tool)
  }
  state = send(state, 'tool.complete', { ...tool, result: 'ok' })
  state = send(state, 'message.delta', { text: final, offset: 0, segment: 1, turn_id })
  state = send(state, 'message.complete', { text: final })

  assert.equal(state.messages.length, 2)
  assert.equal(textOf(state.messages[0]), commentary)
  assert.equal(state.messages[0].pending, false)
  const toolPart = state.messages[1].parts.find((part: Record<string, any>) => part.type === 'tool-call')
  assert.equal(toolPart.result, 'ok')
  assert.equal(textOf(state.messages[1]), final)
  assert.equal(state.busy, false)
  assert.equal(state.turnLive, false)

  // 丢失 message.complete：running=false 心跳收尾并把流文本留在同一气泡。
  let lost = createClientSessionState(null)
  lost = send(lost, 'session.info', { running: true })
  lost = send(lost, 'message.start', {})
  lost = send(lost, 'message.delta', { text: 'partial ' })
  lost = send(lost, 'message.delta', { text: 'tail' })
  lost = send(lost, 'session.info', { running: false })

  assert.equal(lost.messages.length, 1)
  assert.equal(textOf(lost.messages[0]), 'partial tail')
  assert.equal(lost.messages[0].pending, false)
  assert.equal(lost.busy, false)
  assert.equal(lost.turnLive, false)
})

test('迟到终态与迟到的 turn-end 报告不会覆盖新回合', () => {
  // 心跳先于 message.complete，迟到终态仍结算到同一个气泡。
  let state = createClientSessionState(null)
  state = send(state, 'message.start', {})
  state = send(state, 'message.delta', { text: 'Searching flights ' })
  state = send(state, 'tool.start', { name: 'search', tool_id: 't1' })
  state = send(state, 'tool.complete', { name: 'search', tool_id: 't1', result: 'ok' })
  state = send(state, 'message.delta', { text: 'Voos de Porto Alegre' })
  state = send(state, 'session.info', { running: false })
  state = send(state, 'message.complete', { text: 'Searching flights Voos de Porto Alegre' })

  const assistantRows = state.messages.filter((message: Record<string, any>) => message.role === 'assistant')
  assert.equal(assistantRows.length, 1)
  assert.equal(assistantRows[0].pending, false)
  assert.ok(textOf(assistantRows[0]).includes('Voos de Porto Alegre'))
  assert.equal(state.busy, false)

  // 上一轮完成后的迟到 running=false 只偿还欠账，不能把紧接着开始的新回合结算掉。
  let late = createClientSessionState(null)
  late = send(late, 'message.start', {})
  late = send(late, 'message.delta', { text: 'one' })
  late = send(late, 'message.complete', { status: 'complete', text: 'one' })
  late = send(late, 'message.start', {})
  late = send(late, 'message.delta', { text: 'two' })

  const pendingBeforeHeartbeat = late.messages.at(-1).pending
  late = send(late, 'session.info', { running: false, stored_session_id: 'stored' })
  assert.equal(late.busy, true)
  assert.equal(late.turnLive, true)
  assert.equal(late.messages.at(-1).pending, pendingBeforeHeartbeat)

  late = send(late, 'message.complete', { status: 'complete', text: 'two' })
  late = send(late, 'session.info', { running: false, stored_session_id: 'stored' })
  assert.equal(late.busy, false)
  assert.equal(late.turnLive, false)
  assert.deepEqual(
    late.messages.map((message: Record<string, any>) => textOf(message)),
    ['one', 'two']
  )
})

test('reasoning、session.info running 与 error 事件按官方分支更新状态', () => {
  let state = createClientSessionState(null)
  state = applyStream(state, { session_id: SID, type: 'session.info', payload: { running: true } })
  assert.equal(state.busy, true)
  assert.equal(state.turnLive, true)

  state = send(state, 'message.start', {})
  state = send(state, 'reasoning.delta', { text: 'first ' })
  state = send(state, 'reasoning.delta', { text: 'thought' })
  state = send(state, 'message.delta', { text: 'Answer.' })
  const reasoning = state.messages[0].parts.find((part: Record<string, any>) => part.type === 'reasoning')
  assert.equal(reasoning.text, 'first thought')
  assert.equal(textOf(state.messages[0]), 'Answer.')

  state = send(state, 'error', { message: 'boom' })
  const failed = state.messages.at(-1)
  assert.equal(failed.error, 'boom')
  assert.equal(failed.pending, false)
  assert.equal(state.busy, false)
  assert.equal(state.turnLive, false)
})
