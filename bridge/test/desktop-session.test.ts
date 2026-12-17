import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { beforeEach, test } from 'node:test'

import { DesktopSession } from '../src/desktop-session.ts'
import { clearSingleFlightSessionResumeState } from '../../third_party/hermes-desktop/single-flight-resume.ts'

interface GoldenSnapshot {
  profile: string
  value: Record<string, unknown>
}

interface GoldenRequest {
  method: string
  params: Record<string, unknown>
  wire: string
  prepared: Record<string, unknown>
}

interface GoldenFile {
  snapshots: GoldenSnapshot[]
  requests: GoldenRequest[]
  flights: {
    inputs: Array<[string, string]>
    results: Array<{ session_id: string }>
    count: number
  }
}

const golden = JSON.parse(
  readFileSync(new URL('./desktop-golden.json', import.meta.url), 'utf8'),
) as GoldenFile

const delay = (ms = 5) => new Promise<void>((resolve) => setTimeout(resolve, ms))

function deepFreeze<T>(value: T): T {
  if (value !== null && typeof value === 'object' && !Object.isFrozen(value)) {
    Object.freeze(value)
    for (const key of Object.keys(value as object)) {
      deepFreeze((value as Record<string, unknown>)[key])
    }
  }

  return value
}

function fenceError(reason: string, revision: number, execution_generation: number): Error {
  return Object.assign(new Error(reason), {
    data: { reason, revision, execution_generation },
  })
}

beforeEach(() => {
  clearSingleFlightSessionResumeState()
})

test('desktop-golden snapshots/requests：丢失请求保留同一 id 且与官方基线一致', async () => {
  const session = new DesktopSession('golden-conn')

  for (const { profile, value } of golden.snapshots) {
    const snapshot = deepFreeze(structuredClone(value))
    const before = structuredClone(value)
    session.observeSnapshot('session.resume', { session_id: 'same', profile }, snapshot)
    assert.deepEqual(snapshot, before)
  }

  const actualRequests: GoldenRequest[] = []
  const normalizedIds = new Map<string, number>()
  const alphaTitleIds: string[] = []
  const betaTitleIds: string[] = []
  const cases: Array<[string, Record<string, unknown>]> = [
    ['session.title', { title: 'next' }],
    ['session.interrupt', {}],
    ['approval.respond', { prompt_id: 'same-prompt-id', choice: 'once' }],
    ['prompt.resolve_unknown', { admission_id: 'same-admission-id' }],
  ]

  for (const profile of ['alpha', 'beta', 'alpha']) {
    for (const [method, extra] of cases) {
      const params = { session_id: 'same', profile, ...extra }

      await assert.rejects(
        session.request(method, params, async (wire, prepared) => {
          const copy = structuredClone(prepared)

          if (method === 'session.title') {
            if (profile === 'alpha') alphaTitleIds.push(String(copy.request_id))
            else betaTitleIds.push(String(copy.request_id))
          }

          if (typeof copy.request_id === 'string') {
            const original = copy.request_id
            if (!normalizedIds.has(original)) normalizedIds.set(original, normalizedIds.size)
            copy.request_id = `request-${normalizedIds.get(original)}`
          }

          actualRequests.push({
            method,
            params: structuredClone(params),
            wire,
            prepared: copy,
          })

          // 模拟回复丢失：不调用结算，让官方协议保留本次请求的幂等身份。
          throw new Error('simulated lost reply')
        }),
        /simulated lost reply/,
      )
    }
  }

  assert.deepEqual(actualRequests, golden.requests)
  assert.equal(alphaTitleIds.length, 2)
  assert.equal(alphaTitleIds[0], alphaTitleIds[1])
  assert.notEqual(alphaTitleIds[0], betaTitleIds[0])
})

test('desktop-golden flights：同连接同会话合并，其他连接与会话独立', async () => {
  const sessions = new Map<string, DesktopSession>()
  const sessionFor = (connectionId: string): DesktopSession => {
    const existing = sessions.get(connectionId)
    if (existing) return existing
    const created = new DesktopSession(connectionId)
    sessions.set(connectionId, created)
    return created
  }

  let count = 0
  const results = await Promise.all(
    golden.flights.inputs.map(([connectionId, storedSessionId]) =>
      sessionFor(connectionId).resume(
        'session.resume',
        { session_id: storedSessionId, profile: 'default' },
        async () => ({ session_id: `rt-${++count}` }),
      ),
    ),
  )

  assert.deepEqual(results, golden.flights.results)
  assert.equal(count, golden.flights.count)
})

test('event 克隆后同步，profile 参数优先且不修改调用方', async () => {
  const session = new DesktopSession('event-conn')
  session.observeSnapshot(
    'session.resume',
    { session_id: 'same', profile: 'beta' },
    {
      session_id: 'same',
      revision: 20,
      execution_generation: 9,
      prompts: [{ kind: 'approval', prompt_id: 'beta-prompt', execution_generation: 9 }],
    },
  )

  const infoEvent = deepFreeze({
    type: 'session.info',
    session_id: 'same',
    profile: 'beta',
    payload: {
      pending: [{ admission_id: 'a1', text: 'hello', status: 'queued' }],
      revision: 30,
      execution_generation: 10,
    },
  })
  const infoBefore = structuredClone(infoEvent)
  session.event(infoEvent, 'alpha')
  assert.deepEqual(infoEvent, infoBefore)

  const sent: Array<{ wire: string; prepared: Record<string, unknown> }> = []
  const send = async (wire: string, prepared: Record<string, unknown>) => {
    sent.push({ wire, prepared: structuredClone(prepared) })
    if (wire === 'session.interrupt') return { ok: true }
    return { session_id: 'same', revision: 31, operation: 'rename' }
  }

  await session.request('session.interrupt', { session_id: 'same', profile: 'alpha' }, send)
  assert.equal(sent.at(-1)?.prepared.execution_generation, 10)
  await session.request('session.interrupt', { session_id: 'same', profile: 'beta' }, send)
  assert.equal(sent.at(-1)?.prepared.execution_generation, 9)

  await session.request('session.title', { session_id: 'same', profile: 'alpha', title: 'a' }, send)
  assert.equal(sent.at(-1)?.prepared.expected_revision, 30)
  await session.request('session.title', { session_id: 'same', profile: 'beta', title: 'b' }, send)
  assert.equal(sent.at(-1)?.prepared.expected_revision, 20)

  const approvalEvent = deepFreeze({
    type: 'approval.request',
    session_id: 'same',
    profile: 'beta',
    payload: {
      prompt_id: 'alpha-prompt',
      execution_generation: 10,
      command: 'build',
      choices: ['once'],
    },
  })
  const approvalBefore = structuredClone(approvalEvent)
  session.event(approvalEvent, 'alpha')
  assert.deepEqual(approvalEvent, approvalBefore)
  assert.equal('request_id' in (approvalEvent.payload as Record<string, unknown>), false)

  const approvalSend = async (wire: string, prepared: Record<string, unknown>) => {
    sent.push({ wire, prepared: structuredClone(prepared) })
    return { status: 'resolved' }
  }
  await session.request(
    'approval.respond',
    { session_id: 'same', profile: 'alpha', request_id: 'alpha-prompt', choice: 'once' },
    approvalSend,
  )
  assert.equal(sent.at(-1)?.prepared.execution_generation, 10)
  await assert.rejects(
    session.request(
      'approval.respond',
      { session_id: 'same', profile: 'beta', request_id: 'alpha-prompt', choice: 'once' },
      approvalSend,
    ),
    /stale or unavailable/,
  )
})

test('observeSnapshot 吸收权威快照状态且不修改输入', async () => {
  const session = new DesktopSession('observe-conn')
  const snapshot = deepFreeze({
    session_id: 's',
    stored_session_id: 's',
    revision: 4,
    execution_generation: 2,
    prompts: [{ kind: 'approval', prompt_id: 'p1', execution_generation: 2 }],
    pending: [{ admission_id: 'lost', status: 'unknown', execution_generation: 1 }],
  })
  const before = structuredClone(snapshot)

  session.observeSnapshot('gateway:session.resume', { session_id: 's', profile: 'work' }, snapshot)
  assert.deepEqual(snapshot, before)

  const prepared: Array<{ wire: string; prepared: Record<string, unknown> }> = []
  const send = async (wire: string, next: Record<string, unknown>) => {
    prepared.push({ wire, prepared: structuredClone(next) })
    throw new Error('lost')
  }

  await assert.rejects(
    session.request('session.title', { session_id: 's', profile: 'work', title: 't' }, send),
  )
  assert.equal(prepared.at(-1)?.prepared.expected_revision, 4)
  await assert.rejects(
    session.request('session.interrupt', { session_id: 's', profile: 'work' }, send),
  )
  assert.equal(prepared.at(-1)?.prepared.execution_generation, 2)
  await assert.rejects(
    session.request(
      'approval.respond',
      { session_id: 's', profile: 'work', prompt_id: 'p1', choice: 'once' },
      send,
    ),
  )
  assert.equal(prepared.at(-1)?.prepared.execution_generation, 2)
  await assert.rejects(
    session.request(
      'prompt.resolve_unknown',
      { session_id: 's', profile: 'work', admission_id: 'lost' },
      send,
    ),
  )
  assert.equal(prepared.at(-1)?.prepared.execution_generation, 1)
})

test('request 成功路径：恢复、审批、反问、提交、变更、命令与压缩结算', async () => {
  const session = new DesktopSession('success-conn')
  const calls: Array<{ wire: string; prepared: Record<string, unknown> }> = []
  let resumeCalls = 0

  const send = async (wire: string, prepared: Record<string, unknown>) => {
    calls.push({ wire, prepared: structuredClone(prepared) })

    if (wire === 'session.resume') {
      resumeCalls += 1
      if (resumeCalls === 1) {
        return {
          session_id: 's',
          stored_session_id: 's',
          revision: 5,
          execution_generation: 2,
          running: false,
          replay_epoch: 'epoch',
          last_sequence: 1,
          messages: [{ role: 'assistant', text: 'hi' }],
          info: {},
          prompts: [
            { kind: 'approval', prompt_id: 'p1', execution_generation: 2, command: 'build', choices: ['once'] },
            { kind: 'clarify', prompt_id: 'q1', execution_generation: 2, question: 'Q?', choices: ['a', 'b'] },
          ],
          pending: [],
        }
      }

      return {
        session_id: 's',
        stored_session_id: 's',
        revision: 9,
        execution_generation: 4,
        messages: [{ role: 'assistant', content: 'summary' }],
        info: { title: 'T' },
        prompts: [],
      }
    }

    if (wire === 'prompt.submit') {
      return { admission_id: 'adm1', status: 'queued', ref: { session_id: 's', profile_id: '/p' } }
    }
    if (wire === 'approval.respond' || wire === 'clarify.respond') {
      return { status: 'resolved' }
    }
    if (wire === 'session.mutate') {
      if (prepared.operation === 'rename') {
        return { session_id: 's', revision: 6, operation: 'rename', title: 'T' }
      }
      if (prepared.operation === 'model') {
        return { session_id: 's', revision: 7, execution_generation: 3, operation: 'model', model: 'new', provider: 'custom' }
      }
      if (prepared.operation === 'compress') {
        return { session_id: 's', revision: 8, execution_generation: 4, operation: 'compress', target_session_id: 's', message_count: 2 }
      }
    }

    throw new Error(`unexpected ${wire}`)
  }

  const resumed = (await session.request('session.resume', { session_id: 's', profile: 'work' }, send)) as Record<string, any>
  assert.equal(calls[0].wire, 'session.resume')
  assert.deepEqual(calls[0].prepared, { session_id: 's', profile: 'work' })
  assert.equal(resumed.pending_approval.request_id, 'p1')
  assert.equal(resumed.pending_clarify.request_id, 'q1')
  assert.equal(resumed.open_requests.length, 2)

  await session.request(
    'approval.respond',
    { session_id: 's', profile: 'work', prompt_id: 'p1', choice: 'once' },
    send,
  )
  assert.equal(calls.at(-1)?.wire, 'approval.respond')
  assert.equal(calls.at(-1)?.prepared.execution_generation, 2)
  assert.equal(calls.at(-1)?.prepared.prompt_id, 'p1')

  await session.request(
    'clarify.respond',
    { session_id: 's', profile: 'work', request_id: 'q1', answer: 'a' },
    send,
  )
  assert.equal(calls.at(-1)?.wire, 'clarify.respond')
  assert.equal(calls.at(-1)?.prepared.prompt_id, 'q1')
  assert.equal(calls.at(-1)?.prepared.answer, 'a')

  const submitted = (await session.request(
    'prompt.submit',
    { session_id: 's', profile: 'work', text: 'next' },
    send,
  )) as Record<string, any>
  const submitCall = calls.at(-1)!
  assert.equal(submitCall.wire, 'prompt.submit')
  assert.equal(typeof submitCall.prepared.submission_id, 'string')
  assert.equal(submitted.session_id, 's')
  assert.equal(submitted.submission_id, submitCall.prepared.submission_id)
  assert.equal(submitted.admission_id, 'adm1')

  const renamed = (await session.request(
    'session.title',
    { session_id: 's', profile: 'work', title: 'T' },
    send,
  )) as Record<string, any>
  const titleCall = calls.at(-1)!
  assert.equal(titleCall.wire, 'session.mutate')
  assert.equal(titleCall.prepared.operation, 'rename')
  assert.equal(titleCall.prepared.expected_revision, 5)
  assert.equal(titleCall.prepared.profile, 'work')
  assert.equal(renamed.ok, true)

  const switched = (await session.request(
    'slash.exec',
    { session_id: 's', profile: 'work', command: '/model new --provider custom' },
    send,
  )) as Record<string, any>
  const modelCall = calls.at(-1)!
  assert.equal(modelCall.wire, 'session.mutate')
  assert.equal(modelCall.prepared.operation, 'model')
  assert.equal(modelCall.prepared.expected_revision, 6)
  assert.equal(modelCall.prepared.expected_generation, 2)
  assert.equal(switched.type, 'exec')
  assert.match(String(switched.output), /new/)

  const compressed = (await session.request(
    'session.compress',
    { session_id: 's', profile: 'work', focus_topic: 'billing' },
    send,
  )) as Record<string, any>
  const compressCalls = calls.slice(-2)
  assert.equal(compressCalls[0].wire, 'session.mutate')
  assert.equal(compressCalls[0].prepared.operation, 'compress')
  assert.equal(compressCalls[0].prepared.expected_revision, 7)
  assert.equal(compressCalls[0].prepared.expected_generation, 3)
  assert.equal(compressCalls[1].wire, 'session.resume')
  assert.deepEqual(compressCalls[1].prepared, { session_id: 's', profile: 'work' })
  assert.deepEqual(compressed.messages, [{ role: 'assistant', content: 'summary' }])
  assert.equal(compressed.info.title, 'T')
  assert.match(String(compressed.host_ack.output), /2/)
})

test('request 仅按官方 retryableFence 条件重试且最多一次', async () => {
  const session = new DesktopSession('retry-conn')
  session.observeSnapshot(
    'session.resume',
    { session_id: 's', profile: 'p' },
    { session_id: 's', revision: 4, execution_generation: 2, prompts: [] },
  )

  let attempts = 0
  const calls: Array<Record<string, unknown>> = []
  const send = async (_wire: string, prepared: Record<string, unknown>) => {
    calls.push(structuredClone(prepared))
    attempts += 1
    if (attempts === 1) {
      throw fenceError('stale_generation', 6, 3)
    }
    return {
      session_id: 's',
      revision: (prepared.expected_revision as number) + 1,
      execution_generation: (prepared.expected_generation as number) + 1,
      operation: 'model',
      model: 'picked',
      status: 'deferred',
    }
  }

  const result = (await session.request(
    'config.set',
    { session_id: 's', profile: 'p', key: 'model', value: 'picked --provider custom' },
    send,
  )) as Record<string, any>
  assert.equal(calls.length, 2)
  assert.equal(calls[0].expected_revision, 4)
  assert.equal(calls[0].expected_generation, 2)
  assert.equal(calls[1].expected_revision, 6)
  assert.equal(calls[1].expected_generation, 3)
  assert.notEqual(calls[1].request_id, calls[0].request_id)
  assert.equal(result.ok, true)
  assert.equal(result.deferred, true)
  assert.equal(result.model, 'picked')

  let loopCalls = 0
  const alwaysStale = async () => {
    loopCalls += 1
    throw fenceError('revision_conflict', 9, 5)
  }
  await assert.rejects(
    session.request(
      'config.set',
      { session_id: 's', profile: 'p', key: 'model', value: 'loop --provider custom' },
      alwaysStale,
    ),
    /revision_conflict/,
  )
  assert.equal(loopCalls, 2)

  // session.title 不是官方可重试的取值变更，即使带新围栏也只发一次。
  let titleCalls = 0
  const titleStale = async () => {
    titleCalls += 1
    throw fenceError('revision_conflict', 12, 6)
  }
  await assert.rejects(
    session.request('session.title', { session_id: 's', profile: 'p', title: 'x' }, titleStale),
    /revision_conflict/,
  )
  assert.equal(titleCalls, 1)
})

test('内部 request 合并同 Profile/会话/语义的恢复，并隔离其他维度', async () => {
  const session = new DesktopSession('merge-conn')
  const byTitle = await Promise.all(['a', 'b'].map(title =>
    session.request('session.resume', { title }, async (_, params) => ({ session_id: params.title }))))
  assert.deepEqual(byTitle.map(value => (value as { session_id: string }).session_id), ['a', 'b'])
  let sends = 0
  const send = async () => {
    sends += 1
    await delay()
    return { session_id: 's', revision: 4, execution_generation: 2, prompts: [], messages: [], info: {} }
  }
  const [first, second] = await Promise.all([
    session.request('session.resume', { session_id: 's', profile: 'work' }, send),
    session.request('session.resume', { session_id: 's', profile: 'work' }, send),
  ])
  assert.equal(sends, 1)
  assert.deepEqual(first, second)

  // wire 等价的 resume/activate 在消息语义相同时合并。
  const activateSession = new DesktopSession('activate-conn')
  let activateSends = 0
  const activateSend = async () => {
    activateSends += 1
    await delay()
    return { session_id: 's', revision: 4, execution_generation: 2, prompts: [], messages: [], info: {} }
  }
  const [fromResume, fromActivate] = await Promise.all([
    activateSession.request('session.resume', { session_id: 's', profile: 'work' }, activateSend),
    activateSession.request('session.activate', { session_id: 's', profile: 'work' }, activateSend),
  ])
  assert.equal(activateSends, 1)
  assert.deepEqual(fromResume, fromActivate)

  // 不同 Profile 隔离，各自返回自己的权威快照。
  const profileSession = new DesktopSession('profile-conn')
  const seenProfiles: unknown[] = []
  const profileSend = async (_wire: string, prepared: Record<string, unknown>) => {
    seenProfiles.push(prepared.profile)
    await delay()
    const profile = String(prepared.profile)
    return {
      session_id: 'same',
      revision: profile === 'alpha' ? 4 : 20,
      execution_generation: profile === 'alpha' ? 2 : 9,
      prompts: [],
      messages: [],
      info: {},
    }
  }
  const [alpha, beta] = (await Promise.all([
    profileSession.request('session.resume', { session_id: 'same', profile: 'alpha' }, profileSend),
    profileSession.request('session.resume', { session_id: 'same', profile: 'beta' }, profileSend),
  ])) as Array<Record<string, unknown>>
  assert.deepEqual(seenProfiles, ['alpha', 'beta'])
  assert.equal(alpha.revision, 4)
  assert.equal(beta.revision, 20)

  // 不同连接实例隔离。
  const connectionA = new DesktopSession('conn-a')
  const connectionB = new DesktopSession('conn-b')
  let sendsA = 0
  let sendsB = 0
  const sendA = async () => {
    sendsA += 1
    await delay()
    return { session_id: 'same', revision: 1, execution_generation: 1, prompts: [], messages: [], info: {} }
  }
  const sendB = async () => {
    sendsB += 1
    await delay()
    return { session_id: 'same', revision: 2, execution_generation: 1, prompts: [], messages: [], info: {} }
  }
  await Promise.all([
    connectionA.request('session.resume', { session_id: 'same', profile: 'work' }, sendA),
    connectionB.request('session.resume', { session_id: 'same', profile: 'work' }, sendB),
  ])
  assert.equal(sendsA, 1)
  assert.equal(sendsB, 1)

  // 省略消息的恢复不能被需要消息的恢复复用，按官方语义排队后另发一次。
  const semanticSession = new DesktopSession('semantic-conn')
  let release!: () => void
  const gate = new Promise<void>((resolve) => {
    release = resolve
  })
  let markStarted!: () => void
  const started = new Promise<void>((resolve) => {
    markStarted = resolve
  })
  const startedPrepared: Array<Record<string, unknown>> = []
  const semanticSend = async (_wire: string, prepared: Record<string, unknown>) => {
    startedPrepared.push(structuredClone(prepared))
    if (startedPrepared.length === 1) markStarted()
    if (prepared.omit_messages === true) await gate
    return {
      session_id: 's',
      revision: startedPrepared.length,
      execution_generation: 1,
      prompts: [],
      messages: prepared.omit_messages === true ? undefined : [{ role: 'assistant', text: 'hi' }],
      info: {},
    }
  }
  const omitted = semanticSession.request(
    'session.resume',
    { session_id: 's', profile: 'work', omit_messages: true },
    semanticSend,
  )
  const full = semanticSession.request('session.resume', { session_id: 's', profile: 'work' }, semanticSend)
  await started
  assert.equal(startedPrepared.length, 1)
  assert.equal(startedPrepared[0].omit_messages, true)
  release()
  const [omittedResult, fullResult] = (await Promise.all([omitted, full])) as Array<Record<string, unknown>>
  assert.equal(startedPrepared.length, 2)
  assert.equal(startedPrepared[1].omit_messages, undefined)
  assert.equal(omittedResult.revision, 1)
  assert.equal(fullResult.revision, 2)

  // 已有需要消息的恢复时，省略消息的调用可加入同一强快照。
  const strongerSession = new DesktopSession('stronger-conn')
  let strongerSends = 0
  let releaseStronger!: () => void
  const strongerGate = new Promise<void>((resolve) => {
    releaseStronger = resolve
  })
  let markStronger!: () => void
  const strongerStarted = new Promise<void>((resolve) => {
    markStronger = resolve
  })
  const strongerSend = async () => {
    strongerSends += 1
    markStronger()
    await strongerGate
    return { session_id: 's', revision: 3, execution_generation: 1, prompts: [], messages: [], info: {} }
  }
  const strongerFull = strongerSession.request('session.resume', { session_id: 's', profile: 'work' }, strongerSend)
  const strongerOmitted = strongerSession.request(
    'session.resume',
    { session_id: 's', profile: 'work', omit_messages: true },
    strongerSend,
  )
  await strongerStarted
  releaseStronger()
  const [strongerFullResult, strongerOmittedResult] = await Promise.all([strongerFull, strongerOmitted])
  assert.equal(strongerSends, 1)
  assert.deepEqual(strongerFullResult, strongerOmittedResult)
})

test('resume 公共方法隔离内部 request 与 gateway 模式结果形状', async () => {
  const session = new DesktopSession('mode-conn')
  let internalSends = 0
  let gatewayRuns = 0

  const internal = session.request('session.resume', { session_id: 's', profile: 'work' }, async () => {
    internalSends += 1
    await delay()
    return { session_id: 's', revision: 4, execution_generation: 2, prompts: [], messages: [], info: {} }
  })

  let releaseGateway!: () => void
  const gatewayGate = new Promise<void>((resolve) => {
    releaseGateway = resolve
  })
  const rawSnapshot = { session_id: 's', revision: 4, execution_generation: 2, prompts: [], messages: [] }
  const gatewayRun = async () => {
    gatewayRuns += 1
    await gatewayGate
    return rawSnapshot
  }
  const gatewayA = session.resume('gateway:session.resume', { session_id: 's', profile: 'work' }, gatewayRun)
  const gatewayB = session.resume('gateway:session.resume', { session_id: 's', profile: 'work' }, gatewayRun)

  const internalResult = (await internal) as Record<string, unknown>
  assert.equal(internalSends, 1)
  assert.ok(Array.isArray(internalResult.open_requests))
  assert.equal(gatewayRuns, 1)

  releaseGateway()
  const [firstGateway, secondGateway] = await Promise.all([gatewayA, gatewayB])
  assert.equal(firstGateway, rawSnapshot)
  assert.equal(secondGateway, rawSnapshot)
  assert.equal(gatewayRuns, 1)
  assert.equal('open_requests' in rawSnapshot, false)
})
