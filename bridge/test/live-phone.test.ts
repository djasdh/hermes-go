import assert from 'node:assert/strict'
import { test } from 'node:test'
import { LivePhone, phonePolicy } from '../src/live/phone.ts'
import { OpenAIRealtimeWire } from '../src/live-openai-wire.ts'
import { DEFAULT_LIVE_SETTINGS } from '../src/live-settings.ts'
import { LiveFrames } from '../src/live/vision.ts'

const settings = { ...DEFAULT_LIVE_SETTINGS, provider: 'openai' as const, phoneControl: true, screenImages: true }
const catalog = ['phone_open', 'phone_screen', 'phone_android_shell'].map(name => ({
  name, description: name, parameters: { properties: { app: {}, url: {}, display: {} } },
}))
const image = 'data:image/jpeg;base64,YWJj'
test('连续观察在用户开启前不采集，停止后丢弃迟到的画面，重新开启只发新画面', async () => {
  const frames: string[] = []
  let count = 0
  const capture = new LiveFrames({ invoke: async () => ({ output: '', image: `frame-${++count}` }) },
    value => frames.push(value), () => assert.fail())
  assert.equal(count, 0)
  capture.start()
  capture.stop()
  capture.start()
  await new Promise(resolve => setImmediate(resolve))
  capture.stop()
  assert.deepEqual(frames, ['frame-2'])
})
const screenshot = { ok: true, value: { _multimodal: true, text_summary: 's1', content: [{ type: 'image_url', image_url: { url: image } }] } }

test('Live 直控白名单与屏幕图像独立授权，忙碌、非法参数和通话结束均不触达设备', async () => {
  const policy = phonePolicy({ ...settings, screenImages: false }, catalog)
  assert.deepEqual(policy.tools.map(t => t.name), ['hermes_delegate', 'phone_open', 'phone_screen'])
  assert.equal(policy.images, false)
  const readOnly = phonePolicy({ ...settings, phoneControl: false }, catalog)
  assert.deepEqual(readOnly.tools.map(t => t.name), ['hermes_delegate', 'phone_screen'])
  assert.deepEqual(phonePolicy({ ...settings, voiceOnly: true }, catalog).tools, [])
  let free = false
  let calls = 0
  const phone = new LivePhone('s', policy, () => free, {
    execute: async () => { calls++; return { ok: true, value: '完成' } }, close() {},
  })
  await phone.invoke('phone_open', { app: '微信' })
  free = true
  await phone.invoke('phone_open', { url: 'https://example.com' })
  await phone.invoke('phone_screen', { mode: 'image' })
  await phone.invoke('phone_android_shell', {})
  assert.equal(calls, 0)
  assert.equal((await phone.invoke('phone_open', { app: '微信' })).output, '完成')
  phone.close()
  await phone.invoke('phone_open', { app: '微信' })
  assert.equal(calls, 1)
})

test('重复函数事件只执行一次，截图独立输入模型，不进入委派或文字结果', async () => {
  const policy = phonePolicy(settings, catalog)
  const sent: any[] = []
  let calls = 0
  const phone = new LivePhone('session', policy, () => true, {
    execute: async (session, _, name, args) => {
      assert.equal(session, 'session')
      assert.equal(name, 'phone_screen')
      assert.deepEqual(args, { mode: 'image' })
      calls++
      return screenshot
    }, close() {},
  })
  const wire = new OpenAIRealtimeWire(frame => sent.push(JSON.parse(frame)), () => assert.fail('不应委派'), { phone, policy })
  const item = { type: 'function_call', name: 'phone_screen', call_id: 'c1', arguments: '{"mode":"image"}' }
  wire.inbound(JSON.stringify({ ...item, type: 'response.function_call_arguments.done' }))
  wire.inbound(JSON.stringify({ type: 'response.done', response: { output: [item] } }))
  await new Promise(resolve => setImmediate(resolve))
  phone.close()
  assert.equal(calls, 1)
  assert.deepEqual(sent[0].item, { type: 'function_call_output', call_id: 'c1', output: 's1' })
  assert.deepEqual(sent[1].item.content, [{ type: 'input_image', image_url: image }])
  assert.equal(sent[2].type, 'response.create')
})
