import assert from 'node:assert/strict'
import { test } from 'node:test'

import { CanonicalDesktopProtocol } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import { DesktopInteractions, type DesktopInteractionsDeps } from '../src/desktop-interactions.ts'

type Fields = Record<string, unknown>

function harness() {
  const requests: Array<{ method: string; params: Fields }> = []
  const responses: Fields[] = []
  const published: Array<{ profile: string; id: string; prompts: Fields[] }> = []
  let requestImpl: (method: string, params: Fields) => Promise<unknown> = async (method, params) => {
    if (method === 'approval.respond' || method === 'clarify.respond') {
      return { prompt_id: params.prompt_id, status: 'resolved' }
    }
    return {}
  }
  let respondImpl: (params: Fields) => Promise<unknown> = async () => ({ delivered: true })
  const deps: DesktopInteractionsDeps = {
    request: (method, params) => {
      requests.push({ method, params })
      return requestImpl(method, params)
    },
    respond: params => {
      responses.push(params)
      return respondImpl(params)
    },
    publish: (profile, id, prompts) => {
      published.push({ profile, id, prompts: prompts.map(prompt => structuredClone(prompt)) })
    },
  }
  return {
    interactions: new DesktopInteractions(deps),
    requests,
    responses,
    published,
    setRequest(fn: (method: string, params: Fields) => Promise<unknown>) {
      requestImpl = fn
    },
    setRespond(fn: (params: Fields) => Promise<unknown>) {
      respondImpl = fn
    },
    lastPrompts() {
      return published.at(-1)?.prompts ?? []
    },
  }
}

function approvalEvent(promptId = 'p1', generation = 3, choices = ['once', 'deny'], seq = 1): Fields {
  return {
    type: 'approval.request',
    session_id: 's1',
    execution_generation: generation,
    replay_epoch: 'epoch-1',
    seq,
    payload: {
      kind: 'approval',
      prompt_id: promptId,
      execution_generation: generation,
      command: 'echo secret',
      description: '敏感描述',
      choices,
    },
  }
}

function clarifyEvent(promptId = 'c1', generation = 3, choices = ['A', 'B'], seq = 1): Fields {
  return {
    type: 'clarify.request',
    session_id: 's1',
    execution_generation: generation,
    replay_epoch: 'epoch-1',
    seq,
    payload: {
      kind: 'clarify',
      prompt_id: promptId,
      execution_generation: generation,
      question: 'Choose target?',
      choices,
      multi_select: false,
    },
  }
}

test('canonical 审批事件输出 Kotlin promptEvent 形状并从 request 回执，settled 后过期', async () => {
  const h = harness()
  h.interactions.event('default', approvalEvent())
  assert.equal(h.published.length, 1)
  const prompt = h.lastPrompts()[0]
  assert.deepEqual(prompt, {
    kind: 'approval',
    approvalKind: 'approval',
    prompt_id: 'p1',
    requestId: null,
    execution_generation: 3,
    choices: ['once', 'deny'],
    session_id: 's1',
    command: 'echo secret',
    description: '敏感描述',
  })
  assert.equal(h.requests.length, 0)

  assert.equal(await h.interactions.answer({
    profile: 'default',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'p1',
    requestId: null,
    kind: 'approval',
    answer: 'once',
  }), true)
  assert.deepEqual(h.requests, [{
    method: 'approval.respond',
    params: {
      session_id: 's1',
      execution_generation: 3,
      prompt_id: 'p1',
      choice: 'once',
      profile: 'default',
    },
  }])
  assert.deepEqual(h.lastPrompts(), [])

  h.interactions.event('default', {
    type: 'approval.settled',
    session_id: 's1',
    execution_generation: 3,
    replay_epoch: 'epoch-1',
    seq: 2,
    payload: { prompt_id: 'p1', execution_generation: 3 },
  })
  assert.equal(await h.interactions.answer({
    profile: 'default',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'p1',
    requestId: null,
    kind: 'approval',
    answer: 'once',
  }), false)
})

test('真实 server request 通过 respond 回复；synthetic open_requests 不登记为传输层请求', async () => {
  const h = harness()
  const raw = {
    session_id: 's1',
    revision: 1,
    execution_generation: 3,
    running: true,
    prompts: [{
      kind: 'approval',
      prompt_id: 'p1',
      execution_generation: 3,
      command: 'test',
      choices: ['once', 'deny'],
    }],
    open_requests: [{
      id: 'srv-1',
      method: 'approval',
      params: {
        session_id: 's1',
        request_id: 'queue-1',
        command: 'rm',
        description: '删除',
        choices: ['once', 'deny'],
      },
    }],
  }
  // 模拟投影后的快照：synthetic 条目与 canonical prompt 同 id，绝不能被当作真实请求。
  const protocol = new CanonicalDesktopProtocol()
  const projected = protocol.result('session.resume', { session_id: 's1' }, structuredClone(raw)) as Fields
  assert.ok(Array.isArray(projected.open_requests))
  assert.equal((projected.open_requests as unknown[]).length, 2)

  h.interactions.snapshot('work', projected)
  const prompts = h.lastPrompts()
  assert.equal(prompts.length, 2)
  const server = prompts.find(prompt => prompt.requestId === 'srv-1')!
  assert.equal(server.kind, 'approval')
  assert.equal(server.prompt_id, 'queue-1')
  assert.equal(server.approvalKind, null)
  const canonical = prompts.find(prompt => prompt.requestId === null)!
  assert.equal(canonical.prompt_id, 'p1')

  // 真实 server 请求回答走 respond，而不是 canonical approval.respond。
  assert.equal(await h.interactions.answer({
    profile: 'work',
    session_id: 's1',
    prompt_id: 'queue-1',
    requestId: 'srv-1',
    kind: 'approval',
    answer: 'deny',
    reason: ' 目录不匹配 ',
  }), true)
  assert.equal(h.requests.length, 0)
  assert.deepEqual(h.responses, [{
    requestId: 'srv-1',
    result: { choice: 'deny', reason: '目录不匹配' },
  }])

  // canonical prompt 仍通过注入 request 走官方协议。
  assert.equal(await h.interactions.answer({
    profile: 'work',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'p1',
    requestId: null,
    kind: 'approval',
    answer: 'once',
  }), true)
  assert.equal(h.requests.length, 1)
  assert.equal(h.requests[0].method, 'approval.respond')
  assert.equal(h.requests[0].params.profile, 'work')
})

test('批次澄清只接受完整 qid 集合与合法答案，多题 canonical 单字符串被拒绝', async () => {
  const h = harness()
  h.interactions.server('default', {
    requestId: 'srv-batch',
    method: 'clarify',
    params: {
      session_id: 's1',
      questions: [
        { qid: 'q1', question: '选择数据库', choices: ['SQLite', 'PostgreSQL'], multi_select: false },
        { qid: 'q2', question: '是否启用迁移？', choices: ['是', '否'], multi_select: false },
      ],
    },
  })
  const prompt = h.lastPrompts()[0]
  assert.equal(prompt.requestId, 'srv-batch')
  assert.equal(prompt.prompt_id, 'srv-batch')
  assert.equal(prompt.execution_generation, null)
  assert.equal((prompt.questions as unknown[]).length, 2)

  const base = {
    profile: 'default',
    session_id: 's1',
    requestId: 'srv-batch',
    prompt_id: 'srv-batch',
    kind: 'clarify',
    answer: 'SQLite',
  }
  assert.equal(await h.interactions.answer({ ...base, answers: { q1: 'SQLite' } }), false)
  assert.equal(await h.interactions.answer({ ...base, answers: { q1: 'SQLite', q2: '也许' } }), false)
  assert.equal(await h.interactions.answer({ ...base, answers: { q1: 'SQLite', q2: '是', q3: 'x' } }), false)
  assert.equal(h.responses.length, 0)

  assert.equal(await h.interactions.answer({ ...base, answers: { q1: 'SQLite', q2: '是' } }), true)
  assert.deepEqual(h.responses[0], {
    requestId: 'srv-batch',
    result: { answers: { q1: 'SQLite', q2: '是' } },
  })
  assert.deepEqual(h.lastPrompts(), [])

  const batchEvent: Fields = {
    type: 'clarify.request',
    session_id: 's1',
    execution_generation: 4,
    replay_epoch: 'epoch-1',
    seq: 2,
    payload: {
      kind: 'clarify',
      prompt_id: 'batch-canonical',
      execution_generation: 4,
      questions: [
        { qid: 'q0', question: '环境？', choices: ['staging', 'prod'], multi_select: false },
        { qid: 'q1', question: '备注？', choices: [] },
      ],
    },
  }
  h.interactions.event('default', batchEvent)
  assert.equal(h.lastPrompts().length, 1)
  assert.equal(h.lastPrompts()[0].prompt_id, 'batch-canonical')
  const eventBase = {
    profile: 'default',
    session_id: 's1',
    execution_generation: 4,
    prompt_id: 'batch-canonical',
    requestId: null,
    kind: 'clarify',
    answer: 'staging',
  }
  assert.equal(await h.interactions.answer(eventBase), false)
  assert.equal(await h.interactions.answer({
    ...eventBase,
    answers: { q0: 'staging' },
  }), false)
  assert.equal(h.requests.filter(call => call.method === 'clarify.respond').length, 0)
})

test('代次前进、settled 不匹配、request.cancel 与并发点击均按移动端契约处理', async () => {
  const h = harness()
  let resolveGate!: (value: unknown) => void
  const gate = new Promise<unknown>(resolve => {
    resolveGate = resolve
  })
  let calls = 0
  h.setRequest(async (method, params) => {
    calls += 1
    if (calls === 1) return await gate
    return method === 'approval.respond' ? { prompt_id: params.prompt_id, status: 'resolved' } : {}
  })

  h.interactions.event('default', approvalEvent('p-old', 3))
  const args = {
    profile: 'default',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'p-old',
    requestId: null,
    kind: 'approval',
    answer: 'once',
  }
  const first = h.interactions.answer(args)
  assert.equal(await h.interactions.answer(args), false, '并发点击必须被拒绝')
  assert.equal(calls, 1)
  resolveGate({ prompt_id: 'p-old', status: 'resolved' })
  assert.equal(await first, true)
  assert.equal(h.lastPrompts().length, 0)

  // 旧代次事件和错误 settled 不得清除当前代次的 prompt。
  h.interactions.event('default', approvalEvent('p-new', 5, ['once', 'deny'], 2))
  h.interactions.event('default', {
    type: 'approval.settled',
    session_id: 's1',
    execution_generation: 3,
    replay_epoch: 'epoch-1',
    seq: 9,
    payload: { prompt_id: 'p-new', execution_generation: 3 },
  })
  assert.equal(h.lastPrompts()[0]?.prompt_id, 'p-new')

  // 代次前进使旧 prompt 过期并被清除，随后新代次 prompt 可以回答。
  h.interactions.event('default', {
    type: 'message.start',
    session_id: 's1',
    execution_generation: 6,
    replay_epoch: 'epoch-1',
    seq: 10,
    payload: { turn_id: 't2' },
  })
  assert.deepEqual(h.lastPrompts(), [])

  // 过期快照不得回退代次或恢复旧 prompt。
  h.interactions.snapshot('default', {
    session_id: 's1',
    execution_generation: 4,
    authority_epoch: 1,
    running: true,
    prompts: [{ kind: 'approval', prompt_id: 'p-stale', execution_generation: 4, choices: ['once'] }],
    open_requests: [],
  })
  assert.deepEqual(h.lastPrompts(), [])

  h.interactions.event('default', clarifyEvent('c-cancel', 6, ['A', 'B'], 12))
  h.interactions.event('default', {
    type: 'request.cancel',
    session_id: 's1',
    execution_generation: 6,
    replay_epoch: 'epoch-1',
    seq: 13,
    payload: { id: 'c-cancel', method: 'clarify', reason: 'timeout' },
  })
  assert.deepEqual(h.lastPrompts(), [])
})

test('审批超时只重试一次并保持未送达请求，Profile 与实例相互隔离，close 清除', async () => {
  const h = harness()
  let attempts = 0
  h.setRequest(async (method, params) => {
    attempts += 1
    if (attempts === 1) throw new Error('request timed out after 330s: approval.respond')
    return { prompt_id: params.prompt_id, status: 'resolved' }
  })
  h.interactions.event('work', approvalEvent('p-timeout', 3, ['once', 'deny'], 1))
  assert.equal(await h.interactions.answer({
    profile: 'work',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'p-timeout',
    requestId: null,
    kind: 'approval',
    answer: 'once',
  }), true)
  assert.equal(attempts, 2)
  assert.equal(h.requests[1].params.profile, 'work')

  // 非超时失败不重试，且 prompt 保留可再次点击。
  let failures = 0
  h.setRequest(async () => {
    failures += 1
    throw new Error('session not found')
  })
  h.interactions.event('work', clarifyEvent('c-keep', 3, ['A', 'B'], 2))
  assert.equal(await h.interactions.answer({
    profile: 'work',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'c-keep',
    requestId: null,
    kind: 'clarify',
    answer: 'A',
  }), false)
  assert.equal(failures, 1)
  assert.equal(h.lastPrompts().some(prompt => prompt.prompt_id === 'c-keep'), true)

  // 同 session id 的另一个 Profile 看不到该 prompt。
  assert.equal(await h.interactions.answer({
    profile: 'personal',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'c-keep',
    requestId: null,
    kind: 'clarify',
    answer: 'A',
  }), false)

  // 另一个实例不共享状态。
  const other = harness()
  assert.equal(await other.interactions.answer({
    profile: 'work',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'c-keep',
    requestId: null,
    kind: 'clarify',
    answer: 'A',
  }), false)

  const beforeClose = h.published.length
  h.interactions.close()
  assert.ok(h.published.length > beforeClose)
  assert.deepEqual(h.published.at(-1), { profile: 'work', id: 's1', prompts: [] })
  assert.equal(await h.interactions.answer({
    profile: 'work',
    session_id: 's1',
    execution_generation: 3,
    prompt_id: 'c-keep',
    requestId: null,
    kind: 'clarify',
    answer: 'A',
  }), false)
})

test('server request 断线拒绝保持卡片，重连重试成功后结算', async () => {
  const h = harness()
  let online = false
  h.setRespond(async () => {
    if (!online) return false
    return { delivered: true }
  })
  h.interactions.server('default', {
    requestId: 'srv-retry',
    method: 'clarify',
    params: {
      session_id: 's1',
      questions: [{ qid: 'q1', question: '部署到哪个环境？', choices: ['staging', 'prod'] }],
    },
  })
  const args = {
    profile: 'default',
    session_id: 's1',
    requestId: 'srv-retry',
    prompt_id: 'srv-retry',
    kind: 'clarify',
    answer: 'staging',
  }
  assert.equal(await h.interactions.answer(args), false)
  assert.equal(h.lastPrompts().length, 1)
  online = true
  assert.equal(await h.interactions.answer(args), true)
  assert.equal(h.lastPrompts().length, 0)
})
