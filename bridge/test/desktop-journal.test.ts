import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { test } from 'node:test'

import { DesktopJournal } from '../src/desktop-journal.ts'
import { preparedJournal } from '../../third_party/hermes-desktop/electron/prepared-submissions.ts'

interface GoldenPreparedOperations {
  journal: string
  op: string
  key: string
  expected: unknown
  entry: unknown
}

interface GoldenCorruptVariant {
  label: string
  raw: string
}

interface GoldenFile {
  preparedSubmissions: {
    cases: Array<{
      id: string
      input: Record<string, unknown>
      output: unknown
    }>
  }
}

const golden = JSON.parse(
  fs.readFileSync(new URL('./recovery-golden.json', import.meta.url), 'utf8'),
) as GoldenFile

function withTempDir<T>(run: (dir: string) => T): T {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hgo-journal-'))

  try {
    return run(dir)
  } finally {
    fs.rmSync(dir, { recursive: true, force: true })
  }
}

async function withTempDirAsync<T>(run: (dir: string) => Promise<T>): Promise<T> {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hgo-journal-'))

  try {
    return await run(dir)
  } finally {
    fs.rmSync(dir, { recursive: true, force: true })
  }
}

function normalizeJournalNames(dir: string): string[] {
  return fs.readdirSync(dir)
    .map(name => name.replace(/\.corrupt-\d+$/, '.corrupt-<timestamp>'))
    .sort()
}

function captureWarnings<T>(run: () => T): { result: T; warnings: string[] } {
  const warnings: string[] = []
  const original = console.warn
  console.warn = (...parts) => warnings.push(parts.map(String).join(' '))

  try {
    return { result: run(), warnings }
  } finally {
    console.warn = original
  }
}

function goldenCase(id: string): { input: Record<string, unknown>; output: unknown } {
  const found = golden.preparedSubmissions.cases.find(item => item.id === id)
  assert.ok(found, `缺少恢复基线样本：${id}`)
  return { input: found.input, output: found.output }
}

test('官方 preparedJournal 满足 recovery-golden：确认重开、origin 隔离与删除', () => {
  const { input, output } = goldenCase('acknowledged-reopen-delete-origin-isolation')
  const origin = input.origin as string
  const otherOrigin = input.otherOrigin as string
  const initialUpdates = input.initialUpdates as Array<{ key: string; entry: unknown }>
  const deleteOp = input.delete as { key: string; entry: null }

  const actual = withTempDir(dir => {
    for (const { key, entry } of initialUpdates) preparedJournal(dir, origin).update(key, entry)
    const journalNamesAfterUpdate = normalizeJournalNames(dir)
    const reopenedRead = preparedJournal(dir, origin).read()
    const otherOriginRead = preparedJournal(dir, otherOrigin).read()
    preparedJournal(dir, origin).update(deleteOp.key, deleteOp.entry)
    const afterDeleteRead = preparedJournal(dir, origin).read()
    const reopenedAgainRead = preparedJournal(dir, origin).read()

    return {
      journalNamesAfterUpdate,
      reopenedRead,
      otherOriginRead,
      afterDeleteRead,
      reopenedAgainRead,
      journalNamesAfterDelete: normalizeJournalNames(dir),
    }
  })

  assert.deepEqual(actual, output)
})

test('官方 preparedJournal 满足 recovery-golden：跨重开 CAS 契约', () => {
  const { input, output } = goldenCase('compare-and-set-across-reopen')
  const origin = input.origin as string
  const operations = input.operations as GoldenPreparedOperations[]

  const actual = withTempDir(dir => {
    const journals = new Map<string, ReturnType<typeof preparedJournal>>()
    const journal = (name: string) => {
      let current = journals.get(name)
      if (!current) {
        current = preparedJournal(dir, origin)
        journals.set(name, current)
      }
      return current
    }
    const results = operations.map(operation => {
      const current = journal(operation.journal)
      if (operation.op === 'read') return current.read()
      return current.compareAndSet(operation.key, operation.expected, operation.entry)
    })

    return { results, journalNames: normalizeJournalNames(dir) }
  })

  assert.deepEqual(actual, output)
})

test('官方 preparedJournal 满足 recovery-golden：损坏日志原字节隔离并可恢复', () => {
  const { input, output } = goldenCase('corrupt-journal-quarantine')
  const origin = input.origin as string
  const initialUpdate = input.initialUpdate as { key: string; entry: unknown }
  const variants = input.corruptRawVariants as GoldenCorruptVariant[]
  const recoveryUpdate = input.recoveryUpdate as { key: string; entry: unknown }
  const expected = output as unknown[]

  const actual = variants.map(({ label, raw }) => withTempDir(dir => {
    preparedJournal(dir, origin).update(initialUpdate.key, initialUpdate.entry)
    const [file] = fs.readdirSync(dir).map(name => path.join(dir, name))
    fs.writeFileSync(file, raw)
    const { result: readResult, warnings } = captureWarnings(() => preparedJournal(dir, origin).read())
    preparedJournal(dir, origin).update(recoveryUpdate.key, recoveryUpdate.entry)
    const afterRecoveryRead = preparedJournal(dir, origin).read()
    const journalFileNames = normalizeJournalNames(dir)
    const quarantined = fs.readdirSync(dir)
      .filter(name => name.includes('.corrupt-'))
      .map(name => ({
        name: name.replace(/\.corrupt-\d+$/, '.corrupt-<timestamp>'),
        content: fs.readFileSync(path.join(dir, name), 'utf8'),
      }))
      .sort((a, b) => a.name.localeCompare(b.name))

    return { label, readResult, warnings, afterRecoveryRead, journalFileNames, quarantined }
  }))

  assert.deepEqual(actual, expected)
})

test('DesktopJournal 在发出前持久化，仅匹配官方成功回执后移除', async () => {
  await withTempDirAsync(async dir => {
    const journal = new DesktopJournal(dir, 'backend-a')
    const params = {
      profile: 'profile-a',
      session_id: 'session-a',
      submission_id: 'sub-a',
      text: 'hello Ω',
      attachments: [{ path: '/tmp/a.png', mime: 'image/png' }],
    }
    let sawPendingBeforeSend = false
    let fileExistedBeforeSend = false
    const result = await journal.submit(params, async sent => {
      sawPendingBeforeSend = (await journal.pending('profile-a', 'session-a')).length === 1
      fileExistedBeforeSend = fs.readdirSync(dir).some(name => name.endsWith('.json'))
      assert.deepEqual(sent, params)
      return { session_id: 'session-a', submission_id: 'sub-a', admission_id: 'accepted', status: 'started' }
    })

    assert.equal(sawPendingBeforeSend, true)
    assert.equal(fileExistedBeforeSend, true)
    assert.deepEqual(result, { session_id: 'session-a', submission_id: 'sub-a', admission_id: 'accepted', status: 'started' })

    const pending = await journal.pending('profile-a', 'session-a')
    assert.deepEqual(pending, [])
  })
})

test('DesktopJournal 错误与不匹配回执保持待恢复，不自动重发，显式同内容重试才发送', async () => {
  await withTempDirAsync(async dir => {
    const journal = new DesktopJournal(dir, 'backend-a')
    const params = {
      profile: 'profile-a',
      session_id: 'session-a',
      submission_id: 'sub-retry',
      text: 'retry me',
    }
    let calls = 0

    await assert.rejects(
      journal.submit(params, async () => {
        calls += 1
        throw new Error('connection closed')
      }),
      /connection closed/,
    )
    assert.equal(calls, 1)
    assert.equal((await journal.pending('profile-a', 'session-a')).length, 1)

    const mismatched = await journal.submit(params, async () => {
      calls += 1
      return { session_id: 'other-session', submission_id: 'sub-retry', status: 'started' }
    })
    assert.equal(calls, 2)
    assert.deepEqual(mismatched, { session_id: 'other-session', submission_id: 'sub-retry', status: 'started' })
    assert.equal((await journal.pending('profile-a', 'session-a')).length, 1)

    const wrongStatus = await journal.submit(params, async () => {
      calls += 1
      return { session_id: 'session-a', submission_id: 'sub-retry', status: 'weird' }
    })
    assert.equal(calls, 3)
    assert.deepEqual(wrongStatus, { session_id: 'session-a', submission_id: 'sub-retry', status: 'weird' })
    assert.equal((await journal.pending('profile-a', 'session-a')).length, 1)

    await assert.rejects(
      journal.submit({ ...params, text: 'different content' }, async () => {
        calls += 1
        return { session_id: 'session-a', submission_id: 'sub-retry', status: 'started' }
      }),
      /conflict/i,
    )
    assert.equal(calls, 3, '同 ID 不同内容必须在发送前拒绝')
    assert.equal((await journal.pending('profile-a', 'session-a'))[0]?.text, 'retry me')

    const accepted = await journal.submit(params, async () => {
      calls += 1
      return { session_id: 'session-a', submission_id: 'sub-retry', admission_id: 'accepted', status: 'unknown' }
    })
    assert.equal(calls, 4)
    assert.deepEqual(accepted, { session_id: 'session-a', submission_id: 'sub-retry', admission_id: 'accepted', status: 'unknown' })
    assert.deepEqual(await journal.pending('profile-a', 'session-a'), [])

    await assert.rejects(
      journal.submit({ ...params, text: 'reuse id with different content' }, async () => {
        calls += 1
        return { session_id: 'session-a', submission_id: 'sub-retry', status: 'started' }
      }),
      /conflict/i,
    )
    assert.equal(calls, 4)
  })
})

test('DesktopJournal 并发防重复，同 ID 不同内容拒绝且不发送', async () => {
  await withTempDirAsync(async dir => {
    const journal = new DesktopJournal(dir, 'backend-a')
    const params = {
      profile: 'profile-a',
      session_id: 'session-a',
      submission_id: 'sub-concurrent',
      text: 'one wire send',
    }
    let calls = 0
    let release!: (value: unknown) => void
    const gate = new Promise<unknown>(resolve => { release = resolve })
    const send = async () => {
      calls += 1
      return gate
    }

    const first = journal.submit(params, send)
    const same = journal.submit(params, send)
    await assert.rejects(
      journal.submit({ ...params, text: 'tampered' }, send),
      /conflict/i,
    )
    release({ session_id: 'session-a', submission_id: 'sub-concurrent', admission_id: 'accepted', status: 'queued' })
    const [resultA, resultB] = await Promise.all([first, same])

    assert.equal(calls, 1)
    assert.deepEqual(resultA, { session_id: 'session-a', submission_id: 'sub-concurrent', admission_id: 'accepted', status: 'queued' })
    assert.deepEqual(resultB, resultA)
    assert.deepEqual(await journal.pending('profile-a', 'session-a'), [])
  })
})

test('DesktopJournal 按后端、Profile、会话隔离待确认输入', async () => {
  await withTempDirAsync(async dir => {
    const backendA = new DesktopJournal(dir, 'backend-a')
    const backendB = new DesktopJournal(dir, 'backend-b')
    const sessionConflict = new Error('must stay pending')

    await assert.rejects(backendA.submit({
      profile: 'alpha', session_id: 'shared', submission_id: 'id-a', text: 'alpha text',
    }, async () => { throw sessionConflict }))
    await assert.rejects(backendA.submit({
      profile: 'beta', session_id: 'shared', submission_id: 'id-a', text: 'beta different text',
    }, async () => { throw sessionConflict }))
    await assert.rejects(backendA.submit({
      profile: 'alpha', session_id: 'other', submission_id: 'id-a', text: 'other session text',
    }, async () => { throw sessionConflict }))
    await assert.rejects(backendB.submit({
      profile: 'alpha', session_id: 'shared', submission_id: 'id-a', text: 'backend b text',
    }, async () => { throw sessionConflict }))

    assert.equal((await backendA.pending('alpha', 'shared')).length, 1)
    assert.equal((await backendA.pending('beta', 'shared'))[0]?.text, 'beta different text')
    assert.equal((await backendA.pending('alpha', 'other'))[0]?.text, 'other session text')
    assert.equal((await backendB.pending('alpha', 'shared'))[0]?.text, 'backend b text')
    assert.equal((await new DesktopJournal(dir, 'backend-c').pending('alpha', 'shared')).length, 0)
  })
})

test('DesktopJournal 不把原始认证 URL、后端地址或密钥写入日志和告警', async () => {
  await withTempDirAsync(async dir => {
    const backend = 'https://user:pass@gateway.example/api/ws?token=SECRET_BACKEND_TOKEN'
    const journal = new DesktopJournal(dir, backend)
    const secrets = [
      backend,
      'SECRET_BACKEND_TOKEN',
      'user:pass',
      'SECRET_API_KEY',
      'SECRET_AUTH_URL',
      'SECRET_PASSWORD',
    ]
    const params = {
      profile: 'profile-a',
      session_id: 'session-a',
      submission_id: 'sub-secret',
      text: 'normal text',
      api_key: 'SECRET_API_KEY',
      auth_url: 'https://gateway.example/oauth?code=SECRET_AUTH_URL',
      password: 'SECRET_PASSWORD',
    }

    await assert.rejects(journal.submit(params, async () => {
      throw new Error('send failed')
    }))

    const files = fs.readdirSync(dir)
    assert.equal(files.length, 1)
    for (const name of files) {
      for (const secret of secrets) assert.equal(name.includes(secret), false)
      const raw = fs.readFileSync(path.join(dir, name), 'utf8')
      for (const secret of secrets) assert.equal(raw.includes(secret), false)
    }

    const pending = await journal.pending('profile-a', 'session-a')
    assert.equal(pending.length, 1)
    assert.equal(pending[0]?.text, 'normal text')
    assert.equal(pending[0]?.params.api_key, '[redacted]')
    assert.equal(pending[0]?.params.auth_url, '[redacted]')
    assert.equal(pending[0]?.params.password, '[redacted]')

    // 损坏隔离告警只包含摘要文件名，不泄露后端地址或密钥。
    const [file] = files.map(name => path.join(dir, name))
    fs.writeFileSync(file, '{"broken":')
    const { result: recovered, warnings } = captureWarnings(() => preparedJournal(dir, backend).read())
    assert.deepEqual(recovered, {})
    assert.equal(warnings.length, 1)
    for (const secret of secrets) assert.equal(warnings[0]!.includes(secret), false)
  })
})
