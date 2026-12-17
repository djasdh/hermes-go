#!/usr/bin/env node
// 从锁定的 Hermes Desktop 446e305fe5508432c6980f06e43d92dab74d0ba0 提取实时语音
// Hook（use-voice-live-conversation.ts）及其专用纯逻辑模块。
// 用法：node bridge/scripts/extract-live-hook.mjs /绝对路径/apps/desktop
//
// 只校验原始 SHA-256 后写入 third_party/hermes-desktop/src/（保留上游目录结构）；
// 正文保持原样，仅把模块说明符改写为可直接被 Node/tsx 加载的相对 .ts 路径。
// 未提取的界面/React/通知依赖统一注入 live-hook-host.ts；官方声明的
// speech-text、voice-live、voice-live-wire/commentary/utterance-hold/voice-talk-over
// 由项目其他模块提供，本脚本不写入或修改它们。
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'

const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const targetRoot = path.join(repoRoot, 'third_party/hermes-desktop')
const srcOutRoot = path.join(targetRoot, 'src')
const shimRel = 'app/chat/composer/hooks/live-hook-host.ts'
const helperRel = 'lib/live-hook-helpers.ts'
const enginesRel = 'lib/voice-live-engines.ts'

const FILES = {
  'lib/voice-live-floor.ts': 'c1cb01dac51bdcf64bf45ffe8f401dd0ed1307849afa97fa0df0ac7a48ccc6ec',
  'lib/voice-live-reply.ts': 'a9522e1e28a02a61bc7cb8cce8ea38d6e5376eb27fe60e16ebdca9927d541e4d',
  'lib/voice-progress.ts': '7503099c27e6a5ac99a10e6926ad29271fa006be91d64ec7f7ef303f159a86b2',
  'lib/voice-stop-word.ts': 'a7e89f392555e09db6394766acf4b2e5f3658371d6a624d244b666fc225a3e2a',
  'lib/voice-reply-length.ts': '8e76e4dbb5dc811d54d3a9d173524b35d3881f80ad46eb8be71147dfea2d8229',
  'lib/voice-live-promise.ts': '913538d480e68d7f679d79f8dc6333a65a10d8da2262c50332a5ced492cf85a7',
  'app/chat/composer/hooks/live-voice-asked-card.ts': '694fc4e18538238d65d206b0a1c7c62b0e7494278dfe21176815634d4441925a',
  'app/chat/composer/hooks/live-voice-captions.ts': 'f4a00ab94bc34a71e6d5146ae12394f83907ecef8602196f483585c447071b4f',
  'app/chat/composer/hooks/live-voice-corrections.ts': '856f55e673a9300733b40e31bde77ffcecdfab6eba984264e6b4a2ed56a4017c',
  'app/chat/composer/hooks/live-voice-finished-note.ts': '0839e852e5626a70342667d3e017e77ffd2c6b759a47f9146b1fe84ae9673172',
  'app/chat/composer/hooks/live-voice-prompt.ts': '8a2a184ad5f0212ebe5e5a51de0ab0dde1ec30683c79685609f647837eb88ded',
  'app/chat/composer/hooks/use-voice-live-conversation.ts':
    '75ec0fca5b59f6b8a9105b5b9d4fdbb00da92aa104cc35b81dfee043d458666b'
}

const MIC_RECORDER_REL = 'app/chat/composer/hooks/use-mic-recorder.ts'
const MIC_RECORDER_SHA = '0a384fbce27db9367b005fbb1f35a86a1857a99afc590e20aea20035d81b7c74'

const ENGINES_UPSTREAM_REL = 'lib/voice-live-engines.ts'
const ENGINES_UPSTREAM_SHA = 'd982fc9f96daf0117590381d506f16312258a388e67f14183f5f4755daa9da1d'

// 其他责任人维护的官方模块：只引用，不写入。
const PROVIDED_TARGETS = new Set([
  'lib/speech-text.ts',
  'lib/voice-live.ts',
  'lib/voice-live-wire.ts',
  'lib/voice-live-commentary.ts',
  'lib/voice-live-utterance-hold.ts',
  'lib/voice-talk-over.ts'
])

const args = process.argv.slice(2)
if (args.length !== 1) {
  throw new Error('用法：node bridge/scripts/extract-live-hook.mjs <绝对路径 apps/desktop>')
}
if (!path.isAbsolute(args[0])) throw new Error('apps/desktop 路径必须是绝对路径')
const desktopRoot = path.resolve(args[0])
const upstreamRoot = path.join(desktopRoot, 'src')
if (!existsSync(upstreamRoot) || !statSync(upstreamRoot).isDirectory()) {
  throw new Error(`找不到上游源码目录：${upstreamRoot}`)
}

const listed = new Set(Object.keys(FILES))
const generatedTargets = new Set([enginesRel])

function outputPath(rel) {
  return path.join(srcOutRoot, rel)
}

function relativeTo(outRel, targetAbs) {
  let rel = path.relative(path.dirname(outputPath(outRel)), targetAbs).split(path.sep).join('/')
  if (!rel.startsWith('.')) rel = './' + rel
  return rel
}

function shimSpecifier(outRel) {
  return relativeTo(outRel, outputPath(shimRel))
}

function targetSpecifier(outRel, targetOutRel) {
  return relativeTo(outRel, outputPath(targetOutRel))
}

function resolveUpstreamRelative(fromRel, spec) {
  const base = path.posix.normalize(path.posix.join(path.posix.dirname(fromRel), spec))

  if (base === 'app/chat/composer/scope' || base === 'app/chat/composer/hooks/live-mic-feed') {
    return '@shim'
  }
  if (base === 'app/chat/composer/hooks/use-mic-recorder') {
    return '@helper'
  }

  for (const candidate of [base, base + '.ts', base + '.tsx', base + '/index.ts', base + '/index.tsx']) {
    if (listed.has(candidate)) return candidate
  }
  for (const candidate of [base + '.ts', base + '.tsx']) {
    if (PROVIDED_TARGETS.has(candidate) || generatedTargets.has(candidate)) {
      return '@provided:' + candidate
    }
  }

  return null
}

function rewriteSpecifier(outRel, spec) {
  if (spec === 'nanostores') return spec
  if (spec === 'react') return shimSpecifier(outRel)

  if (spec.startsWith('@/')) {
    const base = spec.slice(2).replace(/\.(ts|tsx)$/, '')
    for (const candidate of [base + '.ts', base + '.tsx', base + '/index.ts', base + '/index.tsx']) {
      if (listed.has(candidate) || generatedTargets.has(candidate)) {
        return targetSpecifier(outRel, candidate)
      }
      if (PROVIDED_TARGETS.has(candidate)) {
        return targetSpecifier(outRel, candidate)
      }
    }
    return shimSpecifier(outRel)
  }

  if (!spec.startsWith('.')) return shimSpecifier(outRel)

  const resolved = resolveUpstreamRelative(outRel, spec)
  if (resolved === '@shim') return shimSpecifier(outRel)
  if (resolved === '@helper') return targetSpecifier(outRel, helperRel)
  if (resolved?.startsWith('@provided:')) return targetSpecifier(outRel, resolved.slice('@provided:'.length))
  if (resolved) return targetSpecifier(outRel, resolved)
  return shimSpecifier(outRel)
}

function transform(outRel, text) {
  // 无界面 Node 宿主不安装全局 window：仅把官方业务里的计时器别名还原为 Node 全局计时器。
  const transformed = text
    .replace(/\bwindow\.(setTimeout|clearTimeout|setInterval|clearInterval)\b/g, '$1')
    .replace(
      /((?:\bfrom|\bimport)\s*)(['"])([^'"]+)\2/g,
      (match, lead, quote, spec) => `${lead}${quote}${rewriteSpecifier(outRel, spec)}${quote}`
    )
  return `// @ts-nocheck\n${transformed}`
}

function verifiedSource(rel, expected) {
  const upstream = path.join(upstreamRoot, rel)
  if (!existsSync(upstream)) throw new Error(`上游文件缺失：${rel}`)
  const raw = readFileSync(upstream)
  const digest = createHash('sha256').update(raw).digest('hex')
  if (digest !== expected) {
    throw new Error(`SHA-256 不一致：${rel}\n期望 ${expected}\n实际 ${digest}`)
  }
  return { raw, source: raw.toString('utf8') }
}

for (const [rel, expected] of Object.entries(FILES)) {
  const { source } = verifiedSource(rel, expected)
  const out = outputPath(rel)
  mkdirSync(path.dirname(out), { recursive: true })
  writeFileSync(out, transform(rel, source))
}

// 从官方 use-mic-recorder.ts 确定性提取 micError 及所用纯函数，避免引入录音器本体。
{
  const { source } = verifiedSource(MIC_RECORDER_REL, MIC_RECORDER_SHA)
  const tree = ts.createSourceFile(MIC_RECORDER_REL, source, ts.ScriptTarget.Latest)
  const wanted = ['MicRecorderErrorCopy', 'unsupportedMicrophone', 'micError']
  const parts = [
    '// @ts-nocheck',
    `// MIT · apps/desktop/src/${MIC_RECORDER_REL} · SHA-256 ${MIC_RECORDER_SHA}`,
    'const hostHas = (_capability: string): boolean => false'
  ]

  for (const name of wanted) {
    const decl = tree.statements.find(node => {
      if (ts.isFunctionDeclaration(node) || ts.isInterfaceDeclaration(node)) {
        return node.name?.getText(tree) === name
      }
      if (ts.isTypeAliasDeclaration(node) || ts.isClassDeclaration(node) || ts.isEnumDeclaration(node)) {
        return node.name?.getText(tree) === name
      }
      if (ts.isVariableStatement(node)) {
        return node.declarationList.declarations.some(declaration => declaration.name.getText(tree) === name)
      }
      return false
    })

    if (!decl) throw new Error(`找不到声明：${MIC_RECORDER_REL} ${name}`)
    parts.push(decl.getText(tree))
  }

  const out = outputPath(helperRel)
  mkdirSync(path.dirname(out), { recursive: true })
  writeFileSync(out, parts.join('\n\n') + '\n')
}

// 官方 engines 表在无界面宿主只保留 GPT-Live 一行，指向其他模块提供的官方 VoiceLiveSession。
{
  verifiedSource(ENGINES_UPSTREAM_REL, ENGINES_UPSTREAM_SHA)
  const out = outputPath(enginesRel)
  mkdirSync(path.dirname(out), { recursive: true })
  writeFileSync(
    out,
    `// @ts-nocheck
// MIT · apps/desktop/src/${ENGINES_UPSTREAM_REL} · SHA-256 ${ENGINES_UPSTREAM_SHA}
// 无界面宿主仅挂载 GPT-Live：LIVE_ENGINES 只指向官方 VoiceLiveSession（其余引擎不提取）。
import { VoiceLiveSession } from './voice-live.ts'
import { bindLiveHandlers } from '${relativeTo(enginesRel, outputPath(shimRel))}'

export const LIVE_ENGINES = {
  'gpt-live': {
    create: (handlers, owner) => new VoiceLiveSession(bindLiveHandlers(handlers), owner)
  }
}
`
  )
}

console.log(`已提取 ${Object.keys(FILES).length} 个官方实时语音模块、录音错误辅助函数及 GPT-Live engines 适配至 third_party/hermes-desktop/src/`)
