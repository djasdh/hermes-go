// 直接运行已安装的 Desktop 源码。只替换 React 宿主、时钟、媒体和聊天边界。
import { readFileSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { stripTypeScriptTypes } from 'node:module'
import { runInNewContext } from 'node:vm'

const root = process.argv[2] ?? '/opt/hermes-agent'
const commit = JSON.parse(readFileSync(`${root}/install-stamp.json`)).commit
if (commit !== 'caafe5389ae585ef77387a962aee05b1bcf17029') throw Error(`版本不符: ${commit}`)
const sources = {}
function source(file) {
  const src = readFileSync(`${root}/apps/desktop/src/${file}.ts`, 'utf8')
  sources[file] = createHash('sha256').update(src).digest('hex')
  return src
}
function load(file, names, mocks = {}) {
  const src = source(file)
  const js = stripTypeScriptTypes(src).replace(/^import .*$/gm, '').replace(/^export /gm, '')
  return runInNewContext(`${js}\n;({${names}})`, mocks, {filename: file})
}
// 在真实提交闭包处截获参数；关闭图片、队列、HUD 等无关开关。
const submit = source('app/session/hooks/use-prompt-actions/submit')
const builder = submit.match(/const submitParams = [\s\S]*?\n        \}\)/)[0]
function submitParams(text, voiceContext) {
  return runInNewContext(stripTypeScriptTypes(builder) + '\nsubmitParams("chat")', {
    text, options:{surface:'voice-live', voiceContext}, submissionId:'s',
    imageAttachments:[], interrupted:false, $hudMode:{get:()=>false}, queueAdmission:false, titlePreview:null,
  })
}
const {sanitizeTextForSpeech} = load('lib/speech-text', 'sanitizeTextForSpeech')
const {isVoiceStopCommand} = load('lib/voice-stop-word', 'isVoiceStopCommand', {
  $voiceStopPhraseConfig: {get: () => ({mode: 'default'})}
})
const {VoiceLiveSession, toLiveHistory, chunkForCommentary} = load('lib/voice-live',
  'VoiceLiveSession,toLiveHistory,chunkForCommentary', {Audio: class {pause() {}}, window: {setTimeout, clearTimeout}})

// 模拟单组件挂载与重渲染，显式驱动原 hook 的回复轮询。
async function capture(inputs) {
  const outputs = [], slots = [], effects = []
  let index, session, tick, pending, tool, busy = false
  class Channel extends VoiceLiveSession {
    async start() {
      session = this
      this.events = {readyState: 'open', close() {}, send: raw => outputs.push(JSON.parse(raw))}
    }
  }
  const {useVoiceLiveConversation} = load('app/chat/composer/hooks/use-voice-live-conversation',
    'useVoiceLiveConversation', {
      VoiceLiveSession: Channel, sanitizeTextForSpeech, isVoiceStopCommand,
      useI18n: () => ({t: {notifications: {voice: {}}}}), useComposerScope: () => ({}),
      useRef: current => slots[index++] ??= {current}, useCallback: fn => fn,
      useState(value) {
        const i = index++
        if (!(i in slots)) slots[i] = value
        return [slots[i], v => {slots[i] = typeof v === 'function' ? v(slots[i]) : v}]
      },
      useEffect: (fn, deps) => {if (deps.length) effects.push(fn)},
      window: {setInterval: fn => {tick = fn}, setTimeout: () => 1, clearTimeout() {}},
    })
  function render() {
    index = 0
    const hook = useVoiceLiveConversation({enabled: true, busy, seedHistory: () => [],
      pendingResponse: () => pending, consumePendingResponse: () => {pending = null},
      activeToolLabel: () => tool, onSubmit: (text, voiceContext) => outputs.push(submitParams(text, voiceContext))})
    for (const fn of effects.splice(0)) fn()
    return hook
  }
  await render().start()
  for (const input of inputs) {
    if (input.type) session.handleEvent(JSON.stringify(input))
    else if ('muted' in input) session.setMuted(input.muted)
    else if (input.stopTurn) render().stopTurn()
    else {
      busy = input.busy
      tool = input.tool
      pending = input.response
    }
    render()
    tick?.()
  }
  session.handleEvent('{"type":"session.closed","reason":"close_requested"}')
  return {inputs, outputs}
}
const user = (delta, end_ms = 0) => ({type:'session.input_transcript.delta', delta, end_ms})
const assistant = delta => ({type:'session.output_transcript.delta', delta})
const delegate = id => ({type:'session.delegation.created', delegation:{id}})
const reply = (text, pending = false) => ({busy: pending, response: {id:'r', pending, text}})
const calls = []
for (const inputs of [
  [user('去上海'), assistant(' 什么时候？ '), user('明天'), user('  上午。'), delegate('d1'),
    {busy:true, tool:'search'}, {busy:true, tool:'search'}, reply('**车次**： [详情](https://example.org) 🚄')],
  [user('stop the container'), delegate('two'), reply('One. Tw', true), reply('One. Two. Three', true), reply('One. Two. Three!')],
  [user('过期', 1), user('有效', 300002), delegate('time'), reply('完成')],
  [user('hey Hermes, stop!'), delegate('end')],
  [{muted:true}, {muted:false}, {stopTurn:true}],
  [user('hi'), delegate('empty'), {busy:true}, {busy:false}],
  [assistant('重复一下'), delegate('fallback'), reply('ok')],
  [user('前缀'), ...Array.from({length:80}, () => user('字')), delegate('limit'), reply('好')],
]) calls.push(await capture(inputs))
const turns = Array.from({length:26}, (_, i) => ({role:i%2?'user':'assistant',text:`  第 ${i}  条\n消息 `}))
const history = [[], turns, turns.slice(0,6).map(t => ({...t,text:'a'.repeat(1201)})), [{role:'user',text:'  '}]]
  .map(input => ({input, output:toLiveHistory(input)}))
const chunks = ['', ' a\nb! ', 'x'.repeat(1401), 'a. '+'b'.repeat(1399), '汉'.repeat(2801)]
  .map(input => ({input, output:chunkForCommentary(input)}))
writeFileSync(new URL('../app/test/live/desktop.json', import.meta.url),
  JSON.stringify({commit,sources,history,chunks,calls},null,2)+'\n')
