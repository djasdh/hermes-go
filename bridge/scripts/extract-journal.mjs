#!/usr/bin/env node
// 从锁定提交 446e305fe5508432c6980f06e43d92dab74d0ba0 的官方 Hermes Desktop
// 提取 DesktopJournal 复用的无界面模块。只接受一个参数：上游 apps/desktop 的绝对路径。
// 每个上游源文件先按 SHA-256 校验原始字节，再做最少宿主适配（加 // @ts-nocheck、
// 将导入改为相对 .ts 路径），业务函数体保持原样。重复运行产生相同输出。
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const UPSTREAM_COMMIT = '446e305fe5508432c6980f06e43d92dab74d0ba0'
const args = process.argv.slice(2)

if (args.length !== 1 || !path.isAbsolute(args[0])) {
  throw new Error('参数：上游 apps/desktop 的绝对路径（唯一参数）')
}

const desktopRoot = path.resolve(args[0])
if (!fs.existsSync(desktopRoot) || !fs.statSync(desktopRoot).isDirectory()) {
  throw new Error(`上游 apps/desktop 目录不存在：${desktopRoot}`)
}

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const targetRoot = path.join(repoRoot, 'third_party/hermes-desktop')

// 本地只读源码子集缺少 electron/window-chrome.ts；它是官方同提交文件（gh 已核对
// SHA-256），在缺失时按锁定哈希解码，确保提取可复现且不改成宿主假实现。
const WINDOW_CHROME_SHA256 = '88d70e891d5a56ea07f23eb84f5cc260ae94a9f91aeb0da11c93900f316c03b3'
const WINDOW_CHROME_BASE64 = 'Ly8gVGhlIHRpdGxlYmFyIGJhbmQgZWFjaCBhcHAgd2luZG93J3MgbmF0aXZlIGNocm9tZSBpcyBsYWlkIG91dCBmb3IuIFRoZQovLyByZW5kZXJlciBkcmF3cyB0aGUgYmFuZCAoc3JjL2FwcC9zaGVsbC90aXRsZWJhci50cywgc2FtZSBudW1iZXJzKTsgbWFpbgovLyBwbGFjZXMgdGhlIG1hY09TIHRyYWZmaWMgbGlnaHRzIGFuZCBzaXplcyB0aGUgbWFjT1Mgb3ZlcmxheSBiYW5kLCB3aGlsZQovLyBXaW5kb3dzL0xpbnV4L1dTTGcgZHJhdyB0aGVpciBvd24gMzRweCBjYXB0aW9uIGNsdXN0ZXIgaW4gdGhlIHJlbmRlcmVyCi8vIChzcmMvYXBwL3NoZWxsL3dpbmRvdy1jb250cm9scy50c3gpLiBUaGUgc2hlbGwgY2hvaWNlIGNvbWVzIGZyb20gdGhlIG1hY2hpbmUncwovLyBzaGFyZWQgVUkgcHJlZmVyZW5jZXMgKHVpLXByZWZlcmVuY2VzLnRzKSDigJQgcmVhZCBhdCB3aW5kb3cgY3JlYXRpb24gc28gdGhlCi8vIGZpcnN0IHBhaW50IGlzIHJpZ2h0LCBhbmQgcmUtYXBwbGllZCB3aGVuIHRoZSBjaG9pY2UgY2hhbmdlcy4KCmltcG9ydCB7IFBPUlRBTF9TSEVMTF9SRUxFQVNFX0VOQUJMRUQgfSBmcm9tICcuLi8uLi9zaGFyZWQvc3JjL3BvcnRhbC1zaGVsbC1mbGFnJwoKLyoqIFNoYXJlZC1wcmVmZXJlbmNlcyBrZXkgb2YgdGhlIHJlZGVzaWduIG9wdC1vdXQgKHNyYy9zdG9yZS9zaGVsbC12YXJpYW50LnRzKS4gKi8KZXhwb3J0IGNvbnN0IFNIRUxMX0NIT0lDRV9LRVkgPSAnaGVybWVzLmRlc2t0b3AuYWdlbnRTaGVsbC52MScKLyoqIENsYXNzaWM6IEVsZWN0cm9uJ3MgY29tcGFjdCBiYW5kLiAqLwpleHBvcnQgY29uc3QgQ0xBU1NJQ19USVRMRUJBUl9IRUlHSFQgPSAzNAovKiogUmVkZXNpZ246IEZpZ21hJ3MgNjBweCBoZWFkZXIgKDkwNjoxOTQ2MykuICovCmV4cG9ydCBjb25zdCBQT1JUQUxfVElUTEVCQVJfSEVJR0hUID0gNjAKLyoqIE5hdGl2ZSB0cmFmZmljLWxpZ2h0IGNsdXN0ZXIgaGVpZ2h0IG9uIG1hY09TLiAqLwpleHBvcnQgY29uc3QgTUFDT1NfVFJBRkZJQ19MSUdIVFNfSEVJR0hUID0gMTQKCi8qKiBXaW5kb3dzIHRoYXQgcmVuZGVyIHRoZSBhcHAgc2hlbGwgZm9sbG93IHRoZSBzaGVsbCBjaG9pY2U7IHRoZSBwb3BwZWQtb3V0CiAqICBCcm93c2VyIGtlZXBzIHRoZSBjbGFzc2ljIGxheW91dCBpbiBldmVyeSBtb2RlIChhcyB0aGUgcmVuZGVyZXIgZG9lcykuICovCmV4cG9ydCB0eXBlIFdpbmRvd0Nocm9tZUtpbmQgPSAnYnJvd3NlcicgfCAnY2hhdCcKCi8qKiBUaGUgcmVkZXNpZ24gaXMgb24gdW5sZXNzIHRoZSByZWxlYXNlIGtpbGwgc3dpdGNoIGlzIG9mZiBvciB0aGUgdXNlciByb2xsZWQgaXQgYmFjawogKiAgKGAnZmFsc2UnYCksIG1hdGNoaW5nIHRoZSByZW5kZXJlcidzIGAkcG9ydGFsUHJlZmVycmVkYC4gKi8KZXhwb3J0IGZ1bmN0aW9uIHBvcnRhbFNoZWxsUHJlZmVycmVkKAogIHZhbHVlczogUmVhZG9ubHk8UmVjb3JkPHN0cmluZywgc3RyaW5nPj4gfCBudWxsIHwgdW5kZWZpbmVkLAogIGVuYWJsZWQ6IGJvb2xlYW4gPSBQT1JUQUxfU0hFTExfUkVMRUFTRV9FTkFCTEVECik6IGJvb2xlYW4gewogIHJldHVybiBlbmFibGVkICYmIHZhbHVlcz8uW1NIRUxMX0NIT0lDRV9LRVldICE9PSAnZmFsc2UnCn0KZXhwb3J0IGZ1bmN0aW9uIHdpbmRvd1RpdGxlYmFySGVpZ2h0KHsga2luZCwgcG9ydGFsIH06IHsga2luZDogV2luZG93Q2hyb21lS2luZDsgcG9ydGFsOiBib29sZWFuIH0pOiBudW1iZXIgewogIHJldHVybiBwb3J0YWwgJiYga2luZCA9PT0gJ2NoYXQnID8gUE9SVEFMX1RJVExFQkFSX0hFSUdIVCA6IENMQVNTSUNfVElUTEVCQVJfSEVJR0hUCn0KCi8qKiBUcmFmZmljIGxpZ2h0cyB2ZXJ0aWNhbGx5IGNlbnRyZWQgaW4gdGhlIGJhbmQsIGFuZCBob3Jpem9udGFsbHkgY2VudHJlZAogKiAgaW5zaWRlIHRoZSA4MHB4IGdsb2JhbCByYWlsICg1OHB4IG1hY09TIGNsdXN0ZXIgYXQgeCA9IDExIGxlYXZlcyAxMXB4IG9uCiAqICBib3RoIHNpZGVzLCBhbGlnbmVkIHdpdGggdGhlIDQ4cHggcmFpbCBidXR0b25zIGNlbnRyZWQgYXQgeCA9IDQwKS4gKi8KZXhwb3J0IGZ1bmN0aW9uIHdpbmRvd0J1dHRvblBvc2l0aW9uKHRpdGxlYmFySGVpZ2h0OiBudW1iZXIpOiB7IHg6IG51bWJlcjsgeTogbnVtYmVyIH0gewogIHJldHVybiB7CiAgICB4OiB0aXRsZWJhckhlaWdodCA9PT0gUE9SVEFMX1RJVExFQkFSX0hFSUdIVCA/IDExIDogMTIsCiAgICB5OiBNYXRoLnJvdW5kKHRpdGxlYmFySGVpZ2h0IC8gMiAtIE1BQ09TX1RSQUZGSUNfTElHSFRTX0hFSUdIVCAvIDIpCiAgfQp9Cg=='

const FILES = [
  {
    source: 'electron/prepared-submissions.ts',
    target: 'electron/prepared-submissions.ts',
    sha256: 'a819ffa4be4d706b44a97155dd37ea5be82d0989166e7c02267f6063e6ea8e66',
    imports: [
      ["from 'electron'", "from './electron-host.ts'"],
      ["from './hardening'", "from './hardening.ts'"],
    ],
  },
  {
    source: 'electron/hardening.ts',
    target: 'electron/hardening.ts',
    sha256: '3865f47ff59652ca5cdaca521d28ae6bed21e6ba3fa7d4101e872b7eb717f7e4',
    imports: [
      ["from '../../shared/src/data-url-read-max'", "from '../../hermes-shared/src/data-url-read-max.ts'"],
      ["from './percent-path-candidate'", "from './percent-path-candidate.ts'"],
      ["from './shell-wording'", "from './shell-wording.ts'"],
    ],
  },
  {
    source: 'electron/percent-path-candidate.ts',
    target: 'electron/percent-path-candidate.ts',
    sha256: '117a0f1eee2631c3048139f4501fcc5f3f14593d35d4110ba5c0ac395ff4dea5',
    imports: [],
  },
  {
    source: 'electron/shell-wording.ts',
    target: 'electron/shell-wording.ts',
    sha256: 'bccd2c867b41ac693159e9122db048efe98e526fce983dbcfa2905a09a8fd75b',
    imports: [
      ["from './window-chrome'", "from './window-chrome.ts'"],
    ],
  },
  {
    source: 'src/app/session/hooks/use-prompt-actions/prepared-submissions.ts',
    target: 'src/app/session/hooks/use-prompt-actions/prepared-submissions.ts',
    sha256: '5dbd6e760e7d64af0d11e245ceef20023a840942b3fa9e45c8f43412689587b5',
    imports: [
      [
        "from '@hermes/shared'",
        "from '../../../../../../hermes-shared/src/session-http-mutations.ts'",
      ],
      ["from '@/store/composer'", "from '../../../../store/composer.ts'"],
      ["from '@/store/session-request-router'", "from '../../../../store/session-request-router.ts'"],
      ["from './submission-destination'", "from './submission-destination.ts'"],
      ["from './utils'", "from './utils.ts'"],
    ],
  },
]

function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function readLocked(source, expected) {
  const file = path.join(desktopRoot, source)
  if (!fs.existsSync(file)) throw new Error(`缺少上游文件：${file}`)
  const raw = fs.readFileSync(file)
  const actual = sha256(raw)
  if (actual !== expected) {
    throw new Error(`上游文件摘要不一致：${source}\n期望 ${expected}\n实际 ${actual}`)
  }
  return raw
}

function transform(source, raw, imports) {
  let text = raw.toString('utf8')
  for (const [from, to] of imports) {
    if (!text.includes(from)) throw new Error(`未找到预期导入：${source}: ${from}`)
    text = text.split(from).join(to)
  }
  return `// @ts-nocheck\n${text}`
}

const outputs = new Map()

for (const entry of FILES) {
  const raw = readLocked(entry.source, entry.sha256)
  outputs.set(entry.target, transform(entry.source, raw, entry.imports))
}

// window-chrome.ts 不在本地只读子集内时，用已核对哈希的官方原字节兜底。
const localWindowChrome = path.join(desktopRoot, 'electron/window-chrome.ts')
const windowChromeRaw = fs.existsSync(localWindowChrome)
  ? readLocked('electron/window-chrome.ts', WINDOW_CHROME_SHA256)
  : Buffer.from(WINDOW_CHROME_BASE64, 'base64')
if (sha256(windowChromeRaw) !== WINDOW_CHROME_SHA256) {
  throw new Error('window-chrome.ts 摘要不一致')
}
outputs.set(
  'electron/window-chrome.ts',
  transform('electron/window-chrome.ts', windowChromeRaw, [
    ["from '../../shared/src/portal-shell-flag'", "from '../../hermes-shared/src/portal-shell-flag.ts'"],
  ]),
)

// Electron 主进程宿主适配：仅满足官方模块的静态导入，Bridge 不注册 IPC。
outputs.set(
  'electron/electron-host.ts',
  `// @ts-nocheck
// Bridge 宿主适配：DesktopJournal 直接调用 preparedJournal，不注册 Electron IPC。
export const app = { getPath: () => '' }
export const ipcMain = { handle() { throw new Error('electron IPC unavailable in bridge host') } }
`,
)

for (const [relative, contents] of outputs) {
  const file = path.join(targetRoot, relative)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, contents)
  console.log(`${relative} ${sha256(Buffer.from(contents))}`)
}

console.log(`已从 ${UPSTREAM_COMMIT} 提取 ${outputs.size} 个文件到 ${path.relative(repoRoot, targetRoot)}`)
