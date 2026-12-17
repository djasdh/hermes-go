#!/usr/bin/env node
// 从锁定的 Hermes Desktop 446e305fe5508432c6980f06e43d92dab74d0ba0 提取流式事件处理所需的官方模块。
// 用法：node bridge/scripts/extract-stream.mjs /绝对路径/apps/desktop
//
// 只校验原始 SHA-256 后写入 third_party/hermes-desktop/src/（保留上游目录结构）；
// 正文保持原样，仅将模块说明符改写为可被 Node/tsx 直接加载的相对 .ts 路径，
// 未提取的界面/Store 依赖统一注入到 stream-host.ts。
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'

const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const targetRoot = path.join(repoRoot, 'third_party/hermes-desktop')
const srcOutRoot = path.join(targetRoot, 'src')
const shimRel = 'app/session/hooks/use-message-stream/stream-host.ts'
const headlessRel = 'app/session/hooks/use-message-stream/headless-gateway.ts'

const FILES = {
  'components/assistant-ui/reference-kinds.ts': '44344e9323adc158532f38d468a5aa4023774ea5c70f39ebc1b5c6036b0e4d20',
  'lib/embedded-images.ts': '66b2d804e821c807170b74a0f6a7d9a400c7e6ca10a818b39e4304e240eb511d',
  'lib/media-attachments.ts': 'b47919a40083a306a1c287026e1e44b9c15c8dff5814d02cbfd0577ad097a8ba',
  'lib/provider-setup-errors.ts': '4062967a9b4182cb9a0e0c11b7b58a92da2b28247334ee25e7820021d5796682',
  'lib/chat-messages/parts.ts': 'd8fe849ceca2b3b36b92a026d99d6d9e87eeba6f507628e581472d6504c774b7',
  'lib/chat-messages/tool-parts.ts': '72d4c0dee59c6bbf0b50b1fb68e5a3d0743b7567c5a56b785cb6cc43e5b71140',
  'lib/chat-messages/text-coerce.ts': '2950e8b2d523d8335b396d88c9dca3e5d773af97d1e9787cb348a1b10f416b89',
  'lib/chat-messages/types.ts': 'cf70c9c59b2212c8a0f30902162070d3c0441d411a16cbf47b306eae609945c9',
  'lib/chat-messages/index.ts': '046b35ea7b6d291424bd873de1efa4bb36bfa570a5dc8156d258af14ab62fae6',
  'lib/chat-messages/hydration.ts': '1931d360fe6c9aceb0035c3ba46eb54990247319db2c0988360c9b729b5161d8',
  'lib/chat-messages/attachment-turn.ts': 'd2aa6dce9ad62786403232ccf974de3bf318512a84cbabbb32cf66d7810fe6fe',
  'lib/chat-messages/error-cards.ts': 'ae4b624f5db65e032404801bf8f5bd5b0e55cb5bf622740e04ce0219766643b0',
  'lib/chat-messages/plugin-card.ts': '88786197883719d52ef62c7e92a0f2c0b61672e215900025469bfc36816bd87c',
  'lib/chat-messages/reconciliation.ts': 'e79135051d0964b9d020de77a5dd3e898cfe45d2f5e240f4a92adc7496220b79',
  'lib/chat-messages/stored-ids.ts': '5ddb6f7c57767a87829b2b2174f40b821a2a77f0971f8918de4c3b8478fad734',
  'lib/chat-messages/coverage.ts': '4972ffa43c0308dd61f5c9191d1090f459dc576c82b91ea2eaebe5b67de84852',
  'lib/chat-runtime.ts': 'eff51e78107e2321abfd3c945d7d1dd3415945febe18951f9c1402e270448503',
  'lib/media.ts': '15b9a9550eed25defcf0476e9a27c0dec08514ca8deabcd41c9592f77f0636c2',
  'lib/tool-media-renderers.ts': 'fd100e8fa91174d54ecc452613f8929ca2361c0fc3d0ecfa526ef3dab101fb39',
  'lib/text.ts': 'd5d7ed877f1e1c862978bfe9d6e22423d1c892927bf5932c1ade6bdfc10a7680',
  'lib/todos.ts': 'b95cf48d420f5ac78572248a0197d445b8cfeb2c01045eba9d154f37ef83590b',
  'lib/tool-render-class.ts': 'b0885e69bd4700b90b66a624ea9656c04f4e0daa26cfa9d76b130607a22dadf7',
  'lib/speech-text.ts': 'b3c43a7613374c0330452ad7b8821999f3a938828a5d7b146b334fc0a89a0b10',
  'lib/connector-tools.ts': '8a49737e8d44642fb414998d9c06da0992b367f596716b7f1434e6912b36e058',
  'lib/error-surface.ts': 'da2d27ea8f1be8b0fe576c6e2f4e2f1c8a69216be711546ee22a50e13ffa4cae',
  'lib/model-status-label.ts': 'b01b3c32ef89fdb08bdf92f77bd0b401c7220a79913b110d99ff3b512c34a05c',
  'lib/generated-images.ts': '3a1d01a5f21fba15a1e1167f42556d6c20398032721f1b392bb0ff360a90d57c',
  'lib/personalities.ts': '0db72ba835fd3aeee989eee924265bffb9df3467cff4a607a63d8ad1804fae60',
  'lib/turn-done-notification-body.ts': '5a15659ed7abbb526559f52d54d7a4dcceb64294051c1d662bf59c839b768bbe',
  'lib/stream-work-clock.ts': '485dec140ef9b0742acf9a5fb065c542ac096b8b0ad7f3f66d87a2d36c357194',
  'lib/lru-cache.ts': 'fcc14eed8f3d96ca0f347510678cde2b6040e2cabfead1f770b486c51c426b51',
  'app/session/hooks/use-session-actions/pending-turn-identity.ts': 'f66d02cdbb670e8d35265928644d250cda4e556a1d738d9f478df1b4ea3a1d0f',
  'app/session/hooks/use-message-stream/collapse-duplicate-final.ts': '49f6b487e7a1c333f6cb852fb0ab5e7993d4ca5d843f90d33ba2a999e46b4cfd',
  'app/session/hooks/use-message-stream/completion-terminal-state.ts': '9b58986c4743f7a8c2138b56460f637ca7a5e3df0ab273bd7733f4776c498c13',
  'app/session/hooks/use-message-stream/interrupted-reply.ts': 'ab35bf66a08f309f1419cf32e2062f5a0e4b4a48b213afa2877a5c0ac5b5615c',
  'app/session/hooks/use-message-stream/receipt-user-rows.ts': 'e859408647d869b4b774b804b56e05444f63197e78ed9d8f574b5a7c9d75d99e',
  'app/session/hooks/use-message-stream/response-parts.ts': '9bf06843facfb6e0cec9ddb061c593b54d3f3ed309497a691d7e9649061754d8',
  'app/session/hooks/use-message-stream/utils.ts': 'f837e572f5c4f669635cd54a3d2df6e56f0e5d578280f271908bacb9a90a147a',
  'app/session/hooks/use-message-stream/index.ts': '74d68a44b4058aa6a0d3a67b244d7b0e9591b43a98696031253f1ce746a98b47',
  'app/session/hooks/use-message-stream/gateway-event/turn-end-report.ts': 'f9fd37f2acb364e555747bc4a4ae7dfb0489d7458915df5f9784e5c31074451e',
  'app/session/hooks/use-message-stream/gateway-event/types.ts': '9937dca551ddaf1f763105f38aa92920a9aef04a8876b8ac2de3f946c0bbf544',
  'app/session/hooks/use-message-stream/gateway-event/message-stream.ts': '098dbd28f03ec418b2a4747ac6f8a0799d969c699e7ef1abe2dbf8f8f379568d',
  'app/session/hooks/use-message-stream/gateway-event/session-info.ts': '057158631614a3b04d9a37c87f2b059b248702f5283ec6cf0677ce5538b3451a',
  'app/session/hooks/use-message-stream/gateway-event/tools.ts': 'bf020f6f9b529cd2236519f94febf222fb2ec58f80c047d493de5fa9072cdd7f',
  'app/session/hooks/use-message-stream/gateway-event/status.ts': 'ebd152ed3c56a08f494b6c8f59533543cb4feba91aa06f3da6be13409d185c8a',
  'store/tool-progress.ts': '7a1ea431dc1b115c16d1b1440d1eb1279db1e1cdd63711b0a417da8c46fcdbf6',
  'store/provider-wait.ts': 'aae74517f440f5a9ee0be3d5c31183f778132b7d7ae8d4b5f71a587a3af9e217',
  'store/tool-drafting.ts': '8efba938e2c13848565d01e20d0bd5fba601fc7055becddc3c2f82f59fb22971',
  'store/subagents.ts': '90bd70ec31fbbf27961cd44082d7a47f591d52dd3e26f5dc1911b368471f7142',
  'store/compaction.ts': 'c40843ebcff04f39ab7c0fbe6139506285e29d70405e974e8806adc5a7b3056a',
}

const args = process.argv.slice(2)
if (args.length !== 1) {
  throw new Error('用法：node bridge/scripts/extract-stream.mjs <绝对路径 apps/desktop>')
}
if (!path.isAbsolute(args[0])) throw new Error('apps/desktop 路径必须是绝对路径')
const desktopRoot = path.resolve(args[0])
const upstreamRoot = path.join(desktopRoot, 'src')
if (!existsSync(upstreamRoot) || !statSync(upstreamRoot).isDirectory()) {
  throw new Error(`找不到上游源码目录：${upstreamRoot}`)
}

// store/ 下的业务状态模块统一经 stream-host 按 state 作用域包装调用：
// 提取的调用方仍从 stream-host 取符号，不直接引用模块级单例原子。
const listed = new Set(Object.keys(FILES).filter(rel => !rel.startsWith('store/')))
function relativeTo(outRel, targetAbs) {
  let rel = path.relative(path.dirname(outputPath(outRel)), targetAbs).split(path.sep).join('/')
  if (!rel.startsWith('.')) rel = './' + rel
  return rel
}
function outputPath(rel) {
  return path.join(srcOutRoot, rel)
}
function shimSpecifier(outRel) {
  return relativeTo(outRel, outputPath(shimRel))
}
function targetSpecifier(outRel, targetOutRel) {
  return relativeTo(outRel, outputPath(targetOutRel))
}
function resolveUpstreamRelative(fromRel, spec) {
  const base = path.posix.normalize(path.posix.join(path.posix.dirname(fromRel), spec))
  for (const candidate of [base, base + '.ts', base + '.tsx', base + '/index.ts', base + '/index.tsx']) {
    if (listed.has(candidate)) return candidate
  }
  if (base === 'app/session/hooks/use-message-stream/segment-identity' ||
      base === 'app/session/hooks/use-message-stream/segment-identity.ts') {
    return '@root/segment-identity.ts'
  }
  if (fromRel === 'app/session/hooks/use-message-stream/index.ts' && spec === './gateway-event') {
    return '@headless'
  }
  return null
}
function rewriteSpecifier(outRel, spec) {
  if (spec === '@hermes/shared') {
    return relativeTo(outRel, path.join(repoRoot, 'third_party/hermes-shared/src/index.ts'))
  }
  if (spec.startsWith('@hermes/shared/')) {
    return relativeTo(
      outRel,
      path.join(repoRoot, 'third_party/hermes-shared/src', spec.slice('@hermes/shared/'.length) + '.ts')
    )
  }
  if (spec.startsWith('@/')) {
    const base = spec.slice(2).replace(/\.(ts|tsx)$/, '')
    for (const candidate of [base + '.ts', base + '.tsx', base + '/index.ts', base + '/index.tsx']) {
      if (listed.has(candidate)) return targetSpecifier(outRel, candidate)
    }
    return shimSpecifier(outRel)
  }
  // nanostores 是宿主已安装的 MIT 依赖，保持裸说明符由 Node 解析；
  // 其余未提取的界面/框架依赖仍统一注入 stream-host。
  if (spec === 'nanostores') return spec
  if (!spec.startsWith('.')) return shimSpecifier(outRel)
  const resolved = resolveUpstreamRelative(outRel, spec)
  if (resolved === '@root/segment-identity.ts') {
    return relativeTo(outRel, path.join(targetRoot, 'segment-identity.ts'))
  }
  if (resolved === '@headless') return targetSpecifier(outRel, headlessRel)
  if (resolved) return targetSpecifier(outRel, resolved)
  return shimSpecifier(outRel)
}
function transform(outRel, text) {
  // 静态 import/export 的说明符（本组文件无动态 import）。
  const transformed = text.replace(
    /((?:\bfrom|\bimport)\s*)(['"])([^'"]+)\2/g,
    (match, lead, quote, spec) => `${lead}${quote}${rewriteSpecifier(outRel, spec)}${quote}`
  )
  return `// @ts-nocheck\n${transformed}`
}
for (const [rel, expected] of Object.entries(FILES)) {
  const upstream = path.join(upstreamRoot, rel)
  if (!existsSync(upstream)) throw new Error(`上游文件缺失：${relativePosix(upstreamRoot, upstream)}`)
  const raw = readFileSync(upstream)
  const digest = createHash('sha256').update(raw).digest('hex')
  if (digest !== expected) {
    throw new Error(`SHA-256 不一致：${rel}\n期望 ${expected}\n实际 ${digest}`)
  }
  const out = outputPath(rel)
  mkdirSync(path.dirname(out), { recursive: true })
  writeFileSync(out, transform(rel, raw.toString('utf8')))
}
// 与 UI 同文件的纯函数仅复制完整声明，避免引入 React、国际化和浏览器初始化。
const helpers = ["// @ts-nocheck", "import { jsonRpcErrorReason } from '../../../hermes-shared/src/json-rpc-channel.ts'"]
function select(file, sha, names) {
  const source = readFileSync(path.join(upstreamRoot, file), 'utf8')
  if (createHash('sha256').update(source).digest('hex') !== sha) throw new Error(`摘要不符：${file}`)
  const tree = ts.createSourceFile(file, source, ts.ScriptTarget.Latest)
  helpers.push(`// MIT · apps/desktop/src/${file} · SHA-256 ${sha}`)
  for (const name of names) {
    const decl = tree.statements.find(node => name === (ts.isVariableStatement(node)
      ? node.declarationList.declarations[0].name.getText(tree) : node.name?.getText(tree)))
    if (!decl) throw new Error(`找不到 ${name}`)
    helpers.push(decl.getText(tree))
  }
}
select('lib/markdown-preprocess.ts', '24a7fb7668574453a79793a293ab6886565f578c95de6609e2c9314ceb93a0fd',
  ['FENCE_OPEN_LINE_RE', 'FENCE_CLOSE_LINE_RE', 'MarkdownSegment', 'splitFencedCode'])
select('components/assistant-ui/directive-text.tsx', '153a3d8ea8f977ddf973a243a725554906b1753f73d5680e61b4dde9e7fdac84',
  ['needsQuoting', 'formatRefValue'])
select('store/notifications.ts', '74d7f4bd7f8bf47635b966484b15e17d44652225de666cb7760cb02d2e68e057', ['isDiskFullErrorMessage'])
select('lib/spoken-reply.ts', 'b460353aaf8289fe63a2decdc89b078d9e44ecf41575a6c173a61da03245ef30', ['isLiveTailReplyId'])
select('app/session/hooks/use-prompt-actions/utils.ts', 'fecf4ceae19b9c5a9754976415cbae18b89ad1f25494e89212ff6cb6f8ce3b00',
  ['isSessionNotOwnedError'])
writeFileSync(outputPath('lib/stream-helpers.ts'), helpers.join('\n\n') + '\n')
console.log(`已提取 ${Object.keys(FILES).length} 个官方模块及流式辅助函数至 third_party/hermes-desktop/src/`)
