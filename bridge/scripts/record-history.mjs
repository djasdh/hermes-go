// 上游 store/transcript-tail.test.ts 的游标回填、后台刷新和历史收缩场景。
import { readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from 'esbuild'

const entry = resolve(process.argv[2], 'store/transcript-tail.ts')
const { outputFiles } = await build({ entryPoints: [entry], bundle: true, write: false,
  platform: 'node', format: 'esm', alias: { nanostores: fileURLToPath(import.meta.resolve('nanostores')) } })
const api = await import('data:text/javascript;base64,' + Buffer.from(outputFiles[0].contents).toString('base64'))
const range = (start, end) => Array.from({ length: end - start + 1 }, (_, i) => ({ rowId: start + i, serverRowSpan: 1 }))
const steps = []
for (const [op, start, last] of [['tail', 181], ['older', 61], ['refresh', 196, 315], ['refresh', 131, 250], ['release', 120]]) {
  const input = { op, start, last }
  const page = {
    messages: range(start, start + 119).map(({ rowId: id }) => ({ content: `m${id}`, id, role: 'user' })),
    pagination: { has_more: true, limit: 120, next_cursor: `cursor-${start}`, offset: 0, order: 'latest', returned: 120 },
  }
  if (op === 'tail') api.recordTranscriptTail('s1', page)
  if (op === 'older') api.recordTranscriptBackfillPage('s1', page, undefined, { usedCursor: true })
  if (op === 'refresh') {
    const refresh = api.createTranscriptTailRefresh()
    refresh.sink.capture('s1', page)
    refresh.commit(range(61, 300), range(61, last))
  }
  if (op === 'release') api.rewindTranscriptTail('s1', start)
  steps.push({ input, state: api.transcriptTailState('s1') })
}
const json = JSON.stringify(steps, null, 2) + '\n'
const file = new URL('../test/history-golden.json', import.meta.url)
if (process.argv.includes('--write')) writeFileSync(file, json)
else if (readFileSync(file, 'utf8') !== json) throw new Error('官方历史游标基线变化')
