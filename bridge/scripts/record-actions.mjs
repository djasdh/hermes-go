#!/usr/bin/env node
// 黑盒录制：直接加载锁定提交 446e305fe5508432c6980f06e43d92dab74d0ba0 的上游
// apps/desktop/src/api/canonical-protocol.ts 与 store/server-requests.ts，用 esbuild
// 在内存中打包；仅把 @hermes/shared 映射到仓库 third_party/hermes-shared/src/session-http-mutations.ts
// （提供 randomUuid）。不导入 bridge/src，不模拟业务实现。
//
// 样本来源均为官方仓库同提交的合成测试或协议夹具：
// - api/canonical-protocol.test.ts：提交回执/voice_stopped、队列 pending 投影、未知 admission 确认、
//   审批响应与 generation 过期；
// - api/canonical-clarify-batch.test.ts：prompt.submit 夹具中的 clarify_batch 透传；
// - api/canonical-clarify-lifecycle.test.ts、api/canonical-clarify-prompt.test.ts：
//   clarify 批量 questions/answers 快照与空白跳过；
// - api/canonical-clarify-prompt.test.ts、gateway-event/input-requests.settled.test.ts：
//   clarify/approval 实时事件与 settled 后过期；
// - api/canonical-retained-control-retire.test.ts：提交后丢失回执的旧控制不再重放；
// - api/canonical-unknown-admission-fence.test.ts：旧 generation 的 session.info 不清除存活 Discard；
// - app/session/hooks/use-prompt-actions/index.stop.test.tsx、app/chat/composer/queue-slot.test.tsx、
//   app/chat/composer/queue-hold.test.ts、app/chat/composer/hooks/use-composer-queue.test.tsx：
//   Stop hold_queue、prompt.cancel / steer_queued / resume_queue / replace_queued；
// - components/prompt-overlays.test.tsx 与 store/clarify.test.ts：真实 server request 经共享
//   JsonRpcRequestChannel 送达、断线应答保持打开、重连后重试发送，以及过期请求不可应答。
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from 'esbuild'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const argv = process.argv.slice(2)
const write = argv.includes('--write')
const sourceArg = argv.find(arg => arg !== '--write')

if (!sourceArg) {
  throw new Error('用法：node scripts/record-actions.mjs <绝对路径 apps/desktop/src> [--write]')
}

const sourceRoot = path.resolve(sourceArg)
const protocolPath = path.join(sourceRoot, 'api/canonical-protocol.ts')
const serverRequestsPath = path.join(sourceRoot, 'store/server-requests.ts')

if (!existsSync(protocolPath) || !existsSync(serverRequestsPath)) {
  throw new Error(`未找到官方 Desktop 源码：${sourceRoot}`)
}

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const sharedMutations = path.join(repoRoot, 'third_party/hermes-shared/src/session-http-mutations.ts')
const sharedChannel = path.join(repoRoot, 'third_party/hermes-shared/src/json-rpc-channel.ts')
const entry = [
  `export { CanonicalDesktopProtocol } from ${JSON.stringify(protocolPath)}`,
  `export { rememberServerRequest, respondToServerRequest, hasOpenServerRequest, resetServerRequestsForTests } from ${JSON.stringify(serverRequestsPath)}`,
  `export { JsonRpcRequestChannel } from ${JSON.stringify(sharedChannel)}`
].join('\n')

const built = await build({
  stdin: { contents: entry, resolveDir: repoRoot, loader: 'ts' },
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  target: 'node24',
  logLevel: 'silent',
  plugins: [{
    name: 'canonical-shared-mutations',
    setup(builder) {
      builder.onResolve({ filter: /^@hermes\/shared$/ }, () => ({ path: sharedMutations }))
    }
  }]
})

const official = await import(`data:text/javascript;base64,${Buffer.from(built.outputFiles[0].text).toString('base64')}`)
const {
  CanonicalDesktopProtocol,
  JsonRpcRequestChannel,
  hasOpenServerRequest,
  rememberServerRequest,
  resetServerRequestsForTests,
  respondToServerRequest
} = official

const clone = value => value === undefined ? undefined : structuredClone(value)
const json = value => value === undefined ? null : JSON.parse(JSON.stringify(value))
const errorJson = error => error instanceof Error ? { message: error.message } : json(error)
const messageOf = error => error instanceof Error ? error.message : String(error)

function prepareStep(protocol, method, params) {
  const input = json(params)

  try {
    const prepared = protocol.prepare(method, clone(params))

    return {
      step: {
        op: 'prepare',
        method,
        input,
        output: { prepared: json(prepared), wire: protocol.wire(method, prepared) }
      },
      prepared
    }
  } catch (error) {
    return { step: { op: 'prepare', method, input, error: messageOf(error) } }
  }
}

function resultStep(protocol, method, params, value) {
  const input = { method, params: json(params), value: json(value) }

  try {
    const output = protocol.result(method, clone(params), clone(value))

    return { step: { op: 'result', input, output: json(output) }, value: output }
  } catch (error) {
    return { step: { op: 'result', input, error: messageOf(error) } }
  }
}

function eventStep(protocol, event) {
  const input = json(event)

  try {
    protocol.event(event)

    return { step: { op: 'event', input, output: { event: json(event) } } }
  } catch (error) {
    return { step: { op: 'event', input, error: messageOf(error) } }
  }
}

const scenario = (name, source, steps) => ({ name, source, steps })
const scenarios = []

// ── 提交：显式 submission_id 的 admission 回执、目的地错配、身份保留 ──────────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []
  const params = { session_id: 's', submission_id: 'input' }

  steps.push(prepareStep(protocol, 'prompt.submit', params).step)

  const receipt = resultStep(protocol, 'prompt.submit', params, {
    admission_id: 'admission',
    ref: { session_id: 's', profile_id: '/tmp/profile' },
    status: 'queued'
  })

  steps.push(receipt.step)
  steps.push(resultStep(protocol, 'prompt.submit', { session_id: 'other', submission_id: 'input' }, receipt.value).step)

  scenarios.push(scenario(
    'submit_admission_receipt',
    'api/canonical-protocol.test.ts · canonical receipts preserve admission identity and replay restores fenced controls',
    steps
  ))
}

// ── 提交：无身份产者自动补 submission_id、voice_stopped 无 admission 回执 ────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []
  const prepared = prepareStep(protocol, 'prompt.submit', { session_id: 's', text: 'stop' })

  steps.push(prepared.step)
  steps.push(resultStep(protocol, 'prompt.submit', prepared.prepared, { voice_stopped: true, extra: 'dropped' }).step)
  steps.push(resultStep(protocol, 'prompt.submit', prepared.prepared, { voice_stopped: false }).step)
  steps.push(prepareStep(protocol, 'prompt.submit', { profile: 'default', session_id: 's', text: 'hi' }).step)

  scenarios.push(scenario(
    'submit_voice_stop_and_identityless',
    'api/canonical-protocol.test.ts · a voice_stopped prompt.submit reply is a settled no-admission receipt, never a mismatch; mints v4 create, submit and mutation ids',
    steps
  ))
}

// ── 提交：clarify_batch 夹具键由协议原样透传（能力门控在 Desktop 客户端层）────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = [
    prepareStep(protocol, 'prompt.submit', {
      session_id: 's', submission_id: 'batch-1', text: 'one', clarify_batch: true
    }).step,
    prepareStep(protocol, 'prompt.submit', {
      session_id: 's', submission_id: 'batch-2', text: 'two'
    }).step
  ]

  scenarios.push(scenario(
    'submit_clarify_batch_forwarding',
    'api/canonical-clarify-batch.test.ts · prompt.submit fixture params with canonical_clarify_batch owner',
    steps
  ))
}

// ── 排队：resume 快照与实时 session.info 共用 pending_submissions 投影 ───────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const pending = [{ admission_id: 'a', input_id: 'original', text: 'queued text', status: 'queued' }]
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', {}, { session_id: 's', pending }).step)
  steps.push(eventStep(protocol, {
    type: 'session.info', session_id: 's', payload: { pending: clone(pending) }
  }).step)
  steps.push(eventStep(protocol, {
    type: 'session.info', session_id: 's', payload: { pending: [] }
  }).step)

  scenarios.push(scenario(
    'queue_pending_projection',
    'api/canonical-protocol.test.ts · pending resume and live updates share the existing queue projection',
    steps
  ))
}

// ── 排队/提交：一次 prompt.submit 会退休该会话丢失回执的旧控制，下一次改名重新取身份 ──────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', { session_id: 's' }, {
    session_id: 's', revision: 7, execution_generation: 3
  }).step)
  steps.push(prepareStep(protocol, 'session.title', { session_id: 's', title: 'A' }).step)
  steps.push(prepareStep(protocol, 'prompt.submit', { session_id: 's', text: 'go', submission_id: 'x' }).step)
  steps.push(prepareStep(protocol, 'session.title', { session_id: 's', title: 'A' }).step)

  scenarios.push(scenario(
    'submit_retires_lost_reply_controls',
    'api/canonical-retained-control-retire.test.ts · a prompt submit retires the session lost-reply controls',
    steps
  ))
}

// ── 排队：未知 admission 只能用它自己的 generation 确认；其余 queued/started 行不能确认 ────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', { session_id: 's' }, {
    session_id: 's',
    stored_session_id: 's',
    execution_generation: 9,
    revision: 2,
    pending: [
      { admission_id: 'lost', status: 'unknown', execution_generation: 4, text: 'LOST' },
      { admission_id: 'next', status: 'queued', execution_generation: null, text: 'NEXT' }
    ]
  }).step)
  steps.push(prepareStep(protocol, 'prompt.resolve_unknown', { session_id: 's', admission_id: 'lost' }).step)
  steps.push(prepareStep(protocol, 'prompt.resolve_unknown', { session_id: 's', admission_id: 'next' }).step)
  steps.push(resultStep(protocol, 'prompt.resolve_unknown', {
    session_id: 's', admission_id: 'lost', execution_generation: 4
  }, {
    admission_id: 'lost',
    ref: { session_id: 's', profile_id: '/tmp/profile' },
    status: 'terminal',
    outcome: 'interrupted'
  }).step)
  steps.push(eventStep(protocol, {
    type: 'session.info',
    session_id: 's',
    payload: {
      pending: [{ admission_id: 'next', status: 'started', execution_generation: 10, text: 'NEXT' }],
      execution_generation: 10
    }
  }).step)
  steps.push(prepareStep(protocol, 'prompt.resolve_unknown', { session_id: 's', admission_id: 'lost' }).step)

  scenarios.push(scenario(
    'queue_unknown_admission_discard',
    'api/canonical-protocol.test.ts · acknowledging a turn lost across a restart presents the unknown row\'s own generation',
    steps
  ))
}

// ── 排队：旧 generation 的 session.info 重放不清除仍存活的未知 admission ────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(eventStep(protocol, {
    type: 'session.info',
    session_id: 's',
    payload: {
      execution_generation: 2,
      pending: [{ admission_id: 'lost', status: 'unknown', execution_generation: 2 }]
    }
  }).step)
  steps.push(eventStep(protocol, {
    type: 'session.info',
    session_id: 's',
    payload: { execution_generation: 1, pending: [] }
  }).step)
  steps.push(prepareStep(protocol, 'prompt.resolve_unknown', { session_id: 's', admission_id: 'lost' }).step)
  steps.push(eventStep(protocol, {
    type: 'session.info',
    session_id: 's',
    payload: { execution_generation: 2, pending: [] }
  }).step)
  steps.push(prepareStep(protocol, 'prompt.resolve_unknown', { session_id: 's', admission_id: 'lost' }).step)

  scenarios.push(scenario(
    'queue_unknown_admission_stale_replay_fence',
    'api/canonical-unknown-admission-fence.test.ts · a stale session.info replay leaves the live Discard action usable',
    steps
  ))
}

// ── 取消/排队：Stop 的 hold_queue、取消排队、steer/resume/replace 编辑身份保留 ─────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []
  const replaceParams = {
    session_id: 'runtime-1',
    admission_id: 'adm-1',
    text: 'new words',
    submission_id: 'replace-edit'
  }

  steps.push(resultStep(protocol, 'session.resume', { session_id: 'runtime-1' }, {
    session_id: 'runtime-1',
    stored_session_id: 'runtime-1',
    revision: 2,
    execution_generation: 5,
    messages: [],
    prompts: []
  }).step)
  steps.push(prepareStep(protocol, 'session.interrupt', { session_id: 'runtime-1' }).step)
  steps.push(prepareStep(protocol, 'session.interrupt', { session_id: 'runtime-1', hold_queue: true }).step)

  const cancel = prepareStep(protocol, 'prompt.cancel', {
    session_id: 'runtime-1', admission_id: 'adm-1'
  })

  steps.push(cancel.step)
  steps.push(resultStep(protocol, 'prompt.cancel', cancel.prepared, {
    admission_id: 'adm-1', status: 'terminal', outcome: 'cancelled'
  }).step)
  steps.push(prepareStep(protocol, 'prompt.steer_queued', {
    session_id: 'runtime-1', admission_id: 'adm-1'
  }).step)
  steps.push(prepareStep(protocol, 'prompt.resume_queue', { session_id: 'resume-refused' }).step)
  steps.push(prepareStep(protocol, 'prompt.replace_queued', replaceParams).step)
  steps.push(prepareStep(protocol, 'prompt.replace_queued', replaceParams).step)

  scenarios.push(scenario(
    'cancel_interrupt_and_queue_verbs',
    'index.stop.test.tsx hold_queue; queue-slot.test.tsx prompt.cancel/steer_queued; queue-hold.test.ts resume_queue; use-composer-queue.test.tsx replace_queued retry identity',
    steps
  ))
}

// ── clarify 批量：快照把 questions/answers 投影进 open_requests，响应带 generation/prompt 围栏 ──
{
  const protocol = new CanonicalDesktopProtocol()
  const questions = [
    { qid: 'q1', question: 'Which target?', choices: ['staging'], multi_select: false },
    { qid: 'q2', question: 'Which mode?', choices: ['read only'], multi_select: false }
  ]
  const answers = { q1: 'staging' }
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', { session_id: 'waiting' }, {
    session_id: 'waiting',
    revision: 1,
    execution_generation: 3,
    prompts: [
      { kind: 'clarify', prompt_id: 'question-1', questions, answers, execution_generation: 3 }
    ]
  }).step)
  steps.push(prepareStep(protocol, 'clarify.respond', {
    session_id: 'waiting',
    profile: 'default',
    request_id: 'question-1',
    answer: 'staging'
  }).step)

  scenarios.push(scenario(
    'clarify_batch_snapshot_and_respond',
    'api/canonical-clarify-lifecycle.test.ts · snapshots expose batch question params without losing already locked answers',
    steps
  ))
}

// ── clarify 实时/过期：实时请求补 request_id；跳过为空字符串；settled 后响应按过期拒绝 ─────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(eventStep(protocol, {
    type: 'clarify.request',
    session_id: 's',
    payload: {
      kind: 'clarify',
      prompt_id: 'c1',
      execution_generation: 7,
      question: 'Which target?',
      choices: ['staging', 'prod'],
      multi_select: false
    }
  }).step)
  steps.push(prepareStep(protocol, 'clarify.respond', {
    session_id: 's', profile: 'default', request_id: 'c1', answer: 'staging'
  }).step)
  steps.push(prepareStep(protocol, 'clarify.respond', {
    session_id: 's', profile: 'default', request_id: 'c1', answer: ''
  }).step)
  steps.push(eventStep(protocol, {
    type: 'clarify.settled',
    session_id: 's',
    payload: { prompt_id: 'c1', execution_generation: 7 }
  }).step)
  steps.push(prepareStep(protocol, 'clarify.respond', {
    session_id: 's', profile: 'default', request_id: 'c1', answer: ''
  }).step)

  scenarios.push(scenario(
    'clarify_live_prompt_skip_and_settle',
    'api/canonical-clarify-prompt.test.ts live clarify.request/lock; gateway-event/input-requests.settled.test.ts prompt_id settled lifecycle',
    steps
  ))
}

// ── 审批：快照投影 pending_approval 与围栏响应，generation 前进后旧审批过期 ────────────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', { session_id: 's' }, {
    session_id: 's',
    stored_session_id: 's',
    execution_generation: 3,
    prompts: [{ kind: 'approval', prompt_id: 'p', execution_generation: 3, command: 'test' }]
  }).step)
  steps.push(prepareStep(protocol, 'approval.respond', {
    session_id: 's', request_id: 'p', choice: 'once'
  }).step)
  steps.push(eventStep(protocol, {
    type: 'message.start', session_id: 's', payload: { execution_generation: 4 }
  }).step)
  steps.push(prepareStep(protocol, 'approval.respond', {
    session_id: 's', request_id: 'p', choice: 'once'
  }).step)

  scenarios.push(scenario(
    'approval_prompt_and_stale_generation',
    'api/canonical-protocol.test.ts · canonical receipts preserve admission identity and replay restores fenced controls',
    steps
  ))
}

// ── 审批：对端窗口回答后 approval.settled 只让匹配 prompt 过期，其他审批仍可回答 ───────────────
{
  const protocol = new CanonicalDesktopProtocol()
  const steps = []

  steps.push(resultStep(protocol, 'session.resume', { session_id: 's1' }, {
    session_id: 's1',
    revision: 1,
    execution_generation: 3,
    prompts: [
      { kind: 'approval', prompt_id: 'p-1', command: 'rm a', choices: ['once', 'deny'], execution_generation: 3 },
      { kind: 'approval', prompt_id: 'p-2', command: 'rm b', choices: ['once', 'deny'], execution_generation: 3 }
    ]
  }).step)
  steps.push(eventStep(protocol, {
    type: 'approval.settled',
    session_id: 's1',
    payload: { prompt_id: 'p-1', execution_generation: 3 }
  }).step)
  steps.push(prepareStep(protocol, 'approval.respond', {
    session_id: 's1', request_id: 'p-1', choice: 'once'
  }).step)
  steps.push(prepareStep(protocol, 'approval.respond', {
    session_id: 's1', request_id: 'p-2', choice: 'once'
  }).step)

  scenarios.push(scenario(
    'approval_peer_settled_only_target',
    'gateway-event/input-requests.settled.test.ts · canonical approval.settled clears the bar a peer window answered and leaves other prompts alone',
    steps
  ))
}

// ── 真实 server request：共享通道送达 sudo 帧；断线时应答返回 false 且保留；重连后重试成功 ─────
{
  resetServerRequestsForTests()
  const channel = new JsonRpcRequestChannel()
  const sent = []
  const delivered = []
  const transport = { send: text => void sent.push(text) }
  const snapshot = () => ({
    sent: sent.map(text => JSON.parse(text)),
    hasOpen: hasOpenServerRequest('sudo-1')
  })
  const steps = []

  channel.attach(transport)
  steps.push({ op: 'attach', input: { transport: 'fixture' }, output: { connected: channel.connected } })
  channel.onRequest(request => {
    rememberServerRequest(request)
    delivered.push({ id: request.id, method: request.method, params: json(request.params) })
  })

  const frame = {
    id: 'sudo-1',
    jsonrpc: '2.0',
    method: 'sudo',
    params: { session_id: 's1' }
  }
  const handled = channel.handleFrame(JSON.stringify(frame))

  steps.push({
    op: 'handleFrame',
    input: { frame },
    output: { handled: json(handled), delivered: json(delivered), ...snapshot() }
  })

  channel.detach(new Error('socket closed'))
  steps.push({
    op: 'detach',
    input: { error: 'socket closed' },
    output: { connected: channel.connected }
  })

  const duringOutage = respondToServerRequest('sudo-1', { value: 'pw' })

  steps.push({
    op: 'respond',
    input: { id: 'sudo-1', result: { value: 'pw' } },
    output: { responded: duringOutage, ...snapshot() }
  })

  channel.attach(transport)
  steps.push({ op: 'reattach', input: { transport: 'fixture' }, output: { connected: channel.connected } })

  const retried = respondToServerRequest('sudo-1', { value: 'pw' })

  steps.push({
    op: 'respond_retry',
    input: { id: 'sudo-1', result: { value: 'pw' } },
    output: { responded: retried, ...snapshot() }
  })

  const afterSettled = respondToServerRequest('sudo-1', { value: 'pw' })

  steps.push({
    op: 'respond_after_settled',
    input: { id: 'sudo-1', result: { value: 'pw' } },
    output: { responded: afterSettled, ...snapshot() }
  })

  scenarios.push(scenario(
    'server_request_delivery_and_retry',
    'components/prompt-overlays.test.tsx · keeps a sudo card open when its socket dropped, then sends the password once it is back',
    steps
  ))
}

// ── 真实 server request：已经不存在的请求不能再应答（过期/其他窗口已答）────────────────────────
{
  resetServerRequestsForTests()
  const responded = respondToServerRequest('req-a', {})

  scenarios.push(scenario(
    'server_request_expired_respond',
    'store/clarify.test.ts · still reports the skip when the server request is already gone (expired / other window answered)',
    [{
      op: 'respond',
      input: { id: 'req-a', result: {} },
      output: { responded, hasOpen: hasOpenServerRequest('req-a') }
    }]
  ))
}

// 随机 UUID 按首次出现替换为稳定占位符，同时保留重试/回执中的相等关系。
const V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
const uuids = new Map()
const normalize = value => {
  if (Array.isArray(value)) {
    return value.map(normalize)
  }

  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [key, normalize(item)]))
  }

  if (typeof value === 'string' && V4.test(value)) {
    if (!uuids.has(value)) {
      uuids.set(value, `<uuid-${uuids.size + 1}>`)
    }

    return uuids.get(value)
  }

  return value
}

const recording = {
  upstream_commit: UPSTREAM_COMMIT,
  modules: {
    protocol: 'apps/desktop/src/api/canonical-protocol.ts',
    server_requests: 'apps/desktop/src/store/server-requests.ts',
    shared_channel: 'third_party/hermes-shared/src/json-rpc-channel.ts',
    shared_mutations: 'third_party/hermes-shared/src/session-http-mutations.ts'
  },
  scenarios: normalize(scenarios)
}
const output = JSON.stringify(recording, null, 2) + '\n'
const file = new URL('../test/actions-golden.json', import.meta.url)

if (write) {
  writeFileSync(file, output)
} else if (!existsSync(file) || readFileSync(file, 'utf8') !== output) {
  throw new Error('官方动作录制结果与锁定数据不符')
}

const stepCount = scenarios.reduce((total, item) => total + item.steps.length, 0)
console.log(`动作场景 ${scenarios.length}，步骤 ${stepCount} → ${file.pathname}`)
