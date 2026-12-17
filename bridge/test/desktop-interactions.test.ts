import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import { CanonicalDesktopProtocol } from '../../third_party/hermes-desktop/canonical-protocol.ts'
import {
  hasOpenServerRequest,
  rememberServerRequest,
  resetServerRequestsForTests,
  respondToServerRequest,
} from '../../third_party/hermes-desktop/src/store/server-requests.ts'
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

test('canonical 审批投影移动端展示字段并从 request 回执，settled 后过期', async () => {
  const h = harness()
  h.interactions.event('default', approvalEvent())
  assert.equal(h.published.length, 1)
  const prompt = h.lastPrompts()[0]
  assert.deepEqual(prompt, {
    kind: 'approval',
    approvalKind: 'approval',
    needsReview: false,
    freeForm: false,
    multiSelect: false,
    questions: [],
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

test('官方 store 归一化：无效问题项被过滤，空白选项退化为开放题，多选仅在有选项时生效', async () => {
  const h = harness()
  h.interactions.server('default', {
    requestId: 'srv-normalize',
    method: 'clarify',
    params: {
      session_id: 's1',
      questions: [
        { qid: ' q1 ', question: ' 选哪些？ ', choices: ['lint', '', 'tests'], multi_select: true },
        { qid: '', question: '缺 qid 的项被官方过滤' },
        { qid: 'q2', question: '补充说明？', choices: ['', '   '], multi_select: true },
      ],
    },
  })
  const prompt = h.lastPrompts()[0]
  assert.equal(prompt.requestId, 'srv-normalize')
  assert.deepEqual(prompt.choices, ['lint', 'tests'])
  assert.deepEqual((prompt.questions as Fields[]).map(question => question.qid), ['q1', 'q2'])
  assert.equal(await h.interactions.answer({
    profile: 'default',
    session_id: 's1',
    requestId: 'srv-normalize',
    prompt_id: 'srv-normalize',
    kind: 'clarify',
    answer: 'lint',
    answers: { q1: '["lint","tests"]', q2: '' },
  }), true)
  assert.deepEqual(h.responses[0], {
    requestId: 'srv-normalize',
    result: { answers: { q1: '["lint","tests"]', q2: '' } },
  })
  assert.deepEqual(h.lastPrompts(), [])
})

test('官方 approvalKindFields：缺少 path/host 的文件夹/站点请求被拒绝，合法目标保留 approvalKind', () => {
  const h = harness()
  h.interactions.server('default', {
    requestId: 'srv-access-missing',
    method: 'approval',
    params: {
      session_id: 's1',
      request_id: 'req-missing',
      kind: 'access',
      choices: ['once', 'deny'],
    },
  })
  h.interactions.server('default', {
    requestId: 'srv-network-missing',
    method: 'approval',
    params: {
      session_id: 's1',
      request_id: 'req-network-missing',
      kind: 'network',
      choices: ['once', 'deny'],
    },
  })
  assert.equal(h.published.length, 0)

  h.interactions.server('default', {
    requestId: 'srv-network',
    method: 'approval',
    params: {
      session_id: 's1',
      request_id: 'req-network',
      kind: 'network',
      host: 'api.example.test',
      label: 'Example API',
      risk: ' 只访问示例站点 ',
      choices: ['once', 'deny'],
    },
  })
  assert.equal(h.lastPrompts().length, 1)
  assert.equal(h.lastPrompts()[0].approvalKind, 'network')
  assert.equal(h.lastPrompts()[0].requestId, 'srv-network')
})

test('审批超时重试不会在关闭、切换后端或已结算后重发', async () => {
  // 1) 关闭实例（用户切后端/断开）后第一次超时：不得重试。
  {
    const h = harness()
    let attempts = 0
    let fail!: (error: Error) => void
    h.setRequest(async () => {
      attempts += 1
      return await new Promise<unknown>((_, reject) => {
        fail = reject
      })
    })
    h.interactions.event('default', approvalEvent('p-close', 3))
    const pendingAnswer = h.interactions.answer({
      profile: 'default',
      session_id: 's1',
      execution_generation: 3,
      prompt_id: 'p-close',
      requestId: null,
      kind: 'approval',
      answer: 'once',
    })
    // 等首轮请求已发出，再模拟切后端关闭旧连接。
    await Promise.resolve()
    assert.equal(attempts, 1)
    h.interactions.close()
    fail(new Error('request timed out after 330s: approval.respond'))
    assert.equal(await pendingAnswer, false)
    assert.equal(attempts, 1)
  }

  // 2) 第一次尝试超时前审批已被 settled 结算：不得重试，也不得复活/清除新状态。
  {
    const h = harness()
    let attempts = 0
    let fail!: (error: Error) => void
    h.setRequest(async () => {
      attempts += 1
      return await new Promise<unknown>((_, reject) => {
        fail = reject
      })
    })
    h.interactions.event('default', approvalEvent('p-settled', 3, ['once', 'deny'], 1))
    const pendingAnswer = h.interactions.answer({
      profile: 'default',
      session_id: 's1',
      execution_generation: 3,
      prompt_id: 'p-settled',
      requestId: null,
      kind: 'approval',
      answer: 'once',
    })
    await Promise.resolve()
    h.interactions.event('default', {
      type: 'approval.settled',
      session_id: 's1',
      execution_generation: 3,
      replay_epoch: 'epoch-1',
      seq: 2,
      payload: { prompt_id: 'p-settled', execution_generation: 3 },
    })
    assert.deepEqual(h.lastPrompts(), [])
    fail(new Error('request timed out after 330s: approval.respond'))
    assert.equal(await pendingAnswer, false)
    assert.equal(attempts, 1)
  }

  // 3) 第一次尝试超时前代次前进/新快照已替换旧审批：不得向旧审批重发。
  {
    const h = harness()
    let attempts = 0
    let fail!: (error: Error) => void
    h.setRequest(async () => {
      attempts += 1
      return await new Promise<unknown>((_, reject) => {
        fail = reject
      })
    })
    h.interactions.event('default', approvalEvent('p-old', 3))
    const pendingAnswer = h.interactions.answer({
      profile: 'default',
      session_id: 's1',
      execution_generation: 3,
      prompt_id: 'p-old',
      requestId: null,
      kind: 'approval',
      answer: 'once',
    })
    await Promise.resolve()
    h.interactions.event('default', {
      type: 'message.start',
      session_id: 's1',
      execution_generation: 4,
      replay_epoch: 'epoch-1',
      seq: 2,
      payload: { turn_id: 't-next' },
    })
    fail(new Error('request timed out after 330s: approval.respond'))
    assert.equal(await pendingAnswer, false)
    assert.equal(attempts, 1)
  }
})

test('跨连接同一 server request id 互不串号，取消/关闭旧连接不影响新连接', async () => {
  const oldBackend = harness()
  const newBackend = harness()
  const request = {
    requestId: 'srv-shared',
    method: 'clarify',
    params: {
      session_id: 's1',
      questions: [{ qid: 'q1', question: '部署到哪？', choices: ['staging', 'prod'] }],
    },
  }
  oldBackend.setRespond(async () => ({ delivered: true }))
  newBackend.setRespond(async () => ({ delivered: true }))
  oldBackend.interactions.server('default', request)
  newBackend.interactions.server('default', request)
  assert.equal(oldBackend.lastPrompts().length, 1)
  assert.equal(newBackend.lastPrompts().length, 1)

  const args = {
    profile: 'default',
    session_id: 's1',
    requestId: 'srv-shared',
    prompt_id: 'srv-shared',
    kind: 'clarify',
    answer: 'staging',
  }
  oldBackend.interactions.event('default', {
    type: 'request.cancel',
    session_id: 's1',
    replay_epoch: 'epoch-old',
    seq: 1,
    payload: { id: 'srv-shared', method: 'clarify', reason: 'disconnected' },
  })
  assert.deepEqual(oldBackend.lastPrompts(), [])
  assert.equal(newBackend.lastPrompts().length, 1)

  oldBackend.interactions.close()
  assert.equal(await newBackend.interactions.answer(args), true)
  assert.deepEqual(newBackend.responses, [{
    requestId: 'srv-shared',
    result: { answers: { q1: 'staging' } },
  }])
  assert.deepEqual(newBackend.lastPrompts(), [])

  // 旧连接已关闭，不能借用新连接的打开表提交答案。
  const third = harness()
  third.interactions.server('default', request)
  oldBackend.interactions.close()
  assert.equal(await oldBackend.interactions.answer(args), false)
  assert.equal(third.lastPrompts().length, 1)
})

test('server request 重复快照只保留一张卡片，断线失败后重连重试不会重复发送', async () => {
  const h = harness()
  let online = false
  let calls = 0
  h.setRespond(async () => {
    calls += 1
    return online ? { delivered: true } : false
  })
  const snapshot = () => ({
    session_id: 's1',
    execution_generation: 2,
    running: true,
    prompts: [],
    open_requests: [{
      id: 'srv-repeat',
      method: 'approval',
      params: {
        session_id: 's1',
        request_id: 'queue-repeat',
        command: 'rm',
        choices: ['once', 'deny'],
      },
    }],
  })
  h.interactions.snapshot('default', snapshot())
  h.interactions.snapshot('default', snapshot())
  assert.equal(h.lastPrompts().length, 1)
  const args = {
    profile: 'default',
    session_id: 's1',
    requestId: 'srv-repeat',
    prompt_id: 'queue-repeat',
    kind: 'approval',
    answer: 'deny',
  }
  const [first, second] = await Promise.all([
    h.interactions.answer(args),
    h.interactions.answer(args),
  ])
  assert.deepEqual([first, second], [false, false])
  assert.equal(calls, 1)
  assert.equal(h.lastPrompts().length, 1, '未送达时保持卡片')
  online = true
  assert.equal(await h.interactions.answer(args), true)
  assert.equal(calls, 2)
  assert.deepEqual(h.lastPrompts(), [])
  assert.equal(await h.interactions.answer(args), false, '已关闭的请求不得再次发送')
  assert.equal(calls, 2)
})

interface GoldenStep {
  op: string
  method?: string
  input?: Fields
  output?: Fields
  error?: string
}

interface GoldenScenario {
  name: string
  steps: GoldenStep[]
}

const actionsGolden = JSON.parse(
  readFileSync(new URL('./actions-golden.json', import.meta.url), 'utf8'),
) as { upstream_commit: string; scenarios: GoldenScenario[] }

function goldenScenario(name: string): GoldenScenario {
  const found = actionsGolden.scenarios.find(scenario => scenario.name === name)
  assert.ok(found, `缺少动作基线场景：${name}`)
  return found
}

test('对照 actions-golden.json：canonical 澄清/审批快照、settled、过期与 DesktopInteractions 一致', async () => {
  const canonicalScenarios = [
    'clarify_live_prompt_skip_and_settle',
    'clarify_batch_snapshot_and_respond',
    'approval_prompt_and_stale_generation',
    'approval_peer_settled_only_target',
  ]

  for (const scenarioName of canonicalScenarios) {
    const scenario = goldenScenario(scenarioName)
    const protocol = new CanonicalDesktopProtocol()
    const h = harness()
    const calls: Array<{ method: string; params: Fields }> = []
    h.setRequest(async (method, params) => {
      calls.push({ method, params })
      const prepared = protocol.prepare(method, params)
      return { prompt_id: prepared.prompt_id, status: 'resolved' }
    })

    for (const step of scenario.steps) {
      if (step.op === 'result') {
        const input = step.input as { method: string; params: Fields; value: unknown }
        const projected = protocol.result(input.method, input.params, structuredClone(input.value))
        assert.deepEqual(
          JSON.parse(JSON.stringify(projected)),
          step.output,
          `${scenarioName} result 投影`,
        )
        if (input.method === 'session.resume' || input.method === 'session.activate') {
          h.interactions.snapshot('default', projected as Fields)
        }
        continue
      }

      if (step.op === 'event') {
        const event = structuredClone(step.input as Fields)
        protocol.event(event as never)
        assert.deepEqual(
          JSON.parse(JSON.stringify(event)),
          step.output?.event,
          `${scenarioName} event 归一化`,
        )
        h.interactions.event('default', structuredClone(step.input as Fields))
        continue
      }

      if (step.op !== 'prepare') continue
      const prepareMethod = String(step.method)
      const params = step.input as Fields
      let directError: string | undefined
      let prepared: unknown
      try {
        prepared = protocol.prepare(prepareMethod, structuredClone(params))
      } catch (error) {
        directError = error instanceof Error ? error.message : String(error)
      }
      if (step.error) {
        assert.equal(directError, step.error, `${scenarioName} prepare 错误`)
      } else {
        assert.equal(directError, undefined, `${scenarioName} prepare 不应失败`)
        assert.deepEqual(
          JSON.parse(JSON.stringify(prepared)),
          step.output?.prepared,
          `${scenarioName} prepare 输出`,
        )
        assert.equal(
          protocol.wire(prepareMethod, prepared as Record<string, unknown>),
          step.output?.wire,
          `${scenarioName} wire`,
        )
      }

      // 仅对 DesktopInteractions 实际持有的 prompt 用同一协议核对回复帧。
      const sessionId = typeof params.session_id === 'string' ? params.session_id : ''
      const profile = typeof params.profile === 'string' ? params.profile : 'default'
      const promptId = typeof params.request_id === 'string' ? params.request_id : ''
      if (prepareMethod === 'approval.respond' && promptId) {
        const prompt = h.lastPrompts().find(entry => entry.requestId === null && entry.prompt_id === promptId)
        // canonical 协议夹具省略 choices 时桥接端保守拒绝（不凭空授予权限）；其余场景逐帧核对。
        if (!prompt && !step.error) continue
        const answered = await h.interactions.answer({
          profile,
          session_id: sessionId,
          execution_generation: prompt?.execution_generation ?? null,
          prompt_id: promptId,
          requestId: null,
          kind: 'approval',
          answer: params.choice,
        })
        assert.equal(answered, !step.error, `${scenarioName} approval ${promptId}`)
        if (!step.error) {
          const call = calls.at(-1)!
          const bridgePrepared = protocol.prepare(call.method, call.params)
          assert.deepEqual(
            JSON.parse(JSON.stringify(bridgePrepared)),
            { ...((step.output?.prepared ?? {}) as Fields), profile },
            `${scenarioName} bridge approval 回复帧`,
          )
          assert.equal(protocol.wire(call.method, bridgePrepared), step.output?.wire)
        }
      } else if (
        prepareMethod === 'clarify.respond' &&
        promptId &&
        !step.error &&
        params.answer === 'staging'
      ) {
        const prompt = h.lastPrompts().find(entry => entry.requestId === null && entry.prompt_id === promptId)
        const questionCount = prompt
          ? Array.isArray(prompt.questions) ? prompt.questions.length : 1
          : 0
        if (prompt && questionCount === 1) {
          const answered = await h.interactions.answer({
            profile,
            session_id: sessionId,
            execution_generation: prompt.execution_generation,
            prompt_id: promptId,
            requestId: null,
            kind: 'clarify',
            answer: params.answer,
          })
          assert.equal(answered, true, `${scenarioName} clarify ${promptId}`)
          const call = calls.at(-1)!
          const bridgePrepared = protocol.prepare(call.method, call.params)
          assert.deepEqual(
            JSON.parse(JSON.stringify(bridgePrepared)),
            { ...((step.output?.prepared ?? {}) as Fields), profile },
            `${scenarioName} bridge clarify 回复帧`,
          )
          assert.equal(protocol.wire(call.method, bridgePrepared), step.output?.wire)
        } else if (prompt) {
          // 官方 canonical 批量澄清以单字符串回复时无法映射多个 qid，必须拒绝。
          assert.equal(await h.interactions.answer({
            profile,
            session_id: sessionId,
            execution_generation: prompt.execution_generation,
            prompt_id: promptId,
            requestId: null,
            kind: 'clarify',
            answer: params.answer,
          }), false)
        }
      }
    }
  }
})

test('对照 actions-golden.json：官方 server-requests 断线保留、重连重试与过期拒绝', () => {
  resetServerRequestsForTests()
  const delivery = goldenScenario('server_request_delivery_and_retry')
  let connected = false
  let online = false
  const sent: Fields[] = []
  const delivered: Fields[] = []

  for (const step of delivery.steps) {
    switch (step.op) {
      case 'attach':
      case 'reattach':
        connected = true
        assert.deepEqual({ connected }, step.output)
        break
      case 'handleFrame': {
        const frame = step.input?.frame as Fields
        const method = typeof frame.method === 'string' ? frame.method : ''
        delivered.push({
          id: frame.id,
          method,
          params: frame.params,
        })
        rememberServerRequest({
          id: String(frame.id),
          method,
          params: (frame.params ?? {}) as Fields,
          respond: (result: Fields) => {
            if (!connected || !online) return false
            sent.push({ jsonrpc: '2.0', id: frame.id, result })
            return true
          },
          fail: () => false,
        } as never)
        assert.deepEqual(JSON.parse(JSON.stringify({
          ...(step.output ?? {}),
          delivered,
          sent,
          hasOpen: hasOpenServerRequest(String(frame.id)),
        })), step.output)
        break
      }
      case 'detach':
        connected = false
        assert.deepEqual({ connected }, step.output)
        break
      case 'respond': {
        const responded = respondToServerRequest(String(step.input?.id), (step.input?.result ?? {}) as Fields)
        assert.deepEqual({ responded, sent, hasOpen: hasOpenServerRequest(String(step.input?.id)) }, step.output)
        break
      }
      case 'respond_retry': {
        online = true
        const responded = respondToServerRequest(String(step.input?.id), (step.input?.result ?? {}) as Fields)
        assert.deepEqual({ responded, sent, hasOpen: hasOpenServerRequest(String(step.input?.id)) }, step.output)
        break
      }
      case 'respond_after_settled': {
        const responded = respondToServerRequest(String(step.input?.id), (step.input?.result ?? {}) as Fields)
        assert.deepEqual({ responded, sent, hasOpen: hasOpenServerRequest(String(step.input?.id)) }, step.output)
        break
      }
      default:
        break
    }
  }

  const expired = goldenScenario('server_request_expired_respond')
  resetServerRequestsForTests()
  const expiredStep = expired.steps[0]
  const responded = respondToServerRequest(String(expiredStep.input?.id), (expiredStep.input?.result ?? {}) as Fields)
  assert.deepEqual({ responded, hasOpen: hasOpenServerRequest(String(expiredStep.input?.id)) }, expiredStep.output)
})
