// 跨 ID 恢复兼容性：请求用 stored ID，快照/增量用 runtime ID（官方历史选择器语义）。
//
// 已验证可通过的范围：快照结算后才到达的 runtime ID 增量，按快照写入的
// session_id 归属路由，在结果之后发布且不被去重丢弃（见下方测试）。
//
// 已知限制（未修）：快照结算前到达的 runtime ID 增量无法按 session_id 归入
// stored ID 的 Barrier，会先于结果发布；随后快照的 last_sequence 低于已被
// 增量推进的水位，restore 返回 false 并抛 STALE_SNAPSHOT。两者唯一的关联
// 线索是 replay_epoch，但请求时并不知道该 epoch；按 epoch 暂存事件需要跨
// 会话的全局路由，会阻塞其他已知会话，超出当前模块边界，故仅记录边界。
import assert from 'node:assert/strict'
import { test, type TestContext } from 'node:test'

import { FakeHermesGateway } from './fake-gateway.ts'
import { BridgeHarness } from './harness.ts'

async function connect(t: TestContext) {
  const gateway = new FakeHermesGateway()
  await gateway.start()
  const harness = new BridgeHarness()
  t.after(async () => {
    await harness.bridge.shutdown()
    await gateway.stop()
  })
  await harness.call('connect', { mode: 'direct', url: gateway.url })
  return { gateway, harness }
}

function snapshot() {
  return {
    session_id: 'runtime-x', stored_session_id: 'stored-x', running: true,
    authority_epoch: 1, execution_generation: 2, revision: 3, last_sequence: 5,
    replay_epoch: 'r', prompts: [], messages: [], pending: [],
  }
}

test('stored ID 恢复：快照后到达的 runtime ID 增量在结果之后发布且保留', async t => {
  const { gateway, harness } = await connect(t)
  gateway.reply = ({ method }) => (method === 'session.resume' ? snapshot() : undefined)

  const start = harness.mark()
  const result = await harness.call('gateway.request', {
    method: 'session.resume', params: { session_id: 'stored-x' },
  }) as Record<string, unknown>
  assert.equal(result.session_id, 'runtime-x')
  assert.equal(result.stored_session_id, 'stored-x')

  gateway.emitEvent({ session_id: 'runtime-x', type: 'message.delta',
    authority_epoch: 1, execution_generation: 2, seq: 6, replay_epoch: 'r',
    payload: { text: 'after snapshot' } })
  await harness.call('gateway.request', { method: 'test.echo' })

  const messages = harness.messages.slice(start)
  const resultIndex = messages.findIndex(m => m.type === 'result'
    && (m.result as Record<string, unknown> | null)?.session_id === 'runtime-x')
  const deltaIndex = messages.findIndex(m => m.type === 'event' && m.event === 'gateway.event'
    && (m.data as { type?: string })?.type === 'message.delta'
    && (m.data as { payload?: { text?: string } }).payload?.text === 'after snapshot')
  assert.ok(resultIndex >= 0 && deltaIndex > resultIndex, '增量须在快照结果之后')
})
