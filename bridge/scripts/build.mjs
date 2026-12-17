#!/usr/bin/env node
// 将 Bridge、官方共享客户端和 Desktop 核心打包为 PRoot 内可运行的单个 CommonJS 文件：
//   node /opt/hermes-go/bridge/bridge.cjs
import { build } from 'esbuild'
import { fileURLToPath } from 'node:url'
import crypto from 'node:crypto'
import path from 'node:path'
import fs from 'node:fs'

const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(here, '..')
const outfile = path.join(root, 'dist', 'bridge.cjs')
const metaFile = path.join(root, 'dist', 'bridge.meta.json')

const nodeMajor = Number(process.versions.node.split('.')[0])
if (!Number.isFinite(nodeMajor) || nodeMajor < 24) {
  process.stderr.write(
    `bridge build requires Node.js >= 24 (running ${process.versions.node})\n`,
  )
  process.exit(1)
}

// 与 Python 的 bridge_source_digest 保持一致：按相对路径排序，每项为路径、NUL、内容、NUL。
function bridgeSourceDigest() {
  const files = []
  const walk = (directory, prefix) => {
    const entries = fs.readdirSync(directory, { withFileTypes: true })
    for (const entry of entries) {
      const absolute = path.join(directory, entry.name)
      const relative = `${prefix}/${entry.name}`
      if (entry.isDirectory()) walk(absolute, relative)
      else if (entry.isFile()) files.push({ relative, absolute })
    }
  }
  for (const relative of ['package.json', 'package-lock.json', 'runtime.json', 'tsconfig.json', 'scripts/build.mjs']) {
    files.push({ relative, absolute: path.join(root, relative) })
  }
  for (const relative of ['src', '../third_party/hermes-shared', '../third_party/hermes-desktop']) {
    walk(path.join(root, relative), relative)
  }
  files.sort((left, right) => (left.relative < right.relative ? -1 : left.relative > right.relative ? 1 : 0))
  const digest = crypto.createHash('sha256')
  for (const file of files) {
    digest.update(file.relative, 'utf8')
    digest.update(Buffer.from([0]))
    digest.update(fs.readFileSync(file.absolute))
    digest.update(Buffer.from([0]))
  }
  return digest.digest('hex')
}

await fs.promises.mkdir(path.dirname(outfile), { recursive: true })
// Remove any previous proof before building so a failed build can never leave
// a sidecar that makes the old bundle look current.
fs.rmSync(metaFile, { force: true })

const result = await build({
  absWorkingDir: root,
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
  const bundle = fs.readFileSync(outfile)
  const meta = {
    schema: 1,
    entry: 'src/main.ts',
    output: 'bridge.cjs',
    sourceSha256: bridgeSourceDigest(),
    outputSha256: crypto.createHash('sha256').update(bundle).digest('hex'),
    size: bundle.length,
  }
  fs.writeFileSync(metaFile, `${JSON.stringify(meta, null, 2)}\n`, 'utf8')
  process.stderr.write(`built ${path.relative(root, outfile)} (${meta.size} bytes)\n`)
}
