// 上游 Gateway Session Authority 验证探针。
// 直接加载已安装 Hermes Desktop 的 execution-authority.ts，逐场景打印 acceptExecutionEvent
// 的裁决与权威状态，作为 app/test/live/authority_test.dart 黑盒断言的行为依据。
// 运行（仓库根目录）：node tooling/authority_probe.mjs /opt/hermes-agent
// 输出快照：tooling/authority_probe_output.txt
import { readFileSync } from 'node:fs'
import { stripTypeScriptTypes } from 'node:module'
import { runInNewContext } from 'node:vm'

const root = process.argv[2] ?? '/opt/hermes-agent'
const src = readFileSync(`${root}/apps/desktop/src/lib/execution-authority.ts`, 'utf8')
const js = stripTypeScriptTypes(src).replace(/^export /gm, '')
const { acceptExecutionEvent } = runInNewContext(`${js}\n;({acceptExecutionEvent})`, {}, {
  filename: 'execution-authority.ts',
})

const frame = (payload = {}, stamp = {}) => ({ admission_id: 'a', payload, ...stamp })
const stamp = (epoch, generation) => ({ authority_epoch: epoch, execution_generation: generation })
const show = (name, accepted, state) =>
  console.log(`${name}: ${accepted}${state ? ' ' + JSON.stringify(state) : ''}`)

// 1. 带印记帧建权；旧 epoch 完成帧被拒，当前 epoch 完成帧生效。
{
  const authorities = new Map()
  show('epoch: message.start(2,1)', acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1))), authorities.get('chat'))
  show('epoch: message.complete(1,1) stale', acceptExecutionEvent(authorities, 'chat', 'message.complete', frame({ text: 'STALE' }, stamp(1, 1))), authorities.get('chat'))
  show('epoch: message.complete(2,1) current', acceptExecutionEvent(authorities, 'chat', 'message.complete', frame({ text: 'Correct' }, stamp(2, 1))), authorities.get('chat'))
}
// 2. 无印记 idle：generation 倒退被拒，同代可结算。
{
  const authorities = new Map()
  acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1)))
  show('idle: payload gen 0 < 1', acceptExecutionEvent(authorities, 'chat', 'session.info', frame({ running: false, execution_generation: 0 })), authorities.get('chat'))
  show('idle: payload gen 1 == 1', acceptExecutionEvent(authorities, 'chat', 'session.info', frame({ running: false, execution_generation: 1 })), authorities.get('chat'))
}
// 3. 带 epoch 键但无 generation 的 admission-only 帧不是生命周期帧。
{
  const authorities = new Map()
  acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1)))
  show('admission-only: epoch=null gen=1', acceptExecutionEvent(authorities, 'chat', 'session.info', { admission_id: 'a', authority_epoch: null, payload: { running: false, execution_generation: 1 } }), authorities.get('chat'))
}
// 4. 无印记的非 lifecycle 输出帧直接放行（execution-authority.ts:87-88）。
{
  const authorities = new Map()
  acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1)))
  show('output: unstamped message.delta', acceptExecutionEvent(authorities, 'chat', 'message.delta', frame({ text: 'Hello ' })), authorities.get('chat'))
}
// 5. queued 回执无印记：由 message.start 建权，旧 epoch 输出被拒、当前 epoch 放行。
{
  const authorities = new Map()
  show('queued: message.start(2,1) build', acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1))), authorities.get('chat'))
  show('queued: message.delta(1,1) stale', acceptExecutionEvent(authorities, 'chat', 'message.delta', frame({ text: 'STALE' }, stamp(1, 1))), authorities.get('chat'))
  show('queued: message.delta(2,1) current', acceptExecutionEvent(authorities, 'chat', 'message.delta', frame({ text: 'FRESH' }, stamp(2, 1))), authorities.get('chat'))
}
// 6. epoch/generation 更新后 terminal 重置，后续输出帧可跟随。
{
  const authorities = new Map()
  acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(2, 1)))
  acceptExecutionEvent(authorities, 'chat', 'message.error', frame({ message: 'boom' }, stamp(2, 1)))
  show('terminal: after message.error(2,1)', true, authorities.get('chat'))
  show('terminal: message.start(3,2) reset', acceptExecutionEvent(authorities, 'chat', 'message.start', frame({}, stamp(3, 2))), authorities.get('chat'))
  show('terminal: message.delta(3,2) follow', acceptExecutionEvent(authorities, 'chat', 'message.delta', frame({ text: 'Fresh' }, stamp(3, 2))), authorities.get('chat'))
}
