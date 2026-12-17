// 从锁定的官方 MIT 源码提取完整声明，避免携带 Electron 窗口、IPC 和浏览器存储。
import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import ts from 'typescript'

const root = process.argv[2]
if (!root) throw new Error('用法：node scripts/extract-journal.mjs <apps/desktop>')

function extract(file, sha, names, imports) {
  const src = readFileSync(join(root, file), 'utf8')
  if (createHash('sha256').update(src).digest('hex') !== sha) throw new Error(`上游摘要不匹配：${file}`)
  const tree = ts.createSourceFile(file, src, ts.ScriptTarget.Latest)
  const blocks = names.map(name => {
    const declaration = tree.statements.find(node => name === (ts.isVariableStatement(node)
      ? node.declarationList.declarations[0].name.getText(tree) : node.name?.getText(tree)))
    if (!declaration) throw new Error(`缺少声明：${name}`)
    return declaration.getText(tree)
  })
  const header = `// @ts-nocheck\n// MIT · apps/desktop/${file} · SHA-256 ${sha}`
  writeFileSync(new URL(`../../third_party/hermes-desktop/${file}`, import.meta.url),
    [header, imports, ...blocks].filter(Boolean).join('\n\n') + '\n')
}

extract('electron/hardening.ts', '3865f47ff59652ca5cdaca521d28ae6bed21e6ba3fa7d4101e872b7eb717f7e4',
  ['SECRET_FILE_MODE', 'SecretFileFs', 'SecretFileOptions', 'tightenSecretFileMode', 'writeSecretFileAtomic'],
  "import fs from 'node:fs'\nexport { writeSecretFileAtomic }")
extract('electron/prepared-submissions.ts', 'a819ffa4be4d706b44a97155dd37ea5be82d0989166e7c02267f6063e6ea8e66',
  ['preparedJournal'], `import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { writeSecretFileAtomic } from './hardening.ts'`)
extract('src/app/session/hooks/use-prompt-actions/prepared-submissions.ts',
  '5dbd6e760e7d64af0d11e245ceef20023a840942b3fa9e45c8f43412689587b5', ['preparedSubmissionKey'])
