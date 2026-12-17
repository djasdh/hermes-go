import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import { applyStream, createClientSessionState, inheritStream } from '../src/message-stream.ts'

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

test('session.updated 调用官方提交处理器更新模型与修订水位', () => {
  let state = createClientSessionState(null)
  state = applyStream(state, {
    session_id: SID,
    type: 'session.updated',
    payload: { session_id: SID, revision: 7, operation: 'model', model: 'model-next', provider: 'provider-next' },
  })
  assert.equal(state.model, 'model-next')
  assert.equal(state.provider, 'provider-next')
  assert.equal(state.revision, 7)
  assert.equal(state.modelRevision, 7)

  // 旧 revision 的提交被官方 revision 栅栏忽略。
  state = applyStream(state, {
    session_id: SID,
    type: 'session.updated',
    payload: { session_id: SID, revision: 6, operation: 'model', model: 'stale', provider: 'stale' },
  })
  assert.equal(state.model, 'model-next')
  assert.equal(state.revision, 7)
})

test('tool.progress 按会话可见，tool_name/tool_call_id 别名生效并在终态清理', () => {
  let state = createClientSessionState(null)
  state = send(state, 'message.start', {})
  state = send(state, 'tool.start', { tool_name: 'terminal', tool_call_id: 'call-9' })
  state = send(state, 'tool.progress', {
    tool_name: 'terminal',
    tool_call_id: 'call-9',
    percent: 42,
    message: 'refining mesh',
  })
  assert.deepEqual(JSON.parse(JSON.stringify(state.toolProgress)), {
    'call-9': { message: 'refining mesh', percent: 42 },
  })
  const toolPart = state.messages.at(-1).parts.find((part: Record<string, any>) => part.type === 'tool-call')
  assert.equal(toolPart.toolName, 'terminal')
  assert.equal(toolPart.toolCallId, 'call-9')

  // tool.complete 清掉该调用进度，但消息与工具结果仍按别名正确落盘。
  state = send(state, 'tool.complete', { tool_name: 'terminal', tool_call_id: 'call-9', result: 'ok' })
  assert.deepEqual(JSON.parse(JSON.stringify(state.toolProgress)), {})
  assert.equal(toolPart.toolCallId, 'call-9')
  assert.equal(
    state.messages.at(-1).parts.find((part: Record<string, any>) => part.type === 'tool-call').result,
    'ok'
  )

  // 丢失 tool.complete 时，message.complete 终态扫尾也清空进度。
  state = send(state, 'tool.start', { tool_name: 'terminal', tool_call_id: 'call-10' })
  state = send(state, 'tool.progress', { tool_call_id: 'call-10', percent: 10, message: 'working' })
  assert.deepEqual(JSON.parse(JSON.stringify(state.toolProgress)), {
    'call-10': { message: 'working', percent: 10 },
  })
  state = send(state, 'message.complete', { text: 'done' })
  assert.deepEqual(JSON.parse(JSON.stringify(state.toolProgress)), {})
})

test('providerWait、draftingTool、compacting、subagents 副作用投影到 state', () => {
  let state = createClientSessionState(null)
  state = send(state, 'message.start', {})
  state = send(state, 'thinking.delta', { text: '⏳ waiting on provider' })
  assert.equal(state.providerWait, '⏳ waiting on provider')
  state = send(state, 'message.delta', { text: 'Answer.' })
  assert.equal(state.providerWait, '')

  state = send(state, 'tool.generating', { name: 'write_file' })
  assert.equal(state.draftingTool?.name, 'write_file')
  assert.equal(typeof state.draftingTool?.since, 'number')
  state = send(state, 'tool.start', { name: 'write_file', tool_id: 'w1' })
  assert.equal(state.draftingTool, null)

  state = send(state, 'status.update', { kind: 'compacting', text: 'Compacting 10 messages…' })
  assert.equal(state.compacting, true)
  state = send(state, 'status.update', { kind: 'ready', text: 'Compaction ready' })
  assert.equal(state.compacting, false)

  state = send(state, 'subagent.start', { subagent_id: 'sa-1', goal: 'audit files', status: 'running', task_index: 0 })
  assert.equal(state.subagents.length, 1)
  assert.equal(state.subagents[0].id, 'sa-1')
  assert.equal(state.subagents[0].status, 'running')
  state = send(state, 'subagent.complete', {
    subagent_id: 'sa-1',
    goal: 'audit files',
    status: 'completed',
    summary: 'all clear',
    task_index: 0,
  })
  assert.equal(state.subagents[0].status, 'completed')
  state = send(state, 'message.start', { turn_id: 'next-turn' })
  assert.deepEqual(JSON.parse(JSON.stringify(state.subagents)), [])
})

test('相同 session_id 的不同 state 拥有独立作用域，inheritStream 跨浅拷贝保留作用域', () => {
  let a = createClientSessionState(null)
  let b = createClientSessionState(null)

  a = applyStream(a, { session_id: SID, type: 'tool.start', payload: { tool_id: 'shared-call', name: 'search' } })
  b = applyStream(b, { session_id: SID, type: 'tool.start', payload: { tool_id: 'shared-call', name: 'search' } })
  a = applyStream(a, { session_id: SID, type: 'tool.progress', payload: { tool_id: 'shared-call', percent: 80, message: 'a' } })
  b = applyStream(b, { session_id: SID, type: 'tool.progress', payload: { tool_id: 'shared-call', percent: 15, message: 'b' } })

  assert.deepEqual(JSON.parse(JSON.stringify(a.toolProgress)), {
    'shared-call': { message: 'a', percent: 80 },
  })
  assert.deepEqual(JSON.parse(JSON.stringify(b.toolProgress)), {
    'shared-call': { message: 'b', percent: 15 },
  })

  // 外部 DesktopState 浅合并后通过 inheritStream 继续沿用同一 runtime 作用域。
  const merged = { ...a, localPatch: true }
  inheritStream(a, merged)
  let inherited = applyStream(merged, {
    session_id: SID,
    type: 'tool.progress',
    payload: { tool_id: 'second-call', percent: 5, message: 'second' },
  })
  assert.deepEqual(JSON.parse(JSON.stringify(inherited.toolProgress)), {
    'shared-call': { message: 'a', percent: 80 },
    'second-call': { message: 'second', percent: 5 },
  })

  // 清理 a 只影响自己的作用域；b 的同 id 进度保持独立。
  inherited = applyStream(inherited, { session_id: SID, type: 'tool.complete', payload: { tool_id: 'shared-call' } })
  assert.deepEqual(JSON.parse(JSON.stringify(inherited.toolProgress)), {
    'second-call': { message: 'second', percent: 5 },
  })
  assert.deepEqual(JSON.parse(JSON.stringify(b.toolProgress)), {
    'shared-call': { message: 'b', percent: 15 },
  })

  // 其他会话级状态同样按 state 隔离。
  inherited = applyStream(inherited, { session_id: SID, type: 'status.update', payload: { kind: 'compacting' } })
  assert.equal(inherited.compacting, true)
  assert.equal(b.compacting ?? false, false)
})
