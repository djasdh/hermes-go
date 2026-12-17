// 确定性提取锁定版 Hermes Desktop 会话状态缓存与恢复判定模块。
// 上游：NousResearch/hermes-agent @ 446e305fe5508432c6980f06e43d92dab74d0ba0（MIT）。
// 只读取参数指定的 apps/desktop 目录，原始字节 SHA-256 校验通过后才写入目标文件。
//
// 运行：node bridge/scripts/extract-state.mjs <apps/desktop 绝对路径>
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const FILES = [
  {
    source: 'src/app/session/session-state-cache.ts',
    target: 'src/app/session/session-state-cache.ts',
    sha256: 'a6d88b97e5b23c1f11587ca360ab2ca9614714c4bbbfb92e3699d1ce036a5c77',
    // 该文件只导入上游 `../types` 的类型；未提取 types 时仅用类型擦除指令关闭 TS 检查。
    prefix: '// @ts-nocheck\n',
  },
  {
    source: 'src/app/session/hooks/use-session-actions/resume-verdicts.ts',
    target: 'src/app/session/hooks/use-session-actions/resume-verdicts.ts',
    sha256: 'ebfa370688c6ecf7c0b3cf4510eddf743f77ab8ccc636f9c5df1d4ab47beb69b',
    prefix: '',
  },
]

const desktopArg = process.argv[2]
if (!desktopArg || !path.isAbsolute(desktopArg)) {
  throw new Error('参数：上游 apps/desktop 的绝对路径')
}
if (process.argv.length > 3) {
  throw new Error('只接受一个参数：上游 apps/desktop 的绝对路径')
}

const desktopRoot = path.resolve(desktopArg)
const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..')
const targetRoot = path.join(repoRoot, 'third_party', 'hermes-desktop')

for (const file of FILES) {
  const sourcePath = path.join(desktopRoot, file.source)
  if (!fs.existsSync(sourcePath)) {
    throw new Error(`缺少上游文件：${sourcePath}`)
  }
  const raw = fs.readFileSync(sourcePath)
  const digest = createHash('sha256').update(raw).digest('hex')
  if (digest !== file.sha256) {
    throw new Error(
      `${file.source} 原始 SHA-256 不一致（期望 ${file.sha256}，实际 ${digest}；上游提交 ${UPSTREAM_COMMIT}）`,
    )
  }
}

for (const file of FILES) {
  const raw = fs.readFileSync(path.join(desktopRoot, file.source))
  const output = Buffer.concat([Buffer.from(file.prefix, 'utf8'), raw])
  const targetPath = path.join(targetRoot, file.target)
  fs.mkdirSync(path.dirname(targetPath), { recursive: true })
  fs.writeFileSync(targetPath, output)
}

process.stderr.write(`extracted ${FILES.length} Desktop state files from ${UPSTREAM_COMMIT}\n`)
