import assert from 'node:assert/strict'
import { mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { test } from 'node:test'

import { HermesBridge } from '../src/bridge.ts'
import { LiveSettingsStore } from '../src/live-settings.ts'

function tempDirectory(t: { after(fn: () => void): void }): string {
  const dir = mkdtempSync(path.join(tmpdir(), 'live-settings-test-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  return dir
}

async function bridgeCall(directory: string, id: string, method: string, params: unknown) {
  const output: Array<Record<string, any>> = []
  const host = new HermesBridge({
    dataDirectory: directory,
    write: message => output.push(message as Record<string, any>),
    log: () => {},
  })
  await host.handleLine(JSON.stringify({ type: 'call', id, method, params }))
  await host.shutdown()
  return output.find(message => message.id === id)
}

test('Live 设置：默认 Gateway；密钥只写私有文件且不回传', t => {
  const dir = tempDirectory(t)
  const store = new LiveSettingsStore(dir)
  const initial = store.get()
  assert.deepEqual(initial, {
    provider: 'gateway', baseUrl: 'https://api.openai.com/v1', model: 'gpt-realtime', voice: 'marin', hasApiKey: false,
  })
  assert.equal(JSON.stringify(initial).includes('apiKey'), false)

  const saved = store.set({
    provider: 'openai', baseUrl: 'https://gateway.example.test/v1/', model: ' omni-realtime ', voice: 'alloy',
    apiKey: '  sk-test-secret  ',
  })
  assert.deepEqual(saved, {
    provider: 'openai', baseUrl: 'https://gateway.example.test/v1', model: 'omni-realtime', voice: 'alloy', hasApiKey: true,
  })
  assert.equal(JSON.stringify(saved).includes('sk-test'), false)
  assert.equal(store.runtime().apiKey, 'sk-test-secret')
  const file = path.join(dir, 'live-settings.json')
  assert.equal(JSON.parse(readFileSync(file, 'utf8')).apiKey, 'sk-test-secret')
  if (process.platform !== 'win32') assert.equal(statSync(file).mode & 0o777, 0o600)
})

test('Live 设置：改地址清除旧密钥，显式空串清除，禁用明文远程 HTTP', t => {
  const store = new LiveSettingsStore(tempDirectory(t))
  store.set({ provider: 'openai', baseUrl: 'https://a.example.test/v1', apiKey: 'key-a' })
  assert.equal(store.set({ baseUrl: 'https://b.example.test/v1' }).hasApiKey, false)
  assert.equal(store.runtime().apiKey, '')
  store.set({ baseUrl: 'https://b.example.test/v1', apiKey: 'key-b' })
  assert.equal(store.set({ baseUrl: 'https://b.example.test/v1/' }).hasApiKey, true)
  assert.equal(store.set({ apiKey: '' }).hasApiKey, false)

  const loops = store.set({ baseUrl: 'http://127.0.0.1:8787/openai/v1/' })
  assert.equal(loops.baseUrl, 'http://127.0.0.1:8787/openai/v1')
  assert.equal(store.set({ baseUrl: 'http://localhost:8787/v1' }).baseUrl, 'http://localhost:8787/v1')
  assert.equal(store.set({ baseUrl: 'http://[::1]:8787/v1' }).baseUrl, 'http://[::1]:8787/v1')

  for (const baseUrl of [
    'http://remote.example.test/v1', 'ftp://example.test/v1', 'https://user:pass@example.test/v1',
    'https://example.test/v1?key=x', 'https://example.test/v1#x', 'not-a-url', 'https://x.test/a\nb',
  ]) {
    assert.throws(() => store.set({ baseUrl }), /baseUrl|地址|HTTP/)
  }
  assert.throws(() => store.set({ provider: 'other' }), /provider/)
  assert.throws(() => store.set({ model: 'bad\nmodel' }), /model/)
  assert.throws(() => store.set({ voice: '   ' }), /voice/)
  assert.throws(() => store.set({ apiKey: 'bad\r\nkey' }), /apiKey/)
  assert.throws(() => store.set({ apiKey: 123 }), /apiKey/)
  assert.equal(store.get().provider, 'openai')
})

test('Live 设置：损坏文件回退 Gateway 且不保留密钥', t => {
  const dir = tempDirectory(t)
  const store = new LiveSettingsStore(dir)
  store.set({ provider: 'openai', apiKey: 'secret' })
  writeFileSync(path.join(dir, 'live-settings.json'), '{broken')
  const view = store.get()
  assert.equal(view.provider, 'gateway')
  assert.equal(view.hasApiKey, false)
  assert.equal(store.runtime().apiKey, '')
})

test('Live 设置：Bridge 方法未连接 Desktop 也可用且结果不含密钥', async t => {
  const dir = tempDirectory(t)
  const saved = await bridgeCall(dir, 'set', 'desktop.live.settings.set', {
    provider: 'openai', baseUrl: 'https://example.test/v1', apiKey: 'sk-never-log',
  })
  assert.equal(saved?.type, 'result')
  assert.equal(saved?.result.hasApiKey, true)
  assert.equal(JSON.stringify(saved).includes('sk-never-log'), false)
  assert.equal(JSON.stringify(saved).includes('apiKey'), false)

  const loaded = await bridgeCall(dir, 'get', 'desktop.live.settings.get', {})
  assert.equal(loaded?.type, 'result')
  assert.deepEqual(loaded?.result, saved?.result)
  const invalid = await bridgeCall(dir, 'bad', 'desktop.live.settings.set', { provider: 'unknown' })
  assert.equal(invalid?.type, 'error')
  assert.equal(invalid?.error.code, 'INVALID_PARAMS')
})
