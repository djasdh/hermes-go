#!/usr/bin/env node
// 将 Bridge、官方共享客户端和 Desktop 核心打包为 PRoot 内可运行的单个 CommonJS 文件：
//   node /opt/hermes-go/bridge/bridge.cjs
import { build } from 'esbuild'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import fs from 'node:fs'

const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(here, '..')
const outfile = path.join(root, 'dist', 'bridge.cjs')

await fs.promises.mkdir(path.dirname(outfile), { recursive: true })

const result = await build({
  entryPoints: [path.join(root, 'src', 'main.ts')],
  outfile,
  bundle: true,
  platform: 'node',
  tsconfig: path.join(root, 'tsconfig.json'),
  format: 'cjs',
  target: 'node24',
  sourcemap: false,
  legalComments: 'none',
  logLevel: 'warning',
  banner: {
    js: `/* Hermes Agent (apps/shared, apps/desktop)\n${fs.readFileSync(path.join(root, '../third_party/hermes-desktop/LICENSE'), 'utf8')}\nNano Stores\n${fs.readFileSync(path.join(root, 'node_modules/nanostores/LICENSE'), 'utf8')}*/`,
  },
})

if (result.errors.length > 0) {
  process.exitCode = 1
  process.stderr.write(`${result.errors.length} build error(s)\n`)
} else {
  const size = fs.statSync(outfile).size
  process.stderr.write(`built ${path.relative(root, outfile)} (${size} bytes)\n`)
}


